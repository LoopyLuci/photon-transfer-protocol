//! End-to-end tests for the `prism` binary.

use assert_cmd::Command;
use predicates::prelude::*;

#[test]
fn self_test_exits_zero() {
    Command::cargo_bin("prism")
        .unwrap()
        .arg("self-test")
        .assert()
        .success()
        .stdout(predicate::str::contains("self-test passed"));
}

#[test]
fn missing_input_fails_with_code_one() {
    let dir = tempfile::tempdir().unwrap();
    Command::cargo_bin("prism")
        .unwrap()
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

    Command::cargo_bin("prism")
        .unwrap()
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

    Command::cargo_bin("prism")
        .unwrap()
        .arg("inspect")
        .arg(&packet)
        .assert()
        .success()
        .stdout(predicate::str::contains("k: 8"))
        .stdout(predicate::str::contains("symbol_bytes: 512"));
}

#[test]
fn encode_kinetic_spreads_packets_across_faces() {
    let dir = tempfile::tempdir().unwrap();
    let input = dir.path().join("payload.bin");
    std::fs::write(&input, vec![0x5Au8; 2048]).unwrap();
    let out = dir.path().join("faces");

    Command::cargo_bin("prism")
        .unwrap()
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
