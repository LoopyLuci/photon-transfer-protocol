use anyhow::{Context, Result};
use std::fs;

use photonp_core::cli::EncodeTilesArgs;
use photonp_core::tiles;

use super::session_config;

/// Encodes `args.input` into `tile-NNNNN.png` files, one fountain packet each.
pub fn run(args: EncodeTilesArgs) -> Result<()> {
    let mode = args.alphabet.into();
    let symbol_bytes = tiles::symbol_bytes(mode).map_err(anyhow::Error::msg)?;
    let config = session_config(
        symbol_bytes,
        args.overhead,
        mode,
        args.no_compress,
        args.key_file.as_deref(),
    )?;
    let data =
        fs::read(&args.input).with_context(|| format!("reading {}", args.input.display()))?;
    let tiles = tiles::encode_tiles(&data, config).map_err(anyhow::Error::msg)?;

    fs::create_dir_all(&args.output)
        .with_context(|| format!("creating {}", args.output.display()))?;
    for (index, png) in tiles.iter().enumerate() {
        let path = args.output.join(format!("tile-{index:05}.png"));
        fs::write(&path, png).with_context(|| format!("writing {}", path.display()))?;
    }

    println!(
        "Encoded {} bytes → {} tiles of {symbol_bytes}-byte packets in {}",
        data.len(),
        tiles.len(),
        args.output.display()
    );
    Ok(())
}
