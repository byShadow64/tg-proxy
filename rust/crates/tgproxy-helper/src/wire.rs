use data_encoding::BASE64URL_NOPAD;
use zeroize::Zeroizing;

pub(crate) fn bounded_base64(value: &str, max: usize) -> Option<Zeroizing<Vec<u8>>> {
    if value.is_empty() || value.len() > max * 2 {
        return None;
    }
    let bytes = Zeroizing::new(BASE64URL_NOPAD.decode(value.as_bytes()).ok()?);
    if bytes.len() > max || Zeroizing::new(BASE64URL_NOPAD.encode(&bytes)).as_str() != value {
        return None;
    }
    Some(bytes)
}

pub(crate) fn fixed_base64<const N: usize>(value: &str) -> Option<[u8; N]> {
    bounded_base64(value, N)?.as_slice().try_into().ok()
}
