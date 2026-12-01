use std::io::{self, Read};
use std::marker::PhantomData;

use base64::{Engine as _, engine::general_purpose::STANDARD};
use ring::signature::{ED25519, UnparsedPublicKey};
use serde::{
    Deserialize, Deserializer, Serialize,
    de::{MapAccess, Visitor, value::MapAccessDeserializer},
};
use sha2::{Digest, Sha256};
use time::{Date, Duration, Month, OffsetDateTime, Time};
use url::Url;

use crate::version::version_parts;
use crate::{VerifyError, version_is_newer};

pub const MAX_MANIFEST_BYTES: usize = 128 * 1024;
pub const MAX_ASSET_BYTES: u64 = 512 * 1024 * 1024;
const MAX_NOTES_CHARS: usize = 32_768;
const MAX_URL_CHARS: usize = 4_096;
const ASSET_NAMES: [&str; 4] = [
    "TgWsProxy_windows.exe",
    "TgWsProxy_helper.zip",
    "SHA256SUMS.txt",
    "CHANGELOG.md",
];

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope {
    schema: u32,
    key_id: String,
    payload: Object<Payload>,
    signature: String,
}

// The signed JSON uses Python's sort_keys=True, ensure_ascii=False and compact separators.
// Every object here has fixed ASCII field names, declared in lexicographic order.
#[derive(Serialize)]
struct SignedFields<'a> {
    key_id: &'a str,
    payload: &'a Payload,
    schema: u32,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Payload {
    assets: Vec<Object<WireAsset>>,
    expires_at: String,
    notes: String,
    page_url: String,
    published_at: String,
    version: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct WireAsset {
    name: String,
    sha256: String,
    size: u64,
    url: String,
}

// Serde's struct deserializer also accepts positional arrays. Force JSON objects so
// the accepted wire grammar is identical to the publisher's fixed-field schema.
#[derive(Serialize)]
#[serde(transparent)]
struct Object<T>(T);

impl<'de, T: Deserialize<'de>> Deserialize<'de> for Object<T> {
    fn deserialize<D: Deserializer<'de>>(input: D) -> Result<Self, D::Error> {
        struct ObjectVisitor<T>(PhantomData<T>);

        impl<'de, T: Deserialize<'de>> Visitor<'de> for ObjectVisitor<T> {
            type Value = Object<T>;

            fn expecting(&self, out: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                out.write_str("an update manifest object")
            }

            fn visit_map<A: MapAccess<'de>>(self, map: A) -> Result<Self::Value, A::Error> {
                T::deserialize(MapAccessDeserializer::new(map)).map(Object)
            }
        }

        input.deserialize_map(ObjectVisitor(PhantomData))
    }
}

/// Release metadata with the signature and publishing interval already verified.
pub struct VerifiedManifest {
    version: String,
    notes: String,
    page_url: String,
    published_at: OffsetDateTime,
    expires_at: OffsetDateTime,
    assets: Vec<VerifiedAsset>,
}

/// A publisher-signed asset name, download URL, byte length and SHA-256.
pub struct VerifiedAsset {
    name: &'static str,
    url: String,
    size: u64,
    digest: [u8; 32],
}

impl VerifiedManifest {
    pub fn version(&self) -> &str {
        &self.version
    }

    pub fn notes(&self) -> &str {
        &self.notes
    }

    pub fn page_url(&self) -> &str {
        &self.page_url
    }

    pub fn published_at(&self) -> OffsetDateTime {
        self.published_at
    }

    pub fn expires_at(&self) -> OffsetDateTime {
        self.expires_at
    }

    pub fn assets(&self) -> &[VerifiedAsset] {
        &self.assets
    }

    /// Match an externally advertised asset to this release's publisher-signed metadata.
    /// The caller must fetch and verify a fresh manifest before installing an update.
    pub fn match_candidate(
        &self,
        installed_version: &str,
        version: &str,
        name: &str,
        digest: &str,
        size: Option<u64>,
        now: OffsetDateTime,
    ) -> Result<&VerifiedAsset, VerifyError> {
        check_interval(self.published_at, self.expires_at, now)?;
        if self.version != version || !version_is_newer(version, installed_version)? {
            return Err(VerifyError::Candidate);
        }
        let (algorithm, hex) = digest.split_once(':').ok_or(VerifyError::Candidate)?;
        let digest = decode_digest(hex, true).ok_or(VerifyError::Candidate)?;
        if !algorithm.eq_ignore_ascii_case("sha256") {
            return Err(VerifyError::Candidate);
        }
        self.assets
            .iter()
            .find(|asset| {
                asset.name == name && asset.digest == digest && size.is_none_or(|n| asset.size == n)
            })
            .ok_or(VerifyError::Candidate)
    }
}

