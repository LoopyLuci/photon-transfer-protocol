//! End-to-end tests for the `protonp` binary.

use assert_cmd::Command;
use predicates::prelude::*;
use std::path::Path;

const KEY_HEX: &str = "4242424242424242424242424242424242424242424242424242424242424242";

fn protonp() -> Command {
    Command::cargo_bin("protonp").unwrap()
}

fn write_key(dir: &Path, name: &str, hex: &str) -> std::path::PathBuf {
    let path = dir.join(name);
    std::fs::write(&path, hex).unwrap();
    path
}

#[test]
fn self_test_exits_zero() {
    protonp()
        .arg("self-test")
        .assert()
        .success()
        .stdout(predicate::str::contains("self-test passed"));
}

#[test]
fn missing_input_fails_with_code_one() {
    let dir = tempfile::tempdir().unwrap();
    protonp()
        .args([
            "encode-static",
            "--input",
            "/nonexistent/file.bin",
            "--output",
        ])
        .arg(dir.path().join("out"))
        .assert()
        .failure()
        .code(1);
}

#[test]
fn encodes_a_small_file_and_inspects_a_packet() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("payload.bin");
    std::fs::write(&input, vec![0xABu8; 4096]).unwrap();
    let out = dir.path().join("out");

    protonp()
        .args(["encode-static", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(&out)
        .args(["--symbol-bytes", "512"])
        .assert()
        .success()
        .stdout(predicate::str::contains("Encoded 4096 bytes"));

    assert!(out.join("manifest.json").exists());
    let packet = out.join("packet-00000.bin");
    assert!(packet.exists());

    protonp()
        .arg("inspect")
        .arg(&packet)
        .assert()
        .success()
        .stdout(predicate::str::contains("k: 1"))
        .stdout(predicate::str::contains("symbol_bytes: 512"))
        .stdout(predicate::str::contains("compressed: true"))
        .stdout(predicate::str::contains("encrypted: false"));
}

#[test]
fn encode_then_decode_round_trips_a_file() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("payload.bin");
    let payload: Vec<u8> = (0..20_000u32).map(|i| (i % 253) as u8).collect();
    std::fs::write(&input, &payload).unwrap();
    let packets = dir.path().join("packets");
    let output = dir.path().join("restored.bin");

    protonp()
        .args(["encode-static", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(&packets)
        .args(["--symbol-bytes", "1024", "--overhead", "2.0"])
        .assert()
        .success();

    protonp()
        .args(["decode", "--input"])
        .arg(&packets)
        .arg("--output")
        .arg(&output)
        .assert()
        .success()
        .stdout(predicate::str::contains("Decoded 20000 bytes"));

    assert_eq!(std::fs::read(&output).unwrap(), payload);
}

#[test]
fn encrypted_round_trip_needs_the_right_key() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("secret.bin");
    let payload = b"attack at dawn, repeated enough to matter. ".repeat(200);
    std::fs::write(&input, &payload).unwrap();
    let key = write_key(dir.path(), "right.hex", KEY_HEX);
    let wrong = write_key(dir.path(), "wrong.hex", &"43".repeat(32));
    let packets = dir.path().join("packets");
    let output = dir.path().join("restored.bin");

    protonp()
        .args(["encode-kinetic", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(&packets)
        .args([
            "--faces",
            "2",
            "--symbol-bytes",
            "512",
            "--overhead",
            "2.0",
            "--key-file",
        ])
        .arg(&key)
        .assert()
        .success();

    protonp()
        .args(["inspect"])
        .arg(packets.join("face-00").join("packet-00000.bin"))
        .assert()
        .stdout(predicate::str::contains("encrypted: true"));

    protonp()
        .args(["decode", "--input"])
        .arg(&packets)
        .arg("--output")
        .arg(&output)
        .arg("--key-file")
        .arg(&wrong)
        .assert()
        .failure()
        .code(1);

    protonp()
        .args(["decode", "--input"])
        .arg(&packets)
        .arg("--output")
        .arg(&output)
        .arg("--key-file")
        .arg(&key)
        .assert()
        .success();

    assert_eq!(std::fs::read(&output).unwrap(), payload);
}

#[test]
fn decode_reports_an_incomplete_transfer() {
    let dir = tempfile::tempdir().unwrap();
    let empty = dir.path().join("empty");
    std::fs::create_dir_all(&empty).unwrap();

    protonp()
        .args(["decode", "--input"])
        .arg(&empty)
        .arg("--output")
        .arg(dir.path().join("out.bin"))
        .assert()
        .failure()
        .code(1);
}

#[test]
fn bad_key_file_is_rejected() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("payload.bin");
    std::fs::write(&input, b"hello").unwrap();
    let key = write_key(dir.path(), "bad.hex", "not hex");

    protonp()
        .args(["encode-static", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(dir.path().join("out"))
        .arg("--key-file")
        .arg(&key)
        .assert()
        .failure()
        .code(1);
}

#[test]
fn encode_kinetic_spreads_packets_across_faces() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("payload.bin");
    std::fs::write(&input, vec![0x5Au8; 2048]).unwrap();
    let out = dir.path().join("faces");

    protonp()
        .args(["encode-kinetic", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(&out)
        .args(["--faces", "3", "--symbol-bytes", "256"])
        .assert()
        .success();

    for face in ["face-00", "face-01", "face-02"] {
        assert!(
            out.join(face).join("packet-00000.bin").exists(),
            "{face} is empty"
        );
    }
}
