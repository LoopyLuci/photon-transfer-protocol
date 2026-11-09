use anyhow::{ensure, Result};

use protonp_core::cli::EncodeKineticArgs;

use super::{encode_input, manifest_for, session_config, write_manifest, write_packet};

/// Encodes `args.input` into packets spread across `args.faces` directories.
///
/// Packet `i` goes to `face-{i % faces}/packet-NNNNN.bin`, so each face
/// carries an interleaved share of the same fountain stream.
pub fn run(args: EncodeKineticArgs) -> Result<()> {
    ensure!(args.faces > 0, "--faces must be at least 1");
    let config = session_config(
        args.symbol_bytes,
        args.overhead,
        args.alphabet.into(),
        args.no_compress,
        args.key_file.as_deref(),
    )?;
    let (data, packets) = encode_input(&args.input, &config)?;

    let faces = args.faces as usize;
    for (i, packet) in packets.iter().enumerate() {
        let face_dir = args.output.join(format!("face-{:02}", i % faces));
        let name = format!("packet-{:05}.bin", i / faces);
        write_packet(&face_dir.join(name), packet)?;
    }

    let manifest = manifest_for(&args.input, &data, &config, packets.len());
    write_manifest(&args.output, &manifest)?;

    println!(
        "Encoded {} bytes → {} packets across {} faces",
        data.len(),
        packets.len(),
        faces
    );
    Ok(())
}
