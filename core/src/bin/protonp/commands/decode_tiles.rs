use anyhow::{bail, Context, Result};
use std::fs;
use std::path::{Path, PathBuf};

use protonp_core::cli::DecodeTilesArgs;
use protonp_core::tiles;

use super::load_key;

/// Reads every tile PNG in `args.input` and writes the reconstructed file to
/// `args.output`. Unreadable tiles are skipped and reported.
pub fn run(args: DecodeTilesArgs) -> Result<()> {
    let key = load_key(args.key_file.as_deref())?;
    let paths = collect_tile_files(&args.input)?;
    let pngs = paths
        .iter()
        .map(|path| fs::read(path).with_context(|| format!("reading {}", path.display())))
        .collect::<Result<Vec<_>>>()?;

    let decoded = tiles::decode_tiles(&pngs, key).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &decoded.data)
        .with_context(|| format!("writing {}", args.output.display()))?;
    println!(
        "Decoded {} bytes from {} tiles ({} skipped)",
        decoded.data.len(),
        decoded.tiles_used,
        decoded.tiles_skipped
    );
    Ok(())
}

/// Lists the `.png` files directly inside `dir`, in sorted order.
fn collect_tile_files(dir: &Path) -> Result<Vec<PathBuf>> {
    let mut found = Vec::new();
    for entry in fs::read_dir(dir).with_context(|| format!("reading {}", dir.display()))? {
        let path = entry?.path();
        if path.extension().is_some_and(|ext| ext == "png") {
            found.push(path);
        }
    }
    found.sort();
    if found.is_empty() {
        bail!("no .png tile files found in {}", dir.display());
    }
    Ok(found)
}
