//! End-to-end checks of `encode-tiles` and `decode-tiles`: one fountain packet
//! per tile PNG, and a transfer that survives lost tiles.

use assert_cmd::Command;
use tempfile::tempdir;

fn random_bytes(len: usize) -> Vec<u8> {
    let mut state = 0x2545_F491_4F6C_DD1Du64;
    (0..len)
        .map(|_| {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            (state >> 32) as u8
        })
        .collect()
}

#[test]
fn encode_tiles_then_decode_tiles_survives_two_lost_tiles() {
    let dir = tempdir().unwrap();
    let input = dir.path().join("file.bin");
    let tiles = dir.path().join("tiles");
    let restored = dir.path().join("restored.bin");
    let data = random_bytes(20_000);
    std::fs::write(&input, &data).unwrap();

    Command::cargo_bin("protonp")
        .unwrap()
        .args(["encode-tiles", "--overhead", "2.0", "--input"])
        .arg(&input)
        .arg("--output")
        .arg(&tiles)
        .assert()
        .success();

    // Lose two tiles, as a camera might miss two frames.
    std::fs::remove_file(tiles.join("tile-00000.png")).unwrap();
    std::fs::remove_file(tiles.join("tile-00001.png")).unwrap();

    Command::cargo_bin("protonp")
        .unwrap()
        .arg("decode-tiles")
        .arg("--input")
        .arg(&tiles)
        .arg("--output")
        .arg(&restored)
        .assert()
        .success();

    assert_eq!(std::fs::read(&restored).unwrap(), data);
}

#[test]
fn decode_tiles_fails_on_a_directory_with_no_tiles() {
    let dir = tempdir().unwrap();
    let restored = dir.path().join("restored.bin");

    Command::cargo_bin("protonp")
        .unwrap()
        .arg("decode-tiles")
        .arg("--input")
        .arg(dir.path())
        .arg("--output")
        .arg(&restored)
        .assert()
        .code(1);
    assert!(!restored.exists());
}
