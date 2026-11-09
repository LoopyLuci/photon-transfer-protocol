//! Fountain decoder: peels LT packets back into the original payload.

use std::collections::HashSet;

use crate::codec::lt;
use crate::codec::packet;
use crate::codec::session_config::SessionConfig;
use crate::hash;

/// Transfer geometry, learned from the first packet.
struct Geometry {
    k: usize,
    file_len: u64,
    file_sha256: [u8; 32],
    cdf: Vec<f64>,
}

/// A linear equation over source symbols: XOR of `neighbours` equals `payload`.
struct Equation {
    neighbours: Vec<usize>,
    payload: Vec<u8>,
}

/// Recovers a payload from LT packets, in any order and with any losses.
pub struct Decoder {
    config: SessionConfig,
    geometry: Option<Geometry>,
    solved: Vec<Option<Vec<u8>>>,
    solved_count: usize,
    pending: Vec<Equation>,
    seen: HashSet<u32>,
}

impl Decoder {
    /// Creates a decoder for the session described by `config`.
    pub fn new(config: SessionConfig) -> Result<Self, String> {
        if config.symbol_bytes == 0 {
            return Err("symbol_bytes must be non-zero".to_string());
        }
        Ok(Decoder {
            config,
            geometry: None,
            solved: Vec::new(),
            solved_count: 0,
            pending: Vec::new(),
            seen: HashSet::new(),
        })
    }

    /// Feeds one packet. Returns `true` once the whole payload is recoverable.
    /// Duplicate packets are accepted and ignored.
    pub fn ingest(&mut self, bytes: &[u8]) -> Result<bool, String> {
        let (header, payload) = packet::parse_packet(bytes)?;
        if header.symbol_bytes as usize != self.config.symbol_bytes {
            return Err(format!(
                "packet symbol_bytes {} does not match session {}",
                header.symbol_bytes, self.config.symbol_bytes
            ));
        }
        let k = header.k as usize;

        if self.geometry.is_none() {
            self.geometry = Some(Geometry {
                k,
                file_len: header.file_len,
                file_sha256: header.file_sha256,
                cdf: lt::degree_cdf(k),
            });
            self.solved = vec![None; k];
        } else if let Some(g) = &self.geometry {
            if g.k != k || g.file_len != header.file_len || g.file_sha256 != header.file_sha256 {
                return Err("packet belongs to a different transfer".to_string());
            }
        }

        if !self.seen.insert(header.seq) {
            return Ok(self.is_complete());
        }

        let neighbours = match &self.geometry {
            Some(g) => lt::neighbours(header.seq, g.k, &g.cdf),
            None => return Err("decoder geometry was not initialised".to_string()),
        };
        self.absorb(Equation {
            neighbours,
            payload: payload.to_vec(),
        });
        Ok(self.is_complete())
    }

    /// Returns the reconstructed payload once every source symbol is known.
    ///
    /// Returns `Ok(None)` while the transfer is incomplete, and an error if the
    /// reconstructed bytes fail the SHA-256 check carried in the packets.
    pub fn take_file(&self) -> Result<Option<Vec<u8>>, String> {
        let Some(g) = &self.geometry else {
            return Ok(None);
        };
        if self.solved_count < g.k {
            return Ok(None);
        }
        let mut out = Vec::new();
        for symbol in &self.solved {
            let Some(symbol) = symbol else {
                return Ok(None);
            };
            out.extend_from_slice(symbol);
        }
        let file_len = usize::try_from(g.file_len)
            .map_err(|_| "file length exceeds address space".to_string())?;
        if file_len > out.len() {
            return Err("header declares more bytes than were transferred".to_string());
        }
        out.truncate(file_len);
        if hash::sha256(&out) != g.file_sha256 {
            return Err("SHA-256 mismatch: reconstructed file is corrupt".to_string());
        }
        Ok(Some(out))
    }

    fn is_complete(&self) -> bool {
        self.geometry
            .as_ref()
            .is_some_and(|g| self.solved_count == g.k)
    }

    /// Reduces `first` by known symbols and propagates every symbol it resolves
    /// into the pending equations (the peeling step).
    fn absorb(&mut self, first: Equation) {
        let mut stack = vec![first];
        while let Some(mut eq) = stack.pop() {
            let mut unknown = Vec::with_capacity(eq.neighbours.len());
            for &index in &eq.neighbours {
                match &self.solved[index] {
                    Some(symbol) => lt::xor_into(&mut eq.payload, symbol),
                    None => unknown.push(index),
                }
            }
            eq.neighbours = unknown;

            match eq.neighbours.len() {
                0 => {}
                1 => {
                    let index = eq.neighbours[0];
                    self.solved[index] = Some(eq.payload);
                    self.solved_count += 1;
                    let mut i = 0;
                    while i < self.pending.len() {
                        if self.pending[i].neighbours.contains(&index) {
                            stack.push(self.pending.swap_remove(i));
                        } else {
                            i += 1;
                        }
                    }
                }
                _ => self.pending.push(eq),
            }
        }
    }
}
