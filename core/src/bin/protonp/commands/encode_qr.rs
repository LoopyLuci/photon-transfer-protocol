use anyhow::{Context, Result};
use std::fs;

use photonp_core::cli::EncodeQrArgs;
use photonp_core::qr;

/// Writes a small file into one PNG holding a QR code.
pub fn run(args: EncodeQrArgs) -> Result<()> {
    let data =
        fs::read(&args.input).with_context(|| format!("reading {}", args.input.display()))?;
    let png = qr::encode_png(&data).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &png).with_context(|| format!("writing {}", args.output.display()))?;
    println!(
        "Encoded {} bytes → {} ({} bytes of PNG)",
        data.len(),
        args.output.display(),
        png.len()
    );
    Ok(())
}