impl VerifiedAsset {
    pub fn name(&self) -> &str {
        self.name
    }

    pub fn url(&self) -> &str {
        &self.url
    }

    pub fn size(&self) -> u64 {
        self.size
    }

    pub fn sha256(&self) -> &[u8; 32] {
        &self.digest
    }

    /// Check an already-open file or download stream, reading at most the signed size plus one byte.
    pub fn verify_content(&self, source: impl Read) -> Result<(), VerifyError> {
        let mut source = source.take(self.size + 1);
        let mut digest = Sha256::new();
        let mut length = 0;
        let mut buffer = [0; 64 * 1024];
        loop {
            let count = match source.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => count,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(VerifyError::Io(error)),
            };
            length += count as u64;
            if length > self.size {
                return Err(VerifyError::FileSize);
            }
            digest.update(&buffer[..count]);
        }
        if length != self.size {
            return Err(VerifyError::FileSize);
        }
        if digest.finalize()[..] != self.digest {
            return Err(VerifyError::FileDigest);
        }
        Ok(())
    }
}

/// Verify Windows backup release JSON against configured Ed25519 public keys encoded in Base64.
pub fn verify_manifest(
    raw: &[u8],
    trusted_keys: &[(&str, &str)],
    now: OffsetDateTime,
) -> Result<VerifiedManifest, VerifyError> {
    if raw.is_empty() || raw.len() > MAX_MANIFEST_BYTES {
        return Err(VerifyError::ManifestSize);
    }
    // Derived, fixed-field objects reject duplicate or unknown keys at every object level.
    let Object(Envelope {
        schema,
        key_id,
        payload: Object(payload),
        signature,
    }) = serde_json::from_slice(raw).map_err(|_| VerifyError::ManifestSchema)?;
    if schema != 1 || !valid_key_id(&key_id) {
        return Err(VerifyError::ManifestSchema);
    }
    let mut keys = trusted_keys.iter().filter(|(id, _)| *id == key_id);
    let (_, public_key) = keys.next().ok_or(VerifyError::SigningKey)?;
    if keys.next().is_some() {
        return Err(VerifyError::SigningKey);
    }
    let key = STANDARD
        .decode(public_key)
        .map_err(|_| VerifyError::SigningKey)?;
    let signature = STANDARD
        .decode(&signature)
        .map_err(|_| VerifyError::Signature)?;
    if key.len() != 32 || signature.len() != 64 {
        return Err(VerifyError::Signature);
    }
    let signed = serde_json::to_vec(&SignedFields {
        key_id: &key_id,
        payload: &payload,
        schema,
    })
    .map_err(|_| VerifyError::ManifestSchema)?;
    UnparsedPublicKey::new(&ED25519, key)
        .verify(&signed, &signature)
        .map_err(|_| VerifyError::Signature)?;

    version_parts(&payload.version)?;
    let published_at = parse_timestamp(&payload.published_at)?;
    let expires_at = parse_timestamp(&payload.expires_at)?;
    check_interval(published_at, expires_at, now)?;
    if payload.notes.chars().count() > MAX_NOTES_CHARS {
        return Err(VerifyError::ManifestSchema);
    }
    parse_https_url(&payload.page_url)?;
    if !(1..=ASSET_NAMES.len()).contains(&payload.assets.len()) {
        return Err(VerifyError::Asset);
    }
    let mut assets = Vec::<VerifiedAsset>::with_capacity(payload.assets.len());
    for Object(asset) in payload.assets {
        let name = ASSET_NAMES
            .into_iter()
            .find(|name| *name == asset.name)
            .ok_or(VerifyError::Asset)?;
        if assets.iter().any(|existing| existing.name == name)
            || !(1..=MAX_ASSET_BYTES).contains(&asset.size)
        {
            return Err(VerifyError::Asset);
        }
        let digest = decode_digest(&asset.sha256, false).ok_or(VerifyError::Asset)?;
        parse_https_url(&asset.url)?;
        assets.push(VerifiedAsset {
            name,
            url: asset.url,
            size: asset.size,
            digest,
        });
    }
    Ok(VerifiedManifest {
        version: payload.version,
        notes: payload.notes,
        page_url: payload.page_url,
        published_at,
        expires_at,
        assets,
    })
}

