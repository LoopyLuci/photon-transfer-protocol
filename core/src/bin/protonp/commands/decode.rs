use anyhow::{bail, Context, Result};
use std::fs;

use photonp_core::cli::DecodeArgs;
use photonp_core::codec::{Decoder, SessionConfig};

use super::{collect_packet_files, load_key};

/// Reads every packet under `args.input` and writes the reconstructed file to
/// `args.output`. Fails if too few packets were found to recover the file.
pub fn run(args: DecodeArgs) -> Result<()> {
    let config = SessionConfig {
        encryption_key: load_key(args.key_file.as_deref())?,
        ..Default::default()
    };
    let mut decoder = Decoder::new(config).map_err(anyhow::Error::msg)?;

    let files = collect_packet_files(&args.input)?;
    let mut ingested = 0usize;
    let mut complete = false;
    for path in &files {
        let bytes = fs::read(path).with_context(|| format!("reading {}", path.display()))?;
        complete = decoder.ingest(&bytes).map_err(anyhow::Error::msg)?;
        ingested += 1;
        if complete {
            break;
        }
    }

    if !complete {
        bail!(
            "transfer incomplete: {ingested} of {} packets read, more are needed",
            files.len()
        );
    }
    let data = decoder
        .take_file()
        .map_err(anyhow::Error::msg)?
        .context("decoder reported completion without data")?;
    fs::write(&args.output, &data).with_context(|| format!("writing {}", args.output.display()))?;
    println!("Decoded {} bytes from {ingested} packets", data.len());
    Ok(())
}
