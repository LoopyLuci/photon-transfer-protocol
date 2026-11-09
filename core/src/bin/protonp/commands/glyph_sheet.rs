use anyhow::{Context, Result};
use std::fs;

use protonp_core::cgg;
use protonp_core::cli::GlyphSheetArgs;

/// Writes the CGG glyph set to a PNG so the defaults can be reviewed.
pub fn run(args: GlyphSheetArgs) -> Result<()> {
    let png = cgg::glyph_sheet_png(args.cell_px).map_err(anyhow::Error::msg)?;
    fs::write(&args.output, &png).with_context(|| format!("writing {}", args.output.display()))?;
    println!(
        "Wrote the glyph sheet → {} ({} bytes of PNG)",
        args.output.display(),
        png.len()
    );
    Ok(())
}
