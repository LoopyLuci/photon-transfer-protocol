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

impl Drop for EncryptionKey {
    fn drop(&mut self) {
        // Overwrite the key so it does not linger in freed memory.
        for byte in self.0.iter_mut() {
            // SAFETY: `byte` is a valid, aligned, exclusive reference into the key.
            unsafe { std::ptr::write_volatile(byte, 0) };
        }
        std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
    }
}

impl fmt::Debug for EncryptionKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("EncryptionKey(<redacted>)")
    }
}

/// Compresses `data` with zstd.
pub fn compress(data: &[u8]) -> Result<Vec<u8>, String> {
    zstd::encode_all(data, ZSTD_LEVEL).map_err(|e| format!("zstd compression failed: {e}"))
}

/// Largest file a compressed transfer may carry, in bytes before compression.
/// The decoder stops expanding a body at this size, so a crafted transfer cannot
/// exhaust memory. The encoder refuses larger files, so a valid transfer fits.
pub const MAX_PLAINTEXT_BYTES: usize = 64 * 1024 * 1024;

/// Decompresses zstd `data`, refusing to produce more than `max_output` bytes.
pub fn decompress(data: &[u8], max_output: usize) -> Result<Vec<u8>, String> {
    use std::io::Read;

    let decoder =
        zstd::stream::Decoder::new(data).map_err(|e| format!("zstd decompression failed: {e}"))?;
    let mut out = Vec::new();
    // One byte past the limit is read on purpose, so an overlong body is detected.
    decoder
        .take((max_output as u64).saturating_add(1))
        .read_to_end(&mut out)
        .map_err(|e| format!("zstd decompression failed: {e}"))?;
    if out.len() > max_output {
        return Err(format!("decompressed data exceeds {max_output} bytes"));
    }
    Ok(out)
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
        assert_eq!(decompress(&packed, data.len()).unwrap(), data);
    }

    #[test]
    fn decompression_refuses_output_past_the_limit() {
        let data = vec![0u8; 1_000_000];
        let packed = compress(&data).unwrap();
        assert!(packed.len() < 10_000, "a zero run should compress hard");
        assert!(decompress(&packed, 999_999).is_err());
        assert_eq!(decompress(&packed, 1_000_000).unwrap().len(), 1_000_000);
    }

    #[test]
    fn corrupt_compressed_data_is_an_error() {
        assert!(decompress(b"not zstd at all", 1_000).is_err());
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
