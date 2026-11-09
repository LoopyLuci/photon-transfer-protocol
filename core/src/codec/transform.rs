//! Optional body transforms applied to the file before fountain coding.
//!
//! Encoding order is: zstd compression, then AES-256-GCM encryption. Decoding
//! reverses it. The packet header records which steps were applied.

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Key, Nonce};
use std::fmt;

use crate::codec::packet::NONCE_LEN;

/// zstd level used for transfers. Level 3 is zstd's default trade-off.
const ZSTD_LEVEL: i32 = 3;

/// A 256-bit AES key. Debug output is redacted so keys never reach logs.
#[derive(Clone, PartialEq, Eq)]
pub struct EncryptionKey(pub [u8; 32]);

impl fmt::Debug for EncryptionKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("EncryptionKey(<redacted>)")
    }
}

/// Compresses `data` with zstd.
pub fn compress(data: &[u8]) -> Result<Vec<u8>, String> {
    zstd::encode_all(data, ZSTD_LEVEL).map_err(|e| format!("zstd compression failed: {e}"))
}

/// Decompresses zstd `data`.
pub fn decompress(data: &[u8]) -> Result<Vec<u8>, String> {
    zstd::decode_all(data).map_err(|e| format!("zstd decompression failed: {e}"))
}

/// Draws a fresh random AES-GCM nonce from the operating system.
pub fn random_nonce() -> Result<[u8; NONCE_LEN], String> {
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::getrandom(&mut nonce).map_err(|e| format!("random nonce unavailable: {e}"))?;
    Ok(nonce)
}

/// Encrypts `plaintext`. The result is the ciphertext followed by the 16-byte tag.
pub fn encrypt(
    key: &EncryptionKey,
    nonce: &[u8; NONCE_LEN],
    plaintext: &[u8],
) -> Result<Vec<u8>, String> {
    let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key.0));
    cipher
        .encrypt(Nonce::from_slice(nonce), plaintext)
        .map_err(|_| "encryption failed".to_string())
}

/// Decrypts and authenticates `ciphertext` produced by [`encrypt`].
pub fn decrypt(
    key: &EncryptionKey,
    nonce: &[u8; NONCE_LEN],
    ciphertext: &[u8],
) -> Result<Vec<u8>, String> {
    let cipher = Aes256Gcm::new(Key::<Aes256Gcm>::from_slice(&key.0));
    cipher
        .decrypt(Nonce::from_slice(nonce), ciphertext)
        .map_err(|_| "decryption failed: wrong key or corrupted data".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compression_round_trips_and_shrinks_repetitive_data() {
        let data = vec![b'a'; 10_000];
        let packed = compress(&data).unwrap();
        assert!(packed.len() < data.len() / 10);
        assert_eq!(decompress(&packed).unwrap(), data);
    }

    #[test]
    fn encryption_round_trips_and_rejects_wrong_key() {
        let key = EncryptionKey([7; 32]);
        let other = EncryptionKey([8; 32]);
        let nonce = [1; NONCE_LEN];
        let sealed = encrypt(&key, &nonce, b"secret").unwrap();
        assert_eq!(decrypt(&key, &nonce, &sealed).unwrap(), b"secret");
        assert!(decrypt(&other, &nonce, &sealed).is_err());
    }

    #[test]
    fn key_debug_output_is_redacted() {
        let text = format!("{:?}", EncryptionKey([0xAA; 32]));
        assert!(!text.contains("aa"));
        assert!(text.contains("redacted"));
    }
}
