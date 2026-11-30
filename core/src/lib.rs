//! protonp_core: the Photon Transfer Protocol optical transport codec core.
//!
//! Implemented: LT fountain packets with a robust soliton degree
//! distribution, zstd compression, AES-256-GCM encryption, SHA-256 integrity
//! checks, QR and CGG tile fallbacks (see `qr` and `cgg`), the `protonp` CLI,
//! and the JNI session bridge (see `jni`).
//!
//! Not yet implemented: RaptorQ, NB-LDPC inner code, Readable52 glyphs, and
//! camera capture.

pub mod cgg;
pub mod cli;
pub mod codec;
pub mod hash;
pub mod jni;
pub mod ml;
pub mod qr;
pub mod rs;
pub mod scan;
pub mod session;
pub mod tiles;

/// Crate version, exposed for diagnostics.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Returns true if the codec can encode a small payload and decode it back intact.
pub fn self_test() -> bool {
    let payload = b"protonp-self-test";
    let config = codec::SessionConfig {
        symbol_bytes: 4,
        ..Default::default()
    };
    let Ok(mut encoder) = codec::Encoder::new(config.clone()) else {
        return false;
    };
    let Ok(packets) = encoder.encode(payload) else {
        return false;
    };
    let Ok(mut decoder) = codec::Decoder::new(config) else {
        return false;
    };
    for packet in &packets {
        match decoder.ingest(packet) {
            Ok(true) => {
                return decoder.take_file().ok().flatten().as_deref() == Some(payload.as_slice());
            }
            Ok(false) => {}
            Err(_) => return false,
        }
    }
    false
}
