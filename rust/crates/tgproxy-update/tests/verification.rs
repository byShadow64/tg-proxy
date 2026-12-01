use std::io::{self, Read};

use base64::{Engine as _, engine::general_purpose::STANDARD};
use ring::{
    rand::SystemRandom,
    signature::{Ed25519KeyPair, KeyPair},
};
use serde_json::{Value, json};
use tgproxy_update::{
    MAX_ASSET_BYTES, MAX_MANIFEST_BYTES, VerifyError, verify_channel_manifest, verify_manifest,
    version_is_newer,
};
use time::{Date, Duration, Month, OffsetDateTime};

const KEY_ID: &str = "synthetic-rust-test";
const PUBLIC_KEY: &str = "IIljtyZFJD2rJvY2ztmWmY0rHFzT5o2kzFlNFKq+Dm0=";
const KEYS: &[(&str, &str)] = &[(KEY_ID, PUBLIC_KEY)];
const PYTHON_VECTOR: &[u8] = include_bytes!("fixtures/python-signed-manifest.json");
const CHANNEL: &str = "https://updates.example.invalid/latest.json";
const EXE: &str = "TgWsProxy_windows.exe";

fn now() -> OffsetDateTime {
    Date::from_calendar_date(2026, Month::October, 24)
        .unwrap()
        .with_hms(12, 0, 0)
        .unwrap()
        .assume_utc()
}

fn payload() -> Value {
    serde_json::from_slice::<Value>(PYTHON_VECTOR).unwrap()["payload"].clone()
}

fn sign(payload: Value) -> (Vec<u8>, String) {
    let material = Ed25519KeyPair::generate_pkcs8(&SystemRandom::new()).unwrap();
    let key = Ed25519KeyPair::from_pkcs8(material.as_ref()).unwrap();
    let mut envelope = json!({"schema": 1, "key_id": KEY_ID, "payload": payload});
    envelope.sort_all_objects();
    let canonical = serde_json::to_vec(&envelope).unwrap();
    envelope["signature"] = json!(STANDARD.encode(key.sign(&canonical).as_ref()));
    let public = STANDARD.encode(key.public_key().as_ref());
    (serde_json::to_vec(&envelope).unwrap(), public)
}

fn rejects(payload: Value) -> bool {
    let (wire, public) = sign(payload);
    verify_manifest(&wire, &[(KEY_ID, &public)], now()).is_err()
}

#[test]
fn verifies_python_unicode_signature_and_release_fields() {
    let release = verify_manifest(PYTHON_VECTOR, KEYS, now()).unwrap();
    assert_eq!(release.version(), "1.15.7-dev.10");
    assert_eq!(
        release.notes(),
        "Synthetic migration vector: Пример😀\u{2028}next\u{2029}\r\n\x01\x7f / \" \\"
    );
    assert_eq!(release.page_url(), "https://example.invalid/release");
    assert_eq!(release.published_at().microsecond(), 123_400);
    assert_eq!(release.expires_at().microsecond(), 1);
    assert_eq!(release.assets().len(), 2);
    assert_eq!(release.assets()[0].name(), EXE);
    assert_eq!(release.assets()[0].size(), 7);
    release.assets()[0].verify_content(&b"payload"[..]).unwrap();
    release.assets()[1]
        .verify_content(&b"Synthetic migration notes"[..])
        .unwrap();
}

#[test]
fn rejects_positional_duplicate_unknown_or_trailing_json() {
    let envelope: Value = serde_json::from_slice(PYTHON_VECTOR).unwrap();
    let positional = json!([
        envelope["schema"],
        envelope["key_id"],
        envelope["payload"],
        envelope["signature"]
    ]);
    let body = &envelope["payload"];
    let mut positional_payload = envelope.clone();
    positional_payload["payload"] = json!([
        body["assets"],
        body["expires_at"],
        body["notes"],
        body["page_url"],
        body["published_at"],
        body["version"]
    ]);
    let asset = &body["assets"][0];
    let mut positional_asset = envelope.clone();
    positional_asset["payload"]["assets"][0] =
        json!([asset["name"], asset["sha256"], asset["size"], asset["url"]]);
    for modified in [positional, positional_payload, positional_asset] {
        assert!(matches!(
            verify_manifest(&serde_json::to_vec(&modified).unwrap(), KEYS, now()),
            Err(VerifyError::ManifestSchema)
        ));
    }

    let compact = serde_json::to_string(&envelope).unwrap();
    for malformed in [
        compact.replacen("\"schema\":1", "\"schema\":1,\"sch\\u0065ma\":1", 1),
        compact.replacen("\"payload\":{", "\"payload\":{\"notes\":\"duplicate\",", 1),
        compact.replacen("\"assets\":[{", "\"assets\":[{\"size\":7,", 1),
        compact.replacen("\"payload\":{", "\"payload\":{\"unknown\":1,", 1),
        compact.replacen("\"schema\":1", "\"schema\":true", 1),
        compact.replacen("\"schema\":1", "\"schema\":NaN", 1),
        format!("{compact}{{}}"),
    ] {
        assert!(matches!(
            verify_manifest(malformed.as_bytes(), KEYS, now()),
            Err(VerifyError::ManifestSchema)
        ));
    }
    assert!(matches!(
        verify_manifest(&vec![0; MAX_MANIFEST_BYTES + 1], KEYS, now()),
        Err(VerifyError::ManifestSize)
    ));
}

