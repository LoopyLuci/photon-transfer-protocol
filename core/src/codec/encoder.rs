//! Fountain encoder: turns a payload into a stream of LT packets.

use crate::codec::lt;
use crate::codec::packet::{self, Header};
use crate::codec::session_config::SessionConfig;
use crate::hash;

/// Packets emitted beyond `k`, so that very small transfers still carry
/// enough equations for the peeling decoder to finish.
const MIN_SLACK: usize = 8;

/// Encodes a payload into LT packets for one session.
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

    /// Encodes `data` into packets. An empty payload still yields packets,
    /// so the receiver always learns the transfer geometry.
    pub fn encode(&mut self, data: &[u8]) -> Result<Vec<Vec<u8>>, String> {
        let symbol_bytes = self.config.symbol_bytes;
        let k = data.len().div_ceil(symbol_bytes).max(1);
        let k32 = u32::try_from(k).map_err(|_| "payload needs too many symbols".to_string())?;

        // Zero-pad the last symbol; `file_len` trims it again on decode.
        let mut source = vec![0u8; k * symbol_bytes];
        source[..data.len()].copy_from_slice(data);
        let symbols: Vec<&[u8]> = source.chunks_exact(symbol_bytes).collect();

        let cdf = lt::degree_cdf(k);
        let file_sha256 = hash::sha256(data);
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
                file_len: data.len() as u64,
                file_sha256,
            };
            packets.push(packet::write_packet(&header, &payload));
        }
        Ok(packets)
    }
}
