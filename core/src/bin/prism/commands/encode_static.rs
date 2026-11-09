use anyhow::Result;

use prism_core::cli::EncodeStaticArgs;

use super::{encode_input, manifest_for, write_manifest, write_packet};

/// Encodes `args.input` into `packet-NNNNN.bin` files under `args.output`.
pub fn run(args: EncodeStaticArgs) -> Result<()> {
    let alphabet = args.alphabet.into();
    let (data, packets) = encode_input(&args.input, args.symbol_bytes, args.overhead, alphabet)?;

    for (i, packet) in packets.iter().enumerate() {
        // Zero-padded so directory listings sort in transmission order.
        let name = format!("packet-{i:05}.bin");
        write_packet(&args.output.join(name), packet)?;
    }

    let manifest = manifest_for(
        &args.input,
        &data,
        args.symbol_bytes,
        args.overhead,
        alphabet,
        packets.len(),
    );
    write_manifest(&args.output, &manifest)?;

    println!(
        "Encoded {} bytes → {} packets of {} bytes",
        data.len(),
        packets.len(),
        args.symbol_bytes
    );
    Ok(())
}
