//! End-to-end checks of the `encode-tile`, `decode-tile` and `glyph-sheet` commands.

use assert_cmd::Command;
use tempfile::tempdir;

#[test]
fn encode_tile_then_decode_tile_restores_the_file() {
    const ALPHABETS: [&str; 1] = ["dense64"];
    for alphabet in ALPHABETS {
        let dir = tempdir().unwrap();
        let input = dir.path().join("note.bin");
        let png = dir.path().join("tile.png");
        let restored = dir.path().join("restored.bin");
        let data: Vec<u8> = (0..=255u8).cycle().take(900).collect();
        std::fs::write(&input, &data).unwrap();

        Command::cargo_bin("protonp")
            .unwrap()
            .args(["encode-tile", "--alphabet", alphabet, "--input"])
            .arg(&input)
            .arg("--output")
            .arg(&png)
            .assert()
            .success();
        Command::cargo_bin("protonp")
            .unwrap()
            .arg("decode-tile")
            .arg("--input")
            .arg(&png)
            .arg("--output")
            .arg(&restored)
            .assert()
            .success();

        assert_eq!(std::fs::read(&restored).unwrap(), data, "{alphabet}");
    }
}

#[test]
fn glyph_sheet_writes_a_png() {
    let dir = tempdir().unwrap();
    let sheet = dir.path().join("glyphs.png");

    Command::cargo_bin("protonp")
        .unwrap()
        .arg("glyph-sheet")
        .arg("--output")
        .arg(&sheet)
        .assert()
        .success();

    assert!(std::fs::read(&sheet).unwrap().starts_with(b"\x89PNG"));
}