#[test]
fn binds_schema_key_id_and_payload_to_the_signature() {
    let envelope: Value = serde_json::from_slice(PYTHON_VECTOR).unwrap();
    let mut edited = envelope.clone();
    edited["key_id"] = json!("renamed");
    assert!(matches!(
        verify_manifest(
            &serde_json::to_vec(&edited).unwrap(),
            &[("renamed", PUBLIC_KEY)],
            now()
        ),
        Err(VerifyError::Signature)
    ));
    for (field, value) in [
        ("signature", json!(STANDARD.encode([0; 64]))),
        ("signature", json!("invalid-base64!")),
        ("schema", json!(2)),
    ] {
        let mut edited = envelope.clone();
        edited[field] = value;
        assert!(verify_manifest(&serde_json::to_vec(&edited).unwrap(), KEYS, now()).is_err());
    }
    let mut edited = envelope.clone();
    edited["payload"]["version"] = json!("9.0.0");
    assert!(matches!(
        verify_manifest(&serde_json::to_vec(&edited).unwrap(), KEYS, now()),
        Err(VerifyError::Signature)
    ));
    assert!(matches!(
        verify_manifest(PYTHON_VECTOR, &[], now()),
        Err(VerifyError::SigningKey)
    ));
    assert!(matches!(
        verify_manifest(
            PYTHON_VECTOR,
            &[(KEY_ID, PUBLIC_KEY), (KEY_ID, PUBLIC_KEY)],
            now()
        ),
        Err(VerifyError::SigningKey)
    ));
}

#[test]
fn checks_expiration_and_exact_utc_timestamp_format() {
    for (field, value) in [
        ("expires_at", "2026-10-24T12:00:00Z"),
        ("published_at", "2026-10-24T12:05:00.000001Z"),
        ("expires_at", "2026-10-24T10:00:00Z"),
        ("published_at", "2026-10-24T11:00:00+00:00"),
        ("published_at", "2026-10-24T11:00:00.1234567Z"),
        ("published_at", "2026-10-24T11:00:00.Z"),
        ("published_at", "2026-10-24T11:00:60Z"),
        ("published_at", "2026-02-29T11:00:00Z"),
        ("published_at", "0000-10-24T11:00:00Z"),
    ] {
        let mut original = payload();
        original[field] = json!(value);
        assert!(rejects(original), "accepted {field}={value}");
    }
    let mut original = payload();
    original["published_at"] = json!("2026-10-24T12:05:00Z");
    let (wire, public) = sign(original);
    assert!(verify_manifest(&wire, &[(KEY_ID, &public)], now()).is_ok());
}

#[test]
fn validates_https_and_binds_an_explicit_backup_channel_origin() {
    for value in [
        "http://example.invalid/a",
        "file:///tmp/a",
        "https://example.invalid/#",
        "https://example.invalid/a#fragment",
        "https://user:password@example.invalid/a",
        "https://@example.invalid/a",
        "https://example.invalid\\@other.invalid/a",
        "https://example.invalid:0/a",
        "https://example.invalid:65536/a",
        "https://example.invalid/a\n",
        "https:///empty",
    ] {
        let mut altered = payload();
        altered["page_url"] = json!(value);
        assert!(rejects(altered));
        let mut altered = payload();
        altered["assets"][0]["url"] = json!(value);
        assert!(rejects(altered));
    }
    assert!(
        verify_channel_manifest(
            PYTHON_VECTOR,
            KEYS,
            now(),
            CHANNEL,
            "https://UPDATES.example.invalid:443/metadata.json"
        )
        .is_ok()
    );
    assert!(matches!(
        verify_channel_manifest(
            PYTHON_VECTOR,
            KEYS,
            now(),
            CHANNEL,
            "https://updates.example.invalid:8443/latest.json"
        ),
        Err(VerifyError::Origin)
    ));
    let mut external_asset = payload();
    external_asset["assets"][0]["url"] = json!("https://mirror.invalid/asset.exe");
    let (wire, public) = sign(external_asset);
    let keys = &[(KEY_ID, public.as_str())];
    assert!(verify_manifest(&wire, keys, now()).is_ok());
    assert!(matches!(
        verify_channel_manifest(&wire, keys, now(), CHANNEL, CHANNEL),
        Err(VerifyError::Origin)
    ));
}

