use anyhow::{Context, Result};
use std::fs;

use protonp_core::cli::InspectArgs;
use protonp_core::codec::packet::{parse_packet, FLAG_COMPRESSED, FLAG_ENCRYPTED};

/// Prints the header of a packet file.
pub fn run(args: InspectArgs) -> Result<()> {
    let bytes = fs::read(&args.path).with_context(|| format!("reading {}", args.path.display()))?;
    let (header, payload) = parse_packet(&bytes).map_err(anyhow::Error::msg)?;

    println!("seq: {}", header.seq);
    println!("k: {}", header.k);
    println!("symbol_bytes: {}", header.symbol_bytes);
    println!("body_len: {}", header.body_len);
    println!("body_sha256: {}", hex::encode(header.body_sha256));
    println!("compressed: {}", header.flags & FLAG_COMPRESSED != 0);
    println!("encrypted: {}", header.flags & FLAG_ENCRYPTED != 0);
    println!("payload_bytes: {}", payload.len());
    Ok(())
}
