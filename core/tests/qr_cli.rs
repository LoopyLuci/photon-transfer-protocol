//! End-to-end checks of the `encode-qr` and `decode-qr` commands.

use assert_cmd::Command;
use tempfile::tempdir;

#[test]
fn encode_qr_then_decode_qr_restores_binary_data() {
    let dir = tempdir().unwrap();
    let input = dir.path().join("note.bin");
    let png = dir.path().join("note.png");
    let restored = dir.path().join("restored.bin");
    let data: Vec<u8> = (0..=255u8)
        .chain(b"PTQR fallback".iter().copied())
        .collect();
    std::fs::write(&input, &data).unwrap();

    Command::cargo_bin("protonp")
        .unwrap()
        .arg("encode-qr")
        .arg("--input")
        .arg(&input)
        .arg("--output")
        .arg(&png)
        .assert()
        .success();
    Command::cargo_bin("protonp")
        .unwrap()
        .arg("decode-qr")
        .arg("--input")
        .arg(&png)
        .arg("--output")
        .arg(&restored)
        .assert()
        .success();

    assert_eq!(std::fs::read(&restored).unwrap(), data);
}

#[test]
fn decode_qr_exits_with_status_one_on_a_file_that_is_not_an_image() {
    let dir = tempdir().unwrap();
    let junk = dir.path().join("junk.png");
    let restored = dir.path().join("restored.bin");
    std::fs::write(&junk, b"definitely not a PNG").unwrap();

    Command::cargo_bin("protonp")
        .unwrap()
        .arg("decode-qr")
        .arg("--input")
        .arg(&junk)
        .arg("--output")
        .arg(&restored)
        .assert()
        .code(1);
    assert!(!restored.exists());
}
