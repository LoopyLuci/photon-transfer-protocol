//! Fountain encoder: turns a file into a stream of LT packets.

use crate::codec::lt;
use crate::codec::packet::{self, Header, FLAG_COMPRESSED, FLAG_ENCRYPTED, NONCE_LEN};
use crate::codec::session_config::SessionConfig;
use crate::codec::transform;
use crate::hash;

/// Packets emitted beyond `k`, so that very small transfers still carry
/// enough equations for the peeling decoder to finish.
const MIN_SLACK: usize = 8;

/// Encodes a file into LT packets for one session.
pub struct Encoder {
    config: SessionConfig,
}

impl Encoder {
    /// Validates `config` and creates an encoder for it.
    pub fn new(config: SessionConfig) -> Result<Self, String> {
        if config.symbol_bytes == 0 {
            return Err("symbol_bytes must be non-zero".to_string());
        }
        if u32::try_from(config.symbol_bytes).is_err() {
            return Err("symbol_bytes must fit in 32 bits".to_string());
        }
        if !config.target_overhead.is_finite() || config.target_overhead < 1.0 {
            return Err("target_overhead must be a finite value >= 1.0".to_string());
        }
        Ok(Encoder { config })
    }

    /// Encodes `data` into packets. The file is compressed and encrypted first,
    /// per the session config. An empty file still yields packets, so the
    /// receiver always learns the transfer geometry.
    pub fn encode(&mut self, data: &[u8]) -> Result<Vec<Vec<u8>>, String> {
        let (body, flags, nonce) = self.prepare_body(data)?;

        let symbol_bytes = self.config.symbol_bytes;
        let k = body.len().div_ceil(symbol_bytes).max(1);
        let k32 = u32::try_from(k).map_err(|_| "payload needs too many symbols".to_string())?;

        // Zero-pad the last symbol; `body_len` trims it again on decode.
        let mut source = vec![0u8; k * symbol_bytes];
        source[..body.len()].copy_from_slice(&body);
        let symbols: Vec<&[u8]> = source.chunks_exact(symbol_bytes).collect();

        let cdf = lt::degree_cdf(k);
        let body_sha256 = hash::sha256(&body);
        let target = (k as f64 * f64::from(self.config.target_overhead)).ceil() as usize;
        let count = target.max(k + MIN_SLACK);
        let count32 = u32::try_from(count).map_err(|_| "too many packets requested".to_string())?;

        let mut packets = Vec::with_capacity(count);
        for seq in 0..count32 {
            let mut payload = vec![0u8; symbol_bytes];
            for &index in &lt::neighbours(seq, k, &cdf) {
                lt::xor_into(&mut payload, symbols[index]);
            }
            let header = Header {
                seq,
                k: k32,
                symbol_bytes: symbol_bytes as u32,
                body_len: body.len() as u64,
                body_sha256,
                flags,
                nonce,
            };
            packets.push(packet::write_packet(&header, &payload));
        }
        Ok(packets)
    }

    /// Applies compression then encryption, returning the transmitted body
    /// together with the header flags and nonce that describe it.
    fn prepare_body(&self, data: &[u8]) -> Result<(Vec<u8>, u8, [u8; NONCE_LEN]), String> {
        let mut flags = 0;
        let mut body = if self.config.compress {
            flags |= FLAG_COMPRESSED;
            if data.len() > transform::MAX_PLAINTEXT_BYTES {
                return Err(format!(
                    "file is {} bytes; a compressed transfer holds at most {} bytes",
                    data.len(),
                    transform::MAX_PLAINTEXT_BYTES
                ));
            }
            transform::compress(data)?
        } else {
            data.to_vec()
        };

        let mut nonce = [0u8; NONCE_LEN];
        if let Some(key) = &self.config.encryption_key {
            nonce = transform::random_nonce()?;
            body = transform::encrypt(key, &nonce, &body)?;
            flags |= FLAG_ENCRYPTED;
        }
        Ok((body, flags, nonce))
    }
}
