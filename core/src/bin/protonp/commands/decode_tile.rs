use anyhow::{Context, Result};
use std::fs;

use protonp_core::cgg;
use protonp_core::cli::DecodeTileArgs;

/// Reads a PNG holding a CGG tile and writes the verified payload to a file.
pub fn run(args: DecodeTileArgs) -> Result<()> {
    let png = fs::read(&args.input).with_context(|| format!("reading {}", args.input.display()))?;
    let data = cgg::decode_png(&png).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &data).with_context(|| format!("writing {}", args.output.display()))?;
    println!("Decoded {} bytes → {}", data.len(), args.output.display());
    Ok(())
}
