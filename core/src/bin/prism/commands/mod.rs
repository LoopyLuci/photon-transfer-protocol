//! Subcommand implementations and the helpers they share.

use std::fs;
use std::path::Path;

use anyhow::{Context, Result};
use prism_core::codec::{AlphabetMode, Encoder, SessionConfig};
use serde::Serialize;

pub mod encode_kinetic;
pub mod encode_static;
pub mod inspect;
pub mod self_test;

/// Summary written to `manifest.json` next to the packet files.
#[derive(Debug, Serialize)]
pub struct Manifest {
    pub format_version: u32,
    pub file_name: String,
    pub size_bytes: u64,
    pub sha256: String,
    pub symbol_bytes: usize,
    pub overhead: f32,
    pub alphabet: AlphabetMode,
    pub packets: usize,
}

/// Reads `input` and encodes it into LT packets.
///
/// Returns the raw file bytes alongside the packets so callers can hash them
/// without reading the file twice.
pub fn encode_input(
    input: &Path,
    symbol_bytes: usize,
    overhead: f32,
    alphabet: AlphabetMode,
) -> Result<(Vec<u8>, Vec<Vec<u8>>)> {
    let data = fs::read(input).with_context(|| format!("reading {}", input.display()))?;
    let config = SessionConfig {
        alphabet_mode: alphabet,
        symbol_bytes,
        target_overhead: overhead,
        ..Default::default()
    };
    let mut encoder = Encoder::new(config).map_err(anyhow::Error::msg)?;
    let packets = encoder.encode(&data).map_err(anyhow::Error::msg)?;
    Ok((data, packets))
}

/// Writes `packet` to `path`, creating its parent directory first.
pub fn write_packet(path: &Path, packet: &[u8]) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).with_context(|| format!("creating {}", parent.display()))?;
    }
    fs::write(path, packet).with_context(|| format!("writing {}", path.display()))
}

/// Writes `manifest.json` into `dir`.
pub fn write_manifest(dir: &Path, manifest: &Manifest) -> Result<()> {
    fs::create_dir_all(dir).with_context(|| format!("creating {}", dir.display()))?;
    let path = dir.join("manifest.json");
    let json = serde_json::to_vec_pretty(manifest)?;
    fs::write(&path, json).with_context(|| format!("writing {}", path.display()))
}

/// Builds the manifest describing one encoded input.
pub fn manifest_for(
    input: &Path,
    data: &[u8],
    symbol_bytes: usize,
    overhead: f32,
    alphabet: AlphabetMode,
    packets: usize,
) -> Manifest {
    Manifest {
        format_version: 1,
        file_name: input
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_default(),
        size_bytes: data.len() as u64,
        sha256: prism_core::hash::sha256_hex(data),
        symbol_bytes,
        overhead,
        alphabet,
        packets,
    }
}
