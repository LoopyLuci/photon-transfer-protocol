use anyhow::{Context, Result};
use std::fs;

use prism_core::cli::InspectArgs;
use prism_core::codec::packet::parse_packet;

/// Prints the header of a packet file.
pub fn run(args: InspectArgs) -> Result<()> {
    let bytes = fs::read(&args.path).with_context(|| format!("reading {}", args.path.display()))?;
    let (header, payload) = parse_packet(&bytes).map_err(anyhow::Error::msg)?;

    println!("seq: {}", header.seq);
    println!("k: {}", header.k);
    println!("symbol_bytes: {}", header.symbol_bytes);
    println!("file_len: {}", header.file_len);
    println!("sha256: {}", hex::encode(header.file_sha256));
    println!("payload_bytes: {}", payload.len());
    Ok(())
}
