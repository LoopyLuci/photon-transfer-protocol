//! Host-side integration tests for the packet codec.
//!
//! These run with plain `cargo test`, without JNI or the CLI. They exercise
//! the public encoder and decoder end to end.

use protonp_core::codec::{AlphabetMode, Decoder, Encoder, EncryptionKey, SessionConfig};

fn config(symbol_bytes: usize, overhead: f32) -> SessionConfig {
    SessionConfig {
        alphabet_mode: AlphabetMode::Dense64,
        symbol_bytes,
        target_overhead: overhead,
        ..Default::default()
    }
}

fn keyed(symbol_bytes: usize, overhead: f32, key: [u8; 32]) -> SessionConfig {
    SessionConfig {
        encryption_key: Some(EncryptionKey(key)),
        ..config(symbol_bytes, overhead)
    }
}

fn sample_payload(len: usize) -> Vec<u8> {
    // Deterministic but not trivially compressible.
    (0..len)
        .map(|i| ((i * 31 + (i >> 8) * 17 + 7) % 251) as u8)
        .collect()
}

/// Feeds packets to a decoder until it completes, returning the decoder.
fn decode_all(config: SessionConfig, packets: &[Vec<u8>]) -> Decoder {
    let mut decoder = Decoder::new(config).unwrap();
    for packet in packets {
        if decoder.ingest(packet).unwrap() {
            break;
        }
    }
    decoder
}

#[test]
fn round_trip_without_loss() {
    let payload = sample_payload(64 * 1024);
    let config = config(1024, 2.0);

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();
    let decoder = decode_all(config, &packets);

    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn round_trip_with_dropped_packets() {
    let payload = sample_payload(64 * 1024);
    let config = config(1024, 3.0);

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();

    // Drop every third packet. The fountain stream must still recover.
    let kept: Vec<Vec<u8>> = packets
        .into_iter()
        .enumerate()
        .filter(|(i, _)| i % 3 != 2)
        .map(|(_, packet)| packet)
        .collect();
    let decoder = decode_all(config, &kept);

    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn encrypted_round_trip_with_correct_key() {
    let payload = sample_payload(8 * 1024);
    let key = [0x42; 32];
    let config = keyed(512, 2.0, key);

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();
    let decoder = decode_all(config, &packets);

    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn encrypted_transfer_fails_with_wrong_key() {
    let payload = sample_payload(4 * 1024);
    let packets = Encoder::new(keyed(512, 2.0, [0x42; 32]))
        .unwrap()
        .encode(&payload)
        .unwrap();

    let decoder = decode_all(keyed(512, 2.0, [0x43; 32]), &packets);
    assert!(decoder.take_file().is_err());
}

#[test]
fn encrypted_transfer_needs_a_key() {
    let payload = sample_payload(4 * 1024);
    let packets = Encoder::new(keyed(512, 2.0, [0x42; 32]))
        .unwrap()
        .encode(&payload)
        .unwrap();

    let decoder = decode_all(config(512, 2.0), &packets);
    assert!(decoder.take_file().is_err());
}

#[test]
fn compression_shrinks_the_transmitted_packets() {
    let payload = vec![b'z'; 32 * 1024];
    let compressed = Encoder::new(config(1024, 1.3))
        .unwrap()
        .encode(&payload)
        .unwrap();
    let plain = Encoder::new(SessionConfig {
        compress: false,
        ..config(1024, 1.3)
    })
    .unwrap()
    .encode(&payload)
    .unwrap();

    assert!(compressed.len() < plain.len());
    let decoder = decode_all(config(1024, 1.3), &compressed);
    assert_eq!(
        decoder.take_file().unwrap().as_deref(),
        Some(payload.as_slice())
    );
}

#[test]
fn incomplete_transfer_yields_no_file() {
    let payload = sample_payload(1000);
    // Uncompressed, so the body is exactly four source symbols.
    let config = SessionConfig {
        compress: false,
        ..config(256, 1.3)
    };

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();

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

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();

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

    let packets = Encoder::new(config.clone())
        .unwrap()
        .encode(&payload)
        .unwrap();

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
fn packets_from_another_transfer_are_rejected() {
    let config = config(64, 1.3);
    let first = Encoder::new(config.clone())
        .unwrap()
        .encode(&sample_payload(256))
        .unwrap();
    let second = Encoder::new(config.clone())
        .unwrap()
        .encode(&sample_payload(300))
        .unwrap();

    let mut decoder = Decoder::new(config).unwrap();
    decoder.ingest(&first[0]).unwrap();
    assert!(decoder.ingest(&second[0]).is_err());
}

#[test]
fn empty_payload_round_trips() {
    let config = config(64, 1.3);

    let packets = Encoder::new(config.clone()).unwrap().encode(&[]).unwrap();
    let decoder = decode_all(config, &packets);

    assert_eq!(decoder.take_file().unwrap(), Some(Vec::new()));
}

#[test]
fn encoder_rejects_invalid_config() {
    assert!(Encoder::new(config(0, 1.3)).is_err());
    assert!(Encoder::new(config(64, 0.5)).is_err());
    assert!(Encoder::new(config(64, f32::NAN)).is_err());
}
