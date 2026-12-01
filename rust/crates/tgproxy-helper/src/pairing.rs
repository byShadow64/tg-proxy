use std::fmt;

use data_encoding::{BASE64URL_NOPAD, HEXLOWER};
use ring::{
    digest, hmac,
    rand::{SecureRandom, SystemRandom},
};
use serde::{Deserialize, Serialize};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

use crate::{PrivateToken, wire};

const CLIENT_CONTEXT: &[u8] = b"TGPROXY_PAIR_CLIENT_V1\0";
const SERVER_CONTEXT: &[u8] = b"TGPROXY_PAIR_SERVER_V1\0";
const MAX_REQUEST: usize = 1024;
const MAX_RESPONSE: usize = 4096;
const MAX_PAYLOAD: usize = 2048;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PairingError {
    InvalidCode,
    InvalidData,
    Denied,
}

impl fmt::Display for PairingError {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        out.write_str(match self {
            Self::InvalidCode => "Invalid Helper owner code",
            Self::InvalidData => "Invalid Helper pairing response or request",
            Self::Denied => "Helper pairing denied",
        })
    }
}

impl std::error::Error for PairingError {}

/// Owner code key material. The original owner code is not retained.
pub struct PairingCode {
    identifier: String,
    key: Zeroizing<[u8; 32]>,
}

impl PairingCode {
    pub fn parse(raw: &str) -> Result<Self, PairingError> {
        let invalid = |_| PairingError::InvalidCode;
        if raw.len() != 38 {
            return Err(PairingError::InvalidCode);
        }
        let Some((identifier, secret)) = raw
            .strip_prefix("TG1.")
            .and_then(|code| code.split_once('.'))
        else {
            return Err(PairingError::InvalidCode);
        };
        canonical::<8>(identifier).map_err(invalid)?;
        let _secret = Zeroizing::new(canonical::<16>(secret).map_err(invalid)?);
        let digest = digest::digest(&digest::SHA256, raw.as_bytes());
        let key = Zeroizing::new(
            digest
                .as_ref()
                .try_into()
                .expect("SHA-256 digest consists of 32 bytes"),
        );
        Ok(Self {
            identifier: identifier.to_owned(),
            key,
        })
    }

    pub fn identifier(&self) -> &str {
        &self.identifier
    }

    /// Encode the request for a fresh caller-provided nonce and the actual
    /// certificate leaf fingerprint observed in the TLS handshake.
    pub fn request(
        &self,
        nonce: &[u8; 32],
        certificate: &[u8; 32],
    ) -> Result<Vec<u8>, PairingError> {
        let proof = tag(
            &self.key,
            CLIENT_CONTEXT,
            &self.identifier,
            &[nonce, certificate],
        );
        serde_json::to_vec(&RequestFields {
            v: 1,
            id: self.identifier.clone(),
            nonce: BASE64URL_NOPAD.encode(nonce),
            proof: BASE64URL_NOPAD.encode(proof.as_ref()),
        })
        .map_err(|_| PairingError::InvalidData)
    }

    /// Verify the raw signed response payload before parsing it. The caller
    /// continues to use its original reachable endpoint if the advertised
    /// Helper port differs, for example behind NAT.
    pub fn verify_reply(
        &self,
        bytes: &[u8],
        nonce: &[u8; 32],
        certificate: &[u8; 32],
    ) -> Result<VerifiedPairingReply, PairingError> {
        if bytes == b"PAIR_NO" {
            return Err(PairingError::Denied);
        }
        if bytes.len() > MAX_RESPONSE {
            return Err(PairingError::InvalidData);
        }
        let reply: ReplyFields =
            serde_json::from_slice(bytes).map_err(|_| PairingError::InvalidData)?;
        if reply.v != 1 {
            return Err(PairingError::InvalidData);
        }
        let server_nonce = canonical::<32>(&reply.nonce)?;
        let proof = canonical::<32>(&reply.proof)?;
        let payload =
            wire::bounded_base64(&reply.payload, MAX_PAYLOAD).ok_or(PairingError::InvalidData)?;
        let expected = tag(
            &self.key,
            SERVER_CONTEXT,
            &self.identifier,
            &[nonce, &server_nonce, certificate, &payload],
        );
        if !bool::from(expected.as_ref().ct_eq(&proof)) {
            return Err(PairingError::Denied);
        }
        let payload: PayloadFields =
            serde_json::from_slice(&payload).map_err(|_| PairingError::InvalidData)?;
        let token = Zeroizing::new(payload.token);
        if payload.v != 1
            || payload.port == 0
            || payload.fingerprint != HEXLOWER.encode(certificate)
        {
            return Err(PairingError::InvalidData);
        }
        let token =
            PrivateToken::from_pairing_payload(token).map_err(|_| PairingError::InvalidData)?;
        Ok(VerifiedPairingReply {
            advertised_port: payload.port,
            certificate: *certificate,
            token,
        })
    }
}