#[test]
fn enforces_asset_allowlist_bounds_and_signed_artifact_matching() {
    let release = verify_manifest(PYTHON_VECTOR, KEYS, now()).unwrap();
    let digest = format!(
        "SHA256:{}",
        payload()["assets"][0]["sha256"]
            .as_str()
            .unwrap()
            .to_uppercase()
    );
    let valid = release
        .match_candidate("1.15.6", "1.15.7-dev.10", EXE, &digest, None, now())
        .unwrap();
    assert_eq!(valid.size(), 7);
    for (current, offered, name, size, time) in [
        ("1.15.7", "1.15.7-dev.10", EXE, None, now()),
        ("1.15.6", "1.15.8", EXE, None, now()),
        ("1.15.6", "1.15.7-dev.10", "CHANGELOG.md", None, now()),
        ("1.15.6", "1.15.7-dev.10", EXE, Some(8), now()),
        (
            "1.15.6",
            "1.15.7-dev.10",
            EXE,
            None,
            now() + Duration::days(100),
        ),
    ] {
        assert!(
            release
                .match_candidate(current, offered, name, &digest, size, time)
                .is_err()
        );
    }
    let incorrect = "sha256:".to_owned() + &"a".repeat(64);
    assert!(
        release
            .match_candidate("1.15.6", "1.15.7-dev.10", EXE, &incorrect, None, now())
            .is_err()
    );

    for (field, value) in [
        ("name", json!("../TgWsProxy_windows.exe")),
        ("name", json!("other.exe")),
        ("size", json!(true)),
        ("size", json!(0)),
        ("size", json!(MAX_ASSET_BYTES + 1)),
        ("sha256", json!("A".repeat(64))),
        ("sha256", json!("a".repeat(63))),
    ] {
        let mut altered = payload();
        altered["assets"][0][field] = value;
        assert!(rejects(altered));
    }
    let mut altered = payload();
    altered["assets"] = json!([altered["assets"][0], altered["assets"][0]]);
    assert!(rejects(altered));
}

#[test]
fn rejects_truncated_oversized_and_corrupt_file_content() {
    let release = verify_manifest(PYTHON_VECTOR, KEYS, now()).unwrap();
    let asset = &release.assets()[0];
    assert!(matches!(
        asset.verify_content(&b"load"[..]),
        Err(VerifyError::FileSize)
    ));
    assert!(matches!(
        asset.verify_content(&b"payloax"[..]),
        Err(VerifyError::FileDigest)
    ));

    struct Endless(usize);
    impl Read for Endless {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            self.0 += bytes.len();
            bytes.fill(b'X');
            Ok(bytes.len())
        }
    }
    let mut oversized = Endless(0);
    assert!(matches!(
        asset.verify_content(&mut oversized),
        Err(VerifyError::FileSize)
    ));
    assert_eq!(oversized.0, asset.size() as usize + 1);
}

#[test]
fn orders_strict_semver_without_a_numeric_overflow_limit() {
    let versions = [
        "1.13.9",
        "1.14.0-alpha",
        "1.14.0-alpha.2",
        "1.14.0-alpha.10",
        "1.14.0-beta",
        "1.14.0",
        "1.14.1",
    ];
    for (i, &version) in versions.iter().enumerate() {
        for &earlier in &versions[..i] {
            assert!(version_is_newer(version, earlier).unwrap());
            assert!(!version_is_newer(earlier, version).unwrap());
        }
        assert!(!version_is_newer(version, version).unwrap());
    }
    assert!(version_is_newer("18446744073709551616.0.0", "18446744073709551615.0.0").unwrap());
    for invalid in [
        "1.14",
        "v1.14.0",
        "01.14.0",
        "1.14.0-01",
        "1.14.0-a..b",
        "1.14.0+build",
        "1.14.0-",
    ] {
        assert!(version_is_newer(invalid, "1.14.0").is_err());
    }
}
