//! Fountain decoder: peels LT packets back into the original file.

use std::collections::HashSet;

use crate::codec::lt;
use crate::codec::packet::{self, FLAG_COMPRESSED, FLAG_ENCRYPTED, NONCE_LEN};
use crate::codec::session_config::SessionConfig;
use crate::codec::transform;
use crate::hash;

/// Transfer geometry and body description, learned from the first packet.
struct Geometry {
    k: usize,
    symbol_bytes: usize,
    body_len: u64,
    body_sha256: [u8; 32],
    flags: u8,
    nonce: [u8; NONCE_LEN],
    cdf: Vec<f64>,
}

/// A linear equation over source symbols: XOR of `neighbours` equals `payload`.
struct Equation {
    neighbours: Vec<usize>,
    payload: Vec<u8>,
}

/// Recovers a file from LT packets, in any order and with any losses.
pub struct Decoder {
    config: SessionConfig,
    geometry: Option<Geometry>,
    solved: Vec<Option<Vec<u8>>>,
    solved_count: usize,
    pending: Vec<Equation>,
    seen: HashSet<u32>,
}

impl Decoder {
    /// Creates a decoder. `config.encryption_key` must match the sender's key
    /// for encrypted transfers. The symbol size comes from the packets.
    pub fn new(config: SessionConfig) -> Result<Self, String> {
        Ok(Decoder {
            config,
            geometry: None,
            solved: Vec::new(),
            solved_count: 0,
            pending: Vec::new(),
            seen: HashSet::new(),
        })
    }

    /// Number of distinct packets ingested so far.
    pub fn packets_collected(&self) -> usize {
        self.seen.len()
    }

    /// Number of source symbols the transfer needs, or 0 before the first packet.
    pub fn packets_required(&self) -> usize {
        self.geometry.as_ref().map_or(0, |g| g.k)
    }

    /// Feeds one packet. Returns `true` once the whole file is recoverable.
    /// Duplicate packets are accepted and ignored.
    pub fn ingest(&mut self, bytes: &[u8]) -> Result<bool, String> {
        let (header, payload) = packet::parse_packet(bytes)?;
        let k = header.k as usize;
        let symbol_bytes = header.symbol_bytes as usize;

        match &self.geometry {
            None => {
                self.geometry = Some(Geometry {
                    k,
                    symbol_bytes,
                    body_len: header.body_len,
                    body_sha256: header.body_sha256,
                    flags: header.flags,
                    nonce: header.nonce,
                    cdf: lt::degree_cdf(k),
                });
                self.solved = vec![None; k];
            }
            Some(g) => {
                let same = g.k == k
                    && g.symbol_bytes == symbol_bytes
                    && g.body_len == header.body_len
                    && g.body_sha256 == header.body_sha256
                    && g.flags == header.flags
                    && g.nonce == header.nonce;
                if !same {
                    return Err("packet belongs to a different transfer".to_string());
                }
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

    /// Returns the reconstructed file once every source symbol is known.
    ///
    /// Returns `Ok(None)` while the transfer is incomplete. Returns an error if
    /// the body fails its SHA-256 check, or if the body is encrypted and no
    /// key was configured or the key is wrong.
    pub fn take_file(&self) -> Result<Option<Vec<u8>>, String> {
        let Some(g) = &self.geometry else {
            return Ok(None);
        };
        if self.solved_count < g.k {
            return Ok(None);
        }
        let mut body = Vec::with_capacity(g.k * g.symbol_bytes);
        for symbol in &self.solved {
            let Some(symbol) = symbol else {
                return Ok(None);
            };
            body.extend_from_slice(symbol);
        }
        let body_len = usize::try_from(g.body_len)
            .map_err(|_| "body length exceeds address space".to_string())?;
        if body_len > body.len() {
            return Err("header declares more bytes than were transferred".to_string());
        }
        body.truncate(body_len);
        if hash::sha256(&body) != g.body_sha256 {
            return Err("SHA-256 mismatch: reconstructed data is corrupt".to_string());
        }

        if g.flags & FLAG_ENCRYPTED != 0 {
            let key = self
                .config
                .encryption_key
                .as_ref()
                .ok_or_else(|| "transfer is encrypted but no key was provided".to_string())?;
            body = transform::decrypt(key, &g.nonce, &body)?;
        }
        if g.flags & FLAG_COMPRESSED != 0 {
            body = transform::decompress(&body, transform::MAX_PLAINTEXT_BYTES)?;
        }
        Ok(Some(body))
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