pub struct PairingRequest {
    identifier: String,
    nonce: [u8; 32],
    proof: [u8; 32],
}

impl PairingRequest {
    pub fn parse(bytes: &[u8]) -> Result<Self, PairingError> {
        if bytes.len() > MAX_REQUEST {
            return Err(PairingError::InvalidData);
        }
        let wire: RequestFields =
            serde_json::from_slice(bytes).map_err(|_| PairingError::InvalidData)?;
        if wire.v != 1 {
            return Err(PairingError::InvalidData);
        }
        canonical::<8>(&wire.id)?;
        Ok(Self {
            identifier: wire.id,
            nonce: canonical(&wire.nonce)?,
            proof: canonical(&wire.proof)?,
        })
    }

    pub fn identifier(&self) -> &str {
        &self.identifier
    }

    /// Verify a stored owner key. This has no side effects on the pairing store.
    pub fn verify(&self, stored_key: &[u8; 32], certificate: &[u8; 32]) -> bool {
        let expected = tag(
            stored_key,
            CLIENT_CONTEXT,
            &self.identifier,
            &[&self.nonce, certificate],
        );
        bool::from(expected.as_ref().ct_eq(&self.proof))
    }

    pub(crate) fn build_reply(
        &self,
        key: &[u8; 32],
        certificate: &[u8; 32],
        port: u16,
        token: &str,
    ) -> Result<Zeroizing<Vec<u8>>, PairingError> {
        let payload = python_json(&ReplyPayload {
            v: 1,
            port,
            fingerprint: HEXLOWER.encode(certificate),
            token,
        })?;
        if payload.len() > MAX_PAYLOAD {
            return Err(PairingError::InvalidData);
        }
        let mut server_nonce = [0; 32];
        SystemRandom::new()
            .fill(&mut server_nonce)
            .map_err(|_| PairingError::Denied)?;
        let proof = tag(
            key,
            SERVER_CONTEXT,
            &self.identifier,
            &[&self.nonce, &server_nonce, certificate, &payload],
        );
        let encoded_payload = Zeroizing::new(BASE64URL_NOPAD.encode(&payload));
        let response = python_json(&ReplyOutput {
            v: 1,
            nonce: BASE64URL_NOPAD.encode(&server_nonce),
            payload: &encoded_payload,
            proof: BASE64URL_NOPAD.encode(proof.as_ref()),
        })?;
        if response.len() > MAX_RESPONSE {
            return Err(PairingError::InvalidData);
        }
        Ok(response)
    }
}

