//! SHA-256 helpers used for transfer integrity checks.

use sha2::{Digest, Sha256};

/// Returns the SHA-256 digest of `data` as raw bytes.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut out = [0u8; 32];
    out.copy_from_slice(&Sha256::digest(data));
    out
}

/// Returns the SHA-256 digest of `data` as a lowercase hex string.
pub fn sha256_hex(data: &[u8]) -> String {
    hex::encode(sha256(data))
}