/// Additionally bind a backup channel response and asset URLs to its configured HTTPS origin.
/// The signed display page may point elsewhere. Callers must also check origin before following a redirect.
pub fn verify_channel_manifest(
    raw: &[u8],
    trusted_keys: &[(&str, &str)],
    now: OffsetDateTime,
    configured_manifest: &str,
    final_response: &str,
) -> Result<VerifiedManifest, VerifyError> {
    let expected = parse_https_url(configured_manifest)?.origin();
    if parse_https_url(final_response)?.origin() != expected {
        return Err(VerifyError::Origin);
    }
    let release = verify_manifest(raw, trusted_keys, now)?;
    for asset in release.assets() {
        if parse_https_url(asset.url())?.origin() != expected {
            return Err(VerifyError::Origin);
        }
    }
    Ok(release)
}

fn valid_key_id(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'_' | b'-'))
}

fn parse_https_url(value: &str) -> Result<Url, VerifyError> {
    if value.is_empty()
        || value.chars().count() > MAX_URL_CHARS
        || value.bytes().any(|c| c <= b' ' || c == b'\x7f')
        || value.contains(['\\', '#'])
    {
        return Err(VerifyError::Url);
    }
    let (scheme, address) = value.split_once("://").ok_or(VerifyError::Url)?;
    let authority = address.split(['/', '?']).next().ok_or(VerifyError::Url)?;
    if !scheme.eq_ignore_ascii_case("https") || authority.is_empty() || authority.contains('@') {
        return Err(VerifyError::Url);
    }
    let parsed = Url::parse(value).map_err(|_| VerifyError::Url)?;
    if parsed.host().is_none() || parsed.port() == Some(0) {
        return Err(VerifyError::Url);
    }
    Ok(parsed)
}

fn decode_digest(value: &str, uppercase_allowed: bool) -> Option<[u8; 32]> {
    if value.len() != 64 {
        return None;
    }
    let digit = |byte: u8| match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' if uppercase_allowed => Some(byte - b'A' + 10),
        _ => None,
    };
    let mut digest = [0; 32];
    let (pairs, _) = value.as_bytes().as_chunks::<2>();
    for (byte, hex) in digest.iter_mut().zip(pairs) {
        *byte = (digit(hex[0])? << 4) | digit(hex[1])?;
    }
    Some(digest)
}

fn parse_timestamp(value: &str) -> Result<OffsetDateTime, VerifyError> {
    let bytes = value.as_bytes();
    if !(20..=27).contains(&bytes.len())
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || bytes[10] != b'T'
        || bytes[13] != b':'
        || bytes[16] != b':'
        || bytes.last() != Some(&b'Z')
    {
        return Err(VerifyError::Timestamp);
    }
    let number = |bytes: &[u8]| -> Result<u32, VerifyError> {
        if bytes.is_empty() || !bytes.iter().all(u8::is_ascii_digit) {
            return Err(VerifyError::Timestamp);
        }
        Ok(bytes
            .iter()
            .fold(0, |value, digit| value * 10 + u32::from(digit - b'0')))
    };
    let year = number(&bytes[..4])?;
    if year == 0 {
        return Err(VerifyError::Timestamp);
    }
    let month = Month::try_from(number(&bytes[5..7])? as u8).map_err(|_| VerifyError::Timestamp)?;
    let day = number(&bytes[8..10])? as u8;
    let hour = number(&bytes[11..13])? as u8;
    let minute = number(&bytes[14..16])? as u8;
    let second = number(&bytes[17..19])? as u8;
    let microsecond = match &bytes[19..bytes.len() - 1] {
        [] => 0,
        [b'.', fraction @ ..] => number(fraction)? * 10_u32.pow((6 - fraction.len()) as u32),
        _ => return Err(VerifyError::Timestamp),
    };
    let date =
        Date::from_calendar_date(year as i32, month, day).map_err(|_| VerifyError::Timestamp)?;
    let time = Time::from_hms_micro(hour, minute, second, microsecond)
        .map_err(|_| VerifyError::Timestamp)?;
    Ok(date.with_time(time).assume_utc())
}

pub(crate) fn check_interval(
    published: OffsetDateTime,
    expires: OffsetDateTime,
    now: OffsetDateTime,
) -> Result<(), VerifyError> {
    if expires <= now || expires <= published || published - now > Duration::minutes(5) {
        return Err(VerifyError::ValidityWindow);
    }
    Ok(())
}
