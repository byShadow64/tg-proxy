use aes::Aes256;
use ctr::cipher::{KeyIvInit, StreamCipher};
use sha2::{Digest, Sha256};

pub(crate) const INIT_LEN: usize = 64;
const MATERIAL_START: usize = 8;
const TAIL_START: usize = 56;
const KEY_LEN: usize = 32;
pub(crate) type Cipher = ctr::Ctr128BE<Aes256>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Transport {
    Abridged,
    Intermediate,
    PaddedIntermediate,
}

impl Transport {
    fn tag(self) -> [u8; 4] {
        [match self {
            Self::Abridged => 0xef,
            Self::Intermediate => 0xee,
            Self::PaddedIntermediate => 0xdd,
        }; 4]
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct DataCenter {
    pub id: u16,
    pub media: bool,
    pub test: bool,
}

impl DataCenter {
    fn signed(self) -> i16 {
        let id = self.id as i16;
        if self.media { -id } else { id }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HandshakeError {
    InvalidTransport,
    UnsupportedDataCenter,
}

pub(crate) struct Handshake {
    pub(crate) data_center: DataCenter,
    pub(crate) transport: Transport,
    client_material: [u8; 48],
}

fn cipher(material: &[u8], secret: Option<&[u8; 16]>) -> Cipher {
    let (prekey, iv) = material.split_at(KEY_LEN);
    let cipher = match secret {
        Some(secret) => {
            let mut hash = Sha256::new();
            hash.update(prekey);
            hash.update(secret);
            Cipher::new_from_slices(&hash.finalize(), iv)
        }
        None => Cipher::new_from_slices(prekey, iv),
    };
    cipher.expect("fixed key and IV lengths")
}

pub(crate) fn inspect(
    init: &[u8; INIT_LEN],
    secret: &[u8; 16],
    force_test_dc: bool,
) -> Result<Handshake, HandshakeError> {
    let mut plain = *init;
    let client_material: [u8; 48] = init[MATERIAL_START..TAIL_START]
        .try_into()
        .expect("fixed key and IV");
    cipher(&client_material, Some(secret)).apply_keystream(&mut plain);
    let transport = match plain[56..60] {
        [0xef, 0xef, 0xef, 0xef] => Transport::Abridged,
        [0xee, 0xee, 0xee, 0xee] => Transport::Intermediate,
        [0xdd, 0xdd, 0xdd, 0xdd] => Transport::PaddedIntermediate,
        _ => return Err(HandshakeError::InvalidTransport),
    };
    let dc = i16::from_le_bytes([plain[60], plain[61]]);
    let magnitude = dc.unsigned_abs();
    let test = force_test_dc || magnitude >= 10_000;
    let id = if magnitude >= 10_000 {
        magnitude - 10_000
    } else {
        magnitude
    };
    let supported = if test {
        matches!(id, 1..=3)
    } else {
        matches!(id, 1..=5 | 203)
    };
    if !supported {
        return Err(HandshakeError::UnsupportedDataCenter);
    }
    Ok(Handshake {
        data_center: DataCenter {
            id,
            media: dc < 0,
            test,
        },
        transport,
        client_material,
    })
}

fn permitted_prefix(init: &[u8; INIT_LEN]) -> bool {
    init[0] != 0xef
        && !matches!(
            &init[..4],
            b"HEAD"
                | b"POST"
                | b"GET "
                | b"OPTI"
                | b"\xee\xee\xee\xee"
                | b"\xdd\xdd\xdd\xdd"
                | b"\x16\x03\x01\x02"
        )
        && init[4..8] != [0; 4]
}

fn encode_tail(
    init: &mut [u8; INIT_LEN],
    transport: Transport,
    signed_dc: i16,
    secret: Option<&[u8; 16]>,
) {
    let mut stream = cipher(&init[MATERIAL_START..TAIL_START], secret);
    stream.apply_keystream(&mut [0; TAIL_START]);
    init[56..60].copy_from_slice(&transport.tag());
    init[60..62].copy_from_slice(&signed_dc.to_le_bytes());
    stream.apply_keystream(&mut init[TAIL_START..]);
}

impl Handshake {
    pub(crate) fn relay_init(&self) -> Result<[u8; INIT_LEN], getrandom::Error> {
        let mut init = [0; INIT_LEN];
        loop {
            getrandom::fill(&mut init)?;
            if permitted_prefix(&init) {
                break;
            }
        }
        encode_tail(&mut init, self.transport, self.data_center.signed(), None);
        Ok(init)
    }

    pub(crate) fn ciphers(&self, secret: &[u8; 16], relay: &[u8; INIT_LEN]) -> [Cipher; 4] {
        let mut client_reverse = self.client_material;
        client_reverse.reverse();
        let relay_material = &relay[MATERIAL_START..TAIL_START];
        let mut relay_reverse = [0; 48];
        relay_reverse.copy_from_slice(relay_material);
        relay_reverse.reverse();
        let mut client_read = cipher(&self.client_material, Some(secret));
        let client_write = cipher(&client_reverse, Some(secret));
        let mut relay_write = cipher(relay_material, None);
        let relay_read = cipher(&relay_reverse, None);
        client_read.apply_keystream(&mut [0; INIT_LEN]);
        relay_write.apply_keystream(&mut [0; INIT_LEN]);
        [client_read, relay_write, relay_read, client_write]
    }
}

#[cfg(test)]
pub(crate) mod fixtures {
    use super::*;

    pub(crate) fn client_init(
        secret: &[u8; 16],
        signed_dc: i16,
    ) -> ([u8; INIT_LEN], Cipher, Cipher) {
        let mut init = std::array::from_fn(|i| (i + 1) as u8);
        encode_tail(
            &mut init,
            Transport::PaddedIntermediate,
            signed_dc,
            Some(secret),
        );
        let mut forward = cipher(&init[MATERIAL_START..TAIL_START], Some(secret));
        forward.apply_keystream(&mut [0; INIT_LEN]);
        let mut reverse = init[MATERIAL_START..TAIL_START].to_vec();
        reverse.reverse();
        (init, forward, cipher(&reverse, Some(secret)))
    }

    pub(crate) fn relay_peer(init: &[u8; INIT_LEN]) -> (Cipher, Cipher) {
        relay_peer_for_dc(init, 2)
    }

    pub(crate) fn relay_peer_for_dc(init: &[u8; INIT_LEN], signed_dc: i16) -> (Cipher, Cipher) {
        let mut incoming = cipher(&init[MATERIAL_START..TAIL_START], None);
        let mut clear = *init;
        incoming.apply_keystream(&mut clear);
        assert_eq!(&clear[56..60], &[0xdd, 0xdd, 0xdd, 0xdd]);
        assert_eq!(&clear[60..62], &signed_dc.to_le_bytes());
        let mut reverse = init[MATERIAL_START..TAIL_START].to_vec();
        reverse.reverse();
        (incoming, cipher(&reverse, None))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_python_reference_encrypted_media_test_handshake() {
        // Generated with Python cryptography using prekey/IV bytes 9..56,
        // a 0x5a secret, transport 0xee, signed DC -10002 and padding 0x0001.
        let mut init: [u8; INIT_LEN] = std::array::from_fn(|i| (i + 1) as u8);
        init[56..].copy_from_slice(&[81, 84, 108, 218, 119, 67, 71, 253]);
        let handshake = inspect(&init, &[0x5a; 16], false).unwrap();
        assert_eq!(handshake.transport, Transport::Intermediate);
        assert_eq!(
            handshake.data_center,
            DataCenter {
                id: 2,
                media: true,
                test: true
            }
        );
        assert_eq!(handshake.data_center.signed(), -2);
        assert_eq!(
            inspect(&init, &[0x00; 16], false).err(),
            Some(HandshakeError::InvalidTransport)
        );
    }

    #[test]
    fn rejects_zero_reserved_and_unknown_data_centers() {
        for dc in [0, i16::MIN, 6, 10004, -10000] {
            let (init, _, _) = fixtures::client_init(&[0x5a; 16], dc);
            assert_eq!(
                inspect(&init, &[0x5a; 16], false).err(),
                Some(HandshakeError::UnsupportedDataCenter)
            );
        }
    }
}
