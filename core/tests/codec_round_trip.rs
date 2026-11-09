//! Host-side integration tests for the packet codec.
//!
//! These run with plain `cargo test`, without JNI or the CLI. They exercise
//! the public encoder and decoder end to end.

use prism_core::codec::{AlphabetMode, Decoder, Encoder, SessionConfig};

fn config(symbol_bytes: usize, overhead: f32) -> SessionConfig {
    SessionConfig {
        format_version: 1,
        alphabet_mode: AlphabetMode::Dense64,
        symbol_bytes,
        target_overhead: overhead,
    }
}

fn sample_payload(len: usize) -> Vec<u8> {
    (0..len).map(|i| ((i * 31 + 7) % 251) as u8).collect()
}

#[test]
fn round_trip_without_loss() {
    let payload = sample_payload(64 * 1024);
    let config = config(1024, 2.0);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    let mut decoder = Decoder::new(config).unwrap();
    let mut complete = false;
    for packet in &packets {
        complete = decoder.ingest(packet).unwrap();
        if complete {
            break;
        }
    }

    assert!(complete, "decoder should complete with all packets");
    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn round_trip_with_dropped_packets() {
    let payload = sample_payload(64 * 1024);
    let config = config(1024, 3.0);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    // Drop every third packet. The fountain stream must still recover.
    let mut decoder = Decoder::new(config).unwrap();
    for (i, packet) in packets.iter().enumerate() {
        if i % 3 == 2 {
            continue;
        }
        if decoder.ingest(packet).unwrap() {
            break;
        }
    }

    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn incomplete_transfer_yields_no_file() {
    let payload = sample_payload(1000);
    let config = config(256, 1.3);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    // Four source symbols need at least four equations.
    let mut decoder = Decoder::new(config).unwrap();
    for packet in packets.iter().take(2) {
        assert!(!decoder.ingest(packet).unwrap());
    }
    assert!(decoder.take_file().unwrap().is_none());
}

#[test]
fn duplicate_packets_are_ignored() {
    let payload = sample_payload(300);
    let config = config(128, 2.0);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    let mut decoder = Decoder::new(config).unwrap();
    for packet in packets.iter().chain(packets.iter()) {
        decoder.ingest(packet).unwrap();
    }
    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn corrupted_payload_fails_integrity_check() {
    let payload = sample_payload(512);
    let config = config(64, 2.0);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    let mut decoder = Decoder::new(config).unwrap();
    for mut packet in packets {
        // Flip one payload bit in every packet: the reconstruction must not
        // be accepted as the original file.
        let last = packet.len() - 1;
        packet[last] ^= 0x01;
        let _ = decoder.ingest(&packet);
    }
    assert!(!matches!(decoder.take_file(), Ok(Some(_))));
}

#[test]
fn empty_payload_round_trips() {
    let config = config(64, 1.3);

    let mut encoder = Encoder::new(config.clone()).unwrap();
    let packets = encoder.encode(&[]).unwrap();

    let mut decoder = Decoder::new(config).unwrap();
    for packet in &packets {
        if decoder.ingest(packet).unwrap() {
            break;
        }
    }
    assert_eq!(decoder.take_file().unwrap(), Some(Vec::new()));
}

#[test]
fn rejects_mismatched_symbol_size() {
    let payload = sample_payload(256);
    let mut encoder = Encoder::new(config(64, 1.3)).unwrap();
    let packets = encoder.encode(&payload).unwrap();

    let mut decoder = Decoder::new(config(32, 1.3)).unwrap();
    assert!(decoder.ingest(&packets[0]).is_err());
}

#[test]
fn encoder_rejects_invalid_config() {
    assert!(Encoder::new(config(0, 1.3)).is_err());
    assert!(Encoder::new(config(64, 0.5)).is_err());
    assert!(Encoder::new(config(64, f32::NAN)).is_err());
}
