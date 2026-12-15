use std::{fmt, net::IpAddr};

use data_encoding::HEXLOWER;
use ring::signature::{self, UnparsedPublicKey};
use serde::{Deserialize, Serialize, de::DeserializeOwned};

use crate::wire::{bounded_base64, fixed_base64};

const LEASE_PREFIX: &str = "TGL1.";
const LEASE_CONTEXT: &[u8] = b"TGPROXY_REGISTRY_LEASE_V1\0";
const DESCRIPTOR_CONTEXT: &[u8] = b"TGPROXY_REGISTRY_DESCRIPTOR_V1\0";
const CONFIG_CONTEXT: &[u8] = b"TGPROXY_REGISTRY_CONFIG_V1\0";
const ACCESS: &str = "registered-device-public";
const PROTOCOL: &str = "helper-v2-lease";
const MAX_LEASE_TTL: u64 = 600;
const MAX_CLOCK_AHEAD: u64 = 30;
const MAX_ENVELOPE: usize = 8192;
const MAX_PAYLOAD: usize = 4096;
const MAX_SIGNATURE: usize = 72;

// DER SubjectPublicKeyInfo for id-ecPublicKey / prime256v1, with an
// uncompressed 65-byte SEC1 point after the zero-unused-bits marker.
const P256_SPKI_PREFIX: &[u8] = &[
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
    0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RegistryError {
    InvalidKey,
    InvalidData,
    InvalidSignature,
    Expired,
}

impl fmt::Display for RegistryError {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        out.write_str(match self {
            Self::InvalidKey => "Invalid Helper registry key",
            Self::InvalidData => "Invalid Helper registry data",
            Self::InvalidSignature => "Invalid Helper registry signature",
            Self::Expired => "Invalid Helper registry validity interval",
        })
    }
}

impl std::error::Error for RegistryError {}

/// Trusted P-256 key for existing Helper registry envelopes and leases.
pub struct RegistryKey([u8; 65]);

impl RegistryKey {
    pub fn from_spki(value: &str) -> Result<Self, RegistryError> {
        let value = bounded_base64(value, 128).ok_or(RegistryError::InvalidKey)?;
        Self::from_der(&value)
    }

    pub(crate) fn from_der(bytes: &[u8]) -> Result<Self, RegistryError> {
        let point: [u8; 65] = bytes
            .strip_prefix(P256_SPKI_PREFIX)
            .and_then(|bytes| bytes.try_into().ok())
            .ok_or(RegistryError::InvalidKey)?;
        if point[0] != 4 {
            return Err(RegistryError::InvalidKey);
        }
        // Ring checks the SEC1 point lies on the curve during verification.
        Ok(Self(point))
    }

    pub fn verify_lease(
        &self,
        token: &str,
        binding: &LeaseBinding,
        now: u64,
    ) -> Result<LeaseClaims, RegistryError> {
        if token.len() > 512 {
            return Err(RegistryError::InvalidData);
        }
        let (payload, signature) = token
            .strip_prefix(LEASE_PREFIX)
            .and_then(|suffix| suffix.split_once('.'))
            .ok_or(RegistryError::InvalidData)?;
        let payload = fixed_base64::<113>(payload).ok_or(RegistryError::InvalidData)?;
        self.verify_signature(LEASE_CONTEXT, &payload, signature)?;
        if payload[0] != 1 {
            return Err(RegistryError::InvalidData);
        }
        let claims = LeaseClaims {
            helper_id: payload[1..17].try_into().expect("fixed Helper ID field"),
            device_id: payload[17..49].try_into().expect("fixed device ID field"),
            fingerprint: payload[49..81].try_into().expect("fixed certificate field"),
            issued_at: u64::from_be_bytes(
                payload[81..89].try_into().expect("fixed issue-time field"),
            ),
            expires_at: u64::from_be_bytes(
                payload[89..97].try_into().expect("fixed expiry-time field"),
            ),
            lease_id: payload[97..113].try_into().expect("fixed lease ID field"),
        };
        if binding.helper_id != claims.helper_id
            || binding.fingerprint != claims.fingerprint
            || binding.device_id.is_some_and(|id| id != claims.device_id)
        {
            return Err(RegistryError::InvalidData);
        }
        verify_times(claims.issued_at, claims.expires_at, now)?;
        Ok(claims)
    }

