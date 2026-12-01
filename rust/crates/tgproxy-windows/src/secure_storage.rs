use std::io;
use std::ptr::{null, null_mut};

use base64::{Engine as _, engine::general_purpose::STANDARD};
use windows_sys::Win32::Foundation::LocalFree;
use windows_sys::Win32::Security::Cryptography::{
    CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
};
use zeroize::{Zeroize, Zeroizing};

/// A decrypted profile value. It is intentionally not printable with `Debug` or `Display`.
pub struct UnprotectedToken(Zeroizing<String>);

impl UnprotectedToken {
    pub fn as_str(&self) -> &str {
        self.0.as_str()
    }
}

/// Store a UTF-8 token using the existing current-user DPAPI and Base64 envelope.
pub fn protect_token(token: &str) -> io::Result<String> {
    if token.is_empty() {
        return Ok(String::new());
    }
    let input = input_blob(token.as_bytes())?;
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: the source is readable for the advertised size, and DPAPI writes the output
    // structure only through this live mutable pointer. No prompt or entropy is used.
    let result = unsafe {
        CryptProtectData(
            &input,
            windows_sys::w!("TG WS Proxy helper token"),
            null(),
            null(),
            null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        )
    };
    if result == 0 {
        return Err(io::Error::last_os_error());
    }
    let output = LocalBlob(output);
    Ok(STANDARD.encode(output.as_bytes()?))
}

/// Load a token previously saved by either desktop implementation.
pub fn unprotect_token(value: &str) -> io::Result<UnprotectedToken> {
    if value.is_empty() {
        return Ok(UnprotectedToken(Zeroizing::new(String::new())));
    }
    let ciphertext = STANDARD.decode(value).map_err(|_| invalid_ciphertext())?;
    let input = input_blob(&ciphertext)?;
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: the source and output structure stay live for the call. A null description
    // argument tells DPAPI not to return a second allocation.
    let result = unsafe {
        CryptUnprotectData(
            &input,
            null_mut(),
            null(),
            null(),
            null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        )
    };
    if result == 0 {
        return Err(io::Error::last_os_error());
    }
    let output = LocalBlob(output);
    let plaintext = std::str::from_utf8(output.as_bytes()?).map_err(|_| invalid_ciphertext())?;
    Ok(UnprotectedToken(Zeroizing::new(plaintext.to_owned())))
}

fn input_blob(bytes: &[u8]) -> io::Result<CRYPT_INTEGER_BLOB> {
    let length = u32::try_from(bytes.len())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "DPAPI input is too large"))?;
    // Win32's input DATA_BLOB contains a writable pointer type, but the documented API
    // only reads the input buffer. Its backing slice outlives the call sites above.
    Ok(CRYPT_INTEGER_BLOB {
        cbData: length,
        pbData: bytes.as_ptr().cast_mut(),
    })
}

fn invalid_ciphertext() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid stored DPAPI value")
}

/// Takes ownership of the LocalAlloc buffer returned by a successful DPAPI call.
struct LocalBlob(CRYPT_INTEGER_BLOB);

impl LocalBlob {
    fn as_bytes(&self) -> io::Result<&[u8]> {
        let length = self.0.cbData as usize;
        if length == 0 {
            return Ok(&[]);
        }
        if self.0.pbData.is_null() || length > isize::MAX as usize {
            return Err(invalid_ciphertext());
        }
        // SAFETY: DPAPI succeeded and returned a buffer of exactly this length.
        Ok(unsafe { std::slice::from_raw_parts(self.0.pbData, length) })
    }
}

impl Drop for LocalBlob {
    fn drop(&mut self) {
        if self.0.pbData.is_null() {
            return;
        }
        let length = self.0.cbData as usize;
        // SAFETY: the allocation belongs exclusively to this guard and remains valid
        // until LocalFree. Copy any needed bytes before zeroing the Win32 buffer.
        unsafe {
            if length <= isize::MAX as usize {
                std::slice::from_raw_parts_mut(self.0.pbData, length).zeroize();
            }
            LocalFree(self.0.pbData.cast());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dpapi_round_trip_preserves_utf8_and_empty_profile_values() {
        let fixture = "synthetic-helper-token-01-Пример";
        let protected = protect_token(fixture).unwrap();
        assert_ne!(protected, fixture);
        assert_eq!(unprotect_token(&protected).unwrap().as_str(), fixture);
        assert!(protect_token("").unwrap().is_empty());
        assert!(unprotect_token("").unwrap().as_str().is_empty());
    }

    #[test]
    fn rejects_malformed_and_modified_ciphertext() {
        assert!(unprotect_token("not base64!").is_err());
        let protected = protect_token("synthetic-helper-token-02").unwrap();
        let mut bytes = STANDARD.decode(protected).unwrap();
        let last = bytes.last_mut().unwrap();
        *last ^= 1;
        assert!(unprotect_token(&STANDARD.encode(bytes)).is_err());
    }
}
