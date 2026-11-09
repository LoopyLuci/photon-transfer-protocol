use anyhow::Result;

use protonp_core::cli::EncodeStaticArgs;

use super::{encode_input, manifest_for, session_config, write_manifest, write_packet};

/// Encodes `args.input` into `packet-NNNNN.bin` files under `args.output`.
pub fn run(args: EncodeStaticArgs) -> Result<()> {
    let config = session_config(
        args.symbol_bytes,
        args.overhead,
        args.alphabet.into(),
        args.no_compress,
        args.key_file.as_deref(),
    )?;
    let (data, packets) = encode_input(&args.input, &config)?;

    for (i, packet) in packets.iter().enumerate() {
        // Zero-padded so directory listings sort in transmission order.
        let name = format!("packet-{i:05}.bin");
        write_packet(&args.output.join(name), packet)?;
    }

    let manifest = manifest_for(&args.input, &data, &config, packets.len());
    write_manifest(&args.output, &manifest)?;

    println!(
        "Encoded {} bytes → {} packets of {} bytes",
        data.len(),
        packets.len(),
        config.symbol_bytes
    );
    Ok(())
}