    pub fn verify_descriptor(
        &self,
        envelope: &[u8],
        expected_address: IpAddr,
        now: u64,
    ) -> Result<HelperDescriptor, RegistryError> {
        let value: DescriptorFields = self.verify_envelope(DESCRIPTOR_CONTEXT, envelope)?;
        if value.v != 1 || value.protocol != PROTOCOL || value.access != ACCESS || value.port == 0 {
            return Err(RegistryError::InvalidData);
        }
        let ip = parse_ip(&value.ip)?;
        if ip != expected_address {
            return Err(RegistryError::InvalidData);
        }
        verify_times(value.iat, value.exp, now)?;
        Ok(HelperDescriptor {
            helper_id: fixed_base64(&value.helper_id).ok_or(RegistryError::InvalidData)?,
            fingerprint: fingerprint(&value.fingerprint)?,
            ip,
            port: value.port,
            issued_at: value.iat,
            expires_at: value.exp,
        })
    }

    pub fn verify_helper_config(
        &self,
        envelope: &[u8],
        expected_fingerprint: &[u8; 32],
        port: u16,
        now: u64,
    ) -> Result<HelperConfig, RegistryError> {
        let value: ConfigFields = self.verify_envelope(CONFIG_CONTEXT, envelope)?;
        if value.v != 1
            || value.access != ACCESS
            || value.port == 0
            || value.port != port
            || !(1..=32).contains(&value.max_device_connections)
            || &fingerprint(&value.fingerprint)? != expected_fingerprint
        {
            return Err(RegistryError::InvalidData);
        }
        verify_times(value.iat, value.exp, now)?;
        Ok(HelperConfig {
            helper_id: fixed_base64(&value.helper_id).ok_or(RegistryError::InvalidData)?,
            ip: parse_ip(&value.ip)?,
            enabled: value.enabled,
            max_device_connections: value.max_device_connections,
            expires_at: value.exp,
        })
    }

    fn verify_envelope<T: DeserializeOwned + Serialize>(
        &self,
        context: &[u8],
        envelope: &[u8],
    ) -> Result<T, RegistryError> {
        if envelope.len() > MAX_ENVELOPE {
            return Err(RegistryError::InvalidData);
        }
        let envelope: Envelope =
            serde_json::from_slice(envelope).map_err(|_| RegistryError::InvalidData)?;
        if envelope.v != 1 {
            return Err(RegistryError::InvalidData);
        }
        let payload =
            bounded_base64(&envelope.payload, MAX_PAYLOAD).ok_or(RegistryError::InvalidData)?;
        self.verify_signature(context, &payload, &envelope.signature)?;
        let value: T = serde_json::from_slice(&payload).map_err(|_| RegistryError::InvalidData)?;
        let canonical = serde_json::to_vec(&value).map_err(|_| RegistryError::InvalidData)?;
        if canonical != *payload {
            return Err(RegistryError::InvalidData);
        }
        Ok(value)
    }

    fn verify_signature(
        &self,
        context: &[u8],
        payload: &[u8],
        signature: &str,
    ) -> Result<(), RegistryError> {
        let signature = bounded_base64(signature, MAX_SIGNATURE)
            .filter(|value| value.len() >= 8)
            .ok_or(RegistryError::InvalidSignature)?;
        let mut message = Vec::with_capacity(context.len() + payload.len());
        message.extend_from_slice(context);
        message.extend_from_slice(payload);
        UnparsedPublicKey::new(&signature::ECDSA_P256_SHA256_ASN1, &self.0)
            .verify(&message, &signature)
            .map_err(|_| RegistryError::InvalidSignature)
    }
}

#[derive(Debug, Eq, PartialEq)]
pub struct LeaseBinding {
    pub helper_id: [u8; 16],
    pub fingerprint: [u8; 32],
    pub device_id: Option<[u8; 32]>,
}

#[derive(Debug, Eq, PartialEq)]
pub struct LeaseClaims {
    pub helper_id: [u8; 16],
    pub device_id: [u8; 32],
    pub fingerprint: [u8; 32],
    pub issued_at: u64,
    pub expires_at: u64,
    pub lease_id: [u8; 16],
}

#[derive(Debug, Eq, PartialEq)]
pub struct HelperDescriptor {
    pub helper_id: [u8; 16],
    pub fingerprint: [u8; 32],
    pub ip: IpAddr,
    pub port: u16,
    pub issued_at: u64,
    pub expires_at: u64,
}

