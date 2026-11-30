use anyhow::{Context, Result};
use std::fs;

use photonp_core::cli::DecodeQrArgs;
use photonp_core::qr;

/// Reads a PNG holding a QR code and writes the verified payload to a file.
pub fn run(args: DecodeQrArgs) -> Result<()> {
    let png = fs::read(&args.input).with_context(|| format!("reading {}", args.input.display()))?;
    let data = qr::decode_png(&png).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &data).with_context(|| format!("writing {}", args.output.display()))?;
    println!("Decoded {} bytes → {}", data.len(), args.output.display());
    Ok(())
}