pub struct VerifiedPairingReply {
    pub advertised_port: u16,
    pub certificate: [u8; 32],
    pub token: PrivateToken,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct RequestFields {
    v: u8,
    id: String,
    nonce: String,
    proof: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReplyFields {
    v: u8,
    nonce: String,
    payload: String,
    proof: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PayloadFields {
    v: u8,
    port: u16,
    fingerprint: String,
    token: String,
}

#[derive(Serialize)]
struct ReplyPayload<'a> {
    v: u8,
    port: u16,
    fingerprint: String,
    token: &'a str,
}

#[derive(Serialize)]
struct ReplyOutput<'a> {
    v: u8,
    nonce: String,
    payload: &'a str,
    proof: String,
}

/// Keep the serialized payload byte representation compatible with Python's
/// compact ensure_ascii JSON, including literal non-ASCII token characters.
fn python_json(value: &impl Serialize) -> Result<Zeroizing<Vec<u8>>, PairingError> {
    use std::io::Write;

    let utf8 = Zeroizing::new(serde_json::to_string(value).map_err(|_| PairingError::InvalidData)?);
    let mut ascii = Zeroizing::new(Vec::new());
    for ch in utf8.chars() {
        if ch.is_ascii() {
            ascii.push(ch as u8);
        } else {
            for unit in ch.encode_utf16(&mut [0; 2]) {
                write!(&mut *ascii, "\\u{unit:04x}").map_err(|_| PairingError::InvalidData)?;
            }
        }
    }
    Ok(ascii)
}

fn canonical<const N: usize>(value: &str) -> Result<[u8; N], PairingError> {
    wire::fixed_base64(value).ok_or(PairingError::InvalidData)
}

fn tag(key: &[u8; 32], domain: &[u8], identifier: &str, parts: &[&[u8]]) -> hmac::Tag {
    let key = hmac::Key::new(hmac::HMAC_SHA256, key);
    let mut tag = hmac::Context::with_key(&key);
    tag.update(domain);
    tag.update(identifier.as_bytes());
    tag.update(b"\0");
    for part in parts {
        tag.update(part);
    }
    tag.sign()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Deserialize)]
    struct Vector {
        code: String,
        id: String,
        key_hex: String,
        client_nonce: String,
        certificate_sha256_hex: String,
        request_utf8: String,
        response_utf8: String,
    }

    fn fixture() -> (Vector, [u8; 32], [u8; 32]) {
        let vector: Vector = serde_json::from_str(include_str!(
            "../../../../tests/fixtures/helper_pairing_v1.json"
        ))
        .unwrap();
        let certificate = HEXLOWER
            .decode(vector.certificate_sha256_hex.as_bytes())
            .unwrap()
            .try_into()
            .unwrap();
        let nonce = canonical(&vector.client_nonce).unwrap();
        (vector, certificate, nonce)
    }

    #[test]
    fn matches_published_python_and_kotlin_owner_pairing_fixture() {
        let (vector, certificate, nonce) = fixture();
        let code = PairingCode::parse(&vector.code).unwrap();
        assert_eq!(code.identifier(), vector.id);
        assert_eq!(HEXLOWER.encode(code.key.as_ref()), vector.key_hex);
        let request = code.request(&nonce, &certificate).unwrap();
        assert_eq!(request, vector.request_utf8.as_bytes());
        let request = PairingRequest::parse(&request).unwrap();
        assert_eq!(request.identifier(), vector.id);
        assert!(request.verify(&code.key, &certificate));
        let reply = code
            .verify_reply(vector.response_utf8.as_bytes(), &nonce, &certificate)
            .unwrap();
        assert_eq!(reply.advertised_port, 8444);
        assert_eq!(reply.certificate, certificate);
    }

    #[test]
    fn pairing_is_bound_to_certificate_nonce_and_rejects_duplicate_fields() {
        let (vector, certificate, mut nonce) = fixture();
        let code = PairingCode::parse(&vector.code).unwrap();
        let request = PairingRequest::parse(vector.request_utf8.as_bytes()).unwrap();
        assert!(!request.verify(&code.key, &[0; 32]));
        assert!(!request.verify(&[0; 32], &certificate));
        let duplicate = vector.request_utf8.replacen('{', "{\"v\":1,", 1);
        assert!(matches!(
            PairingRequest::parse(duplicate.as_bytes()),
            Err(PairingError::InvalidData)
        ));
        assert!(matches!(
            PairingRequest::parse(&[0; MAX_REQUEST + 1]),
            Err(PairingError::InvalidData)
        ));
        assert!(matches!(
            PairingCode::parse(&(vector.code.clone() + "=")),
            Err(PairingError::InvalidCode)
        ));

        assert!(matches!(
            code.verify_reply(vector.response_utf8.as_bytes(), &nonce, &[0; 32]),
            Err(PairingError::Denied)
        ));
        nonce[0] ^= 0x80;
        assert!(matches!(
            code.verify_reply(vector.response_utf8.as_bytes(), &nonce, &certificate),
            Err(PairingError::Denied)
        ));
        assert!(matches!(
            code.verify_reply(b"PAIR_NO", &nonce, &certificate),
            Err(PairingError::Denied)
        ));
    }
}
