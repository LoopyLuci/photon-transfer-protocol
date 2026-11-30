use anyhow::{Context, Result};
use std::fs;

use photonp_core::cgg;
use photonp_core::cli::EncodeTileArgs;

/// Writes a small file into one CGG tile saved as a PNG.
pub fn run(args: EncodeTileArgs) -> Result<()> {
    let data =
        fs::read(&args.input).with_context(|| format!("reading {}", args.input.display()))?;
    let png = cgg::encode_png(&data, args.alphabet.into()).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &png).with_context(|| format!("writing {}", args.output.display()))?;
    println!(
        "Encoded {} bytes → {} ({} bytes of PNG)",
        data.len(),
        args.output.display(),
        png.len()
    );
    Ok(())
}