#[derive(Debug, Eq, PartialEq)]
pub struct HelperConfig {
    pub helper_id: [u8; 16],
    pub ip: IpAddr,
    pub enabled: bool,
    pub max_device_connections: u8,
    pub expires_at: u64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope {
    v: u8,
    payload: String,
    signature: String,
}

// Signed JSON wire fields appear in ASCII key sort order.
#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct DescriptorFields {
    access: String,
    exp: u64,
    fingerprint: String,
    helper_id: String,
    iat: u64,
    ip: String,
    port: u16,
    protocol: String,
    v: u8,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ConfigFields {
    access: String,
    enabled: bool,
    exp: u64,
    fingerprint: String,
    helper_id: String,
    iat: u64,
    ip: String,
    max_device_connections: u8,
    port: u16,
    v: u8,
}

fn fingerprint(value: &str) -> Result<[u8; 32], RegistryError> {
    if value.len() != 64 {
        return Err(RegistryError::InvalidData);
    }
    HEXLOWER
        .decode(value.as_bytes())
        .ok()
        .and_then(|bytes| bytes.try_into().ok())
        .ok_or(RegistryError::InvalidData)
}

fn parse_ip(value: &str) -> Result<IpAddr, RegistryError> {
    if value.len() > 45 || value.contains('%') {
        return Err(RegistryError::InvalidData);
    }
    let address = value
        .parse::<IpAddr>()
        .map_err(|_| RegistryError::InvalidData)?;
    if address.is_unspecified() || address.is_multicast() {
        return Err(RegistryError::InvalidData);
    }
    let canonical = match address {
        IpAddr::V6(v6) if v6.to_ipv4_mapped().is_some() => {
            let segments = v6.segments();
            format!("::ffff:{:x}:{:x}", segments[6], segments[7])
        }
        _ => address.to_string(),
    };
    if canonical != value {
        return Err(RegistryError::InvalidData);
    }
    Ok(address)
}

fn verify_times(issued_at: u64, expires_at: u64, now: u64) -> Result<(), RegistryError> {
    if expires_at <= issued_at
        || expires_at - issued_at > MAX_LEASE_TTL
        || issued_at > now.saturating_add(MAX_CLOCK_AHEAD)
    {
        return Err(RegistryError::InvalidData);
    }
    if expires_at <= now {
        return Err(RegistryError::Expired);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use data_encoding::BASE64URL_NOPAD;
    use ring::rand::SystemRandom;
    use ring::signature::{ECDSA_P256_SHA256_ASN1_SIGNING, EcdsaKeyPair, KeyPair};

    #[derive(Deserialize)]
    struct Vector {
        registry_public_key: String,
        descriptor: serde_json::Value,
        ip: IpAddr,
        device_id: String,
        lease: String,
        now: u64,
    }

    fn fixture() -> Vector {
        serde_json::from_str(include_str!(
            "../../../../tests/fixtures/helper_registry_v1.json"
        ))
        .unwrap()
    }

    #[test]
    fn verifies_python_kotlin_registry_descriptor_and_lease_fixture() {
        let fixture = fixture();
        let key = RegistryKey::from_spki(&fixture.registry_public_key).unwrap();
        let envelope = serde_json::to_vec(&fixture.descriptor).unwrap();
        let descriptor = key
            .verify_descriptor(&envelope, fixture.ip, fixture.now)
            .unwrap();
        let binding = LeaseBinding {
            helper_id: descriptor.helper_id,
            fingerprint: descriptor.fingerprint,
            device_id: Some(fingerprint(&fixture.device_id).unwrap()),
        };
        let claims = key
            .verify_lease(&fixture.lease, &binding, fixture.now)
            .unwrap();
        assert_eq!(claims.helper_id, descriptor.helper_id);
        assert_eq!(claims.device_id, binding.device_id.unwrap());
        assert_eq!(claims.fingerprint, descriptor.fingerprint);
        assert_eq!(claims.issued_at, fixture.now);
        assert_eq!(claims.expires_at, fixture.now + MAX_LEASE_TTL);
        assert_eq!(descriptor.port, 8444);
    }

    #[test]
    fn leases_enforce_fixed_wire_binds_signatures_and_expiry() {
        let fixture = fixture();
        let key = RegistryKey::from_spki(&fixture.registry_public_key).unwrap();
        let envelope = serde_json::to_vec(&fixture.descriptor).unwrap();
        let descriptor = key
            .verify_descriptor(&envelope, fixture.ip, fixture.now)
            .unwrap();
        let mut binding = LeaseBinding {
            helper_id: descriptor.helper_id,
            fingerprint: descriptor.fingerprint,
            device_id: Some([0; 32]),
        };
        assert_eq!(
            key.verify_lease(&fixture.lease, &binding, fixture.now),
            Err(RegistryError::InvalidData)
        );
        binding.device_id = None;
        assert_eq!(
            key.verify_lease(&fixture.lease, &binding, fixture.now - MAX_CLOCK_AHEAD - 1),
            Err(RegistryError::InvalidData)
        );
        assert_eq!(
            key.verify_lease(&fixture.lease, &binding, fixture.now + MAX_LEASE_TTL),
            Err(RegistryError::Expired)
        );
        assert_eq!(
            key.verify_descriptor(&envelope, "192.0.2.1".parse().unwrap(), fixture.now),
            Err(RegistryError::InvalidData)
        );
        let (payload, signature) = fixture
            .lease
            .strip_prefix(LEASE_PREFIX)
            .unwrap()
            .split_once('.')
            .unwrap();
        let mut changed = fixed_base64::<113>(payload).unwrap();
        changed[112] ^= 0x80;
        let broken = format!(
            "{LEASE_PREFIX}{}.{signature}",
            BASE64URL_NOPAD.encode(&changed)
        );
        assert_eq!(
            key.verify_lease(&broken, &binding, fixture.now),
            Err(RegistryError::InvalidSignature)
        );
        assert!(RegistryKey::from_spki(&(fixture.registry_public_key + "=")).is_err());
    }

    #[test]
    fn helper_config_is_certificate_port_and_context_bound() {
        let random = SystemRandom::new();
        let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &random).unwrap();
        let signing_key =
            EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, pkcs8.as_ref(), &random)
                .unwrap();
        let spki = [P256_SPKI_PREFIX, signing_key.public_key().as_ref()].concat();
        let key = RegistryKey::from_spki(&BASE64URL_NOPAD.encode(&spki)).unwrap();
        let cert = [0x33; 32];
        let now = 1_800_000_000;
        let canonical = serde_json::to_vec(&ConfigFields {
            access: ACCESS.to_owned(),
            enabled: false,
            exp: now + 60,
            fingerprint: HEXLOWER.encode(&cert),
            helper_id: BASE64URL_NOPAD.encode(&[0x01; 16]),
            iat: now,
            ip: "::ffff:c000:280".to_owned(),
            max_device_connections: 16,
            port: 8444,
            v: 1,
        })
        .unwrap();
        let envelope = |context: &[u8], payload: &[u8]| {
            let signed = signing_key
                .sign(&random, &[context, payload].concat())
                .unwrap();
            serde_json::to_vec(&serde_json::json!({
                "v": 1,
                "payload": BASE64URL_NOPAD.encode(payload),
                "signature": BASE64URL_NOPAD.encode(signed.as_ref())
            }))
            .unwrap()
        };
        let correct = envelope(CONFIG_CONTEXT, &canonical);
        let config = key
            .verify_helper_config(&correct, &cert, 8444, now)
            .unwrap();
        assert!(!config.enabled);
        assert_eq!(config.max_device_connections, 16);
        assert_eq!(
            key.verify_helper_config(&correct, &[0; 32], 8444, now),
            Err(RegistryError::InvalidData)
        );
        assert_eq!(
            key.verify_helper_config(&correct, &cert, 8443, now),
            Err(RegistryError::InvalidData)
        );
        let wrong_context = envelope(LEASE_CONTEXT, &canonical);
        assert_eq!(
            key.verify_helper_config(&wrong_context, &cert, 8444, now),
            Err(RegistryError::InvalidSignature)
        );
        let mut noncanonical = canonical;
        noncanonical.insert(1, b' ');
        let noncanonical = envelope(CONFIG_CONTEXT, &noncanonical);
        assert_eq!(
            key.verify_helper_config(&noncanonical, &cert, 8444, now),
            Err(RegistryError::InvalidData)
        );
    }
}
