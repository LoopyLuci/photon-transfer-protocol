//! Session configuration for the PRISM codec.

use crate::codec::alphabet_mode::AlphabetMode;
use serde::Serialize;

/// Parameters shared by the encoder and decoder of one transfer.
#[derive(Debug, Clone, Serialize)]
pub struct SessionConfig {
    /// Wire-format version. Only `1` is defined.
    pub format_version: u32,
    /// Symbol alphabet for optical rendering. Not used by the packet codec yet.
    pub alphabet_mode: AlphabetMode,
    /// Bytes per source symbol, which is also the packet payload length.
    pub symbol_bytes: usize,
    /// Ratio of emitted packets to source symbols. Must be at least 1.0.
    pub target_overhead: f32,
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            format_version: 1,
            alphabet_mode: AlphabetMode::Dense64,
            symbol_bytes: 7_500,
            target_overhead: 1.30,
        }
    }
}
