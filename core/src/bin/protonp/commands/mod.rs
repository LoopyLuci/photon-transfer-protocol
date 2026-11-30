//! Subcommand implementations and the helpers they share.

use std::fs;
use std::path::{Path, PathBuf};

use anyhow::{bail, ensure, Context, Result};
use photonp_core::codec::transform::EncryptionKey;
use photonp_core::codec::{AlphabetMode, Encoder, SessionConfig};
use serde::Serialize;

pub mod decode;
pub mod decode_photo;
pub mod decode_qr;
pub mod decode_tile;
pub mod decode_tiles;
pub mod encode_kinetic;
pub mod encode_qr;
pub mod encode_static;
pub mod encode_tile;
pub mod encode_tiles;
pub mod glyph_sheet;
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
    pub compressed: bool,
    pub encrypted: bool,
    pub packets: usize,
}

/// Builds a session config from command-line settings.
pub fn session_config(
    symbol_bytes: usize,
    overhead: f32,
    alphabet: AlphabetMode,
    no_compress: bool,
    key_file: Option<&Path>,
) -> Result<SessionConfig> {
    Ok(SessionConfig {
        alphabet_mode: alphabet,
        symbol_bytes,
        target_overhead: overhead,
        compress: !no_compress,
        encryption_key: load_key(key_file)?,
        ..Default::default()
    })
}

/// Reads a 64-character hex AES-256 key from `path`, if one is given.
pub fn load_key(path: Option<&Path>) -> Result<Option<EncryptionKey>> {
    let Some(path) = path else {
        return Ok(None);
    };
    let text =
        fs::read_to_string(path).with_context(|| format!("reading key file {}", path.display()))?;
    let bytes = hex::decode(text.trim()).context("key file must contain hex")?;
    ensure!(
        bytes.len() == 32,
        "key must be 32 bytes (64 hex characters)"
    );
    let mut key = [0u8; 32];
    key.copy_from_slice(&bytes);
    Ok(Some(EncryptionKey(key)))
}

/// Reads `input` and encodes it into LT packets.
///
/// Returns the raw file bytes alongside the packets so callers can hash them
/// without reading the file twice.
pub fn encode_input(input: &Path, config: &SessionConfig) -> Result<(Vec<u8>, Vec<Vec<u8>>)> {
    let data = fs::read(input).with_context(|| format!("reading {}", input.display()))?;
    let mut encoder = Encoder::new(config.clone()).map_err(anyhow::Error::msg)?;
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
pub fn manifest_for(input: &Path, data: &[u8], config: &SessionConfig, packets: usize) -> Manifest {
    Manifest {
        format_version: 2,
        file_name: input
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_default(),
        size_bytes: data.len() as u64,
        sha256: photonp_core::hash::sha256_hex(data),
        symbol_bytes: config.symbol_bytes,
        overhead: config.target_overhead,
        alphabet: config.alphabet_mode,
        compressed: config.compress,
        encrypted: config.encryption_key.is_some(),
        packets,
    }
}

/// Lists every `.bin` file under `dir`, recursively, in sorted order.
pub fn collect_packet_files(dir: &Path) -> Result<Vec<PathBuf>> {
    ensure!(dir.is_dir(), "{} is not a directory", dir.display());
    let mut found = Vec::new();
    let mut pending = vec![dir.to_path_buf()];
    while let Some(current) = pending.pop() {
        for entry in
            fs::read_dir(&current).with_context(|| format!("reading {}", current.display()))?
        {
            let path = entry?.path();
            if path.is_dir() {
                pending.push(path);
            } else if path.extension().is_some_and(|ext| ext == "bin") {
                found.push(path);
            }
        }
    }
    found.sort();
    if found.is_empty() {
        bail!("no .bin packet files found under {}", dir.display());
    }
    Ok(found)
}
