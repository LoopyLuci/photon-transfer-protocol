# Photon Transfer Protocol — Optical Data Transfer via Fountain Coding

Photon Transfer Protocol is an
optical data transfer system that moves files between a source display and a
destination camera with **no back-channel**. Every frame must be useful — so
Photon Transfer Protocol uses **fountain codes (RaptorQ/LT)** as the primary transport, with QR as a
fallback for small payloads.

## How it works

Photon Transfer Protocol splits data into three transport systems:

| System | Transport | Use case |
|--------|-----------|----------|
| **SPC** | Static Printable Code | Progressive static mosaic (A4 @ 600-1200dpi, 200-500KB/page) |
| **DRM** | Dynamic Rotating Mass | Face-rate-matched kinetic fountain (8fps → 30fps, 46KB/s → 720KB/s) |
| **QR**  | QR Code fallback | Small payloads when custom symbol decode fails |

### Architecture (7 layers)

1. **Pre-processing** — zstd/XZ compression → SHA-256 hashing → AES-256-GCM encryption
2. **Fountain coding** — LT codes (first priority) + RaptorQ for redundancy
3. **CGG modulation** — 16 geometric shapes × 4 pure inks = 64 distinct symbols
4. **Display streaming** — 60-120 FPS output synchronized to display refresh
5. **Capture/decode** — CameraX + JNI native decoder pool (saturates 60 FPS)
6. **Reconstruction** — Peeling decoder → SHA-256 verification → reassembly
7. **AI/ML plane** — Shared cognitive layer (13 models M1-M13) across Photon Transfer Protocol and Agentic Workbench

### Repository layout

```
photon-transfer-protocol/
├── core/                 # Rust codec core (fountain codec, CLI; JNI bridge pending)
│   ├── Cargo.toml        # photon-transfer-protocol_core crate (cdylib for JNI)
│   ├── src/
│   │   ├── lib.rs        # Library entry point + self_test()
│   │   ├── cli.rs        # Clap-based CLI (encode/inspect/selftest)
│   │   ├── bin/protonp/    # CLI binary (main.rs + encode commands)
│   │   ├── codec/        # SessionConfig, AlphabetMode, Encoder, Decoder
│   │   ├── jni/          # JNI bridge (CodecBridgeImpl native methods)
│   │   └── cgg.rs        # CGG tiles: glyph set, PNG render and read-back
│   └── tests/            # Integration tests (round-trip, JNI smoke, CLI)
├── android/              # Android app (Kotlin + XML)
│   ├── app/src/main/
│   │   ├── java/com/protonp/ot/
│   │   │   ├── core/      # ProtonpConstants, ProtonpError, ProtonpLogger, ProtonpResult
│   │   │   ├── codec/     # CodecBridge, ProtonpCodec, Alphabet, Fountain codecs
│   │   │   ├── capture/   # CameraX integration, frame analysis
│   │   │   ├── session/   # Transfer orchestration + state machine
│   │   │   ├── ui/        # 4 ViewModels + 5 screens (Jetpack Compose)
│   │   │   ├── ml/        # TFLite model management (M1-M13)
│   │   │   ├── decoder/   # Native decoder pool
│   │   │   ├── transfer/  # Data model (FrameData, FountainPacket, ChannelState)
│   │   │   ├── settings/  # User preferences
│   │   │   └── widgets/   # Custom UI components
│   │   └── res/           # Drawables, layouts, values, XML configs
│   └── build.gradle.kts   # Gradle build scripts + version catalog
├── tools/                # Build and deployment scripts
├── .github/              # CI workflows + issue/PR templates
└── IDEA.txt              # Full 702KB design specification
```

## Quick start

### Prerequisites

- **Rust** 1.75+ (with `aarch64-linux-android` target)
- **Android NDK** 27.x
- **JDK** 17
- **Android Studio** Ladybug (2024.2.1)+ (for app builds)

### Build the Rust core

```bash
cd core
cargo build --release --target aarch64-linux-android
```

### Run tests

```bash
cd core
cargo test --all-targets
cargo test --release
```

### CLI usage

The CLI binary is `protonp`. Every error exits with status 1.

```bash
# Encode a file into packet files plus manifest.json (zstd on by default)
protonp encode-static --input file.bin --output ./packets --symbol-bytes 7500 --overhead 1.3

# Encrypt with AES-256-GCM: the key file holds 64 hex characters
protonp encode-static --input file.bin --output ./packets --key-file ./key.hex

# Reconstruct the file from every .bin under a directory
protonp decode --input ./packets --output restored.bin --key-file ./key.hex

# Encode the same stream spread across faces (face-00/, face-01/, ...)
protonp encode-kinetic --input file.bin --output ./faces --faces 4

# Print the header of one packet file
protonp inspect ./packets/packet-00000.bin

# Put one small file (at most 2917 bytes) into a single QR code PNG
protonp encode-qr --input note.txt --output note.png
protonp decode-qr --input note.png --output restored.txt

# Put one small file into a CGG tile PNG (16 shapes × 4 pure inks, 64 symbols)
protonp encode-tile --input note.txt --output note-tile.png
protonp decode-tile --input note-tile.png --output restored.txt

# Spread a file over a directory of tile PNGs, one fountain packet per tile; decode skips unreadable tiles
protonp encode-tiles --input file.bin --output ./tiles
protonp decode-tiles --input ./tiles --output restored.bin

# Render the glyph set, one row per shape and one column per colour, for review
protonp glyph-sheet --output glyphs.png

# Encode and decode a small payload to check the codec
protonp self-test
```

### Desktop GUI

`python/` contains a PySide6 desktop app that drives the same `protonp` binary.
It has Encode (static or kinetic, optional key file), Decode, Inspect, and a
self-test button. The codec runs on a worker thread, so the window stays
responsive during large transfers.

```bash
cd core && cargo build --release --bin protonp && cd ..
cd python
python -m pip install -r requirements.txt
python -m ptp_gui
python -m pytest
```

The app finds `protonp` in this order: the `PROTONP_BIN` environment variable,
`core/target/release/`, then `PATH`.

`encode-static` writes `.bin` packet files. `encode-tiles` writes one fountain
packet per CGG tile PNG, and `decode-tiles` rebuilds the file from whichever tiles
read back. The Android app reads CGG tiles from camera frames: M5 reads every cell
first, and the deterministic reader is the fallback (see the status table).

### CGG tiles

A tile is a 64 × 64 grid of 16 px cells, 1024 × 1024 px, with a solid black 2 × 2
fiducial in each corner. Each cell holds one glyph: the low four bits pick one of
16 shapes and the high bits pick one of four pure inks (red, green, blue, black).
That is 6 bits per cell.

Version 2 (written by `encode-tile`) has a header of 42 bytes: magic `CGG`,
version byte `2`, mode, body check bytes, payload length and SHA-256. The header
is protected by RS(58, 42) and carried in the first 78 cells at Dense64. The body
is a run of 255-byte Reed–Solomon codewords, each with the header's body check
bytes, interleaved byte by byte across codewords so a burst of bad cells is
shared between them. Version 1 tiles (magic `CGG1`, 32 check bytes, no
interleaving) still decode.

Version 2 replaces the star with a diamond. The palette is four pure inks. The body check byte default (`DEFAULT_BODY_PARITY` in
`core/src/cgg.rs`) is 64 and is approved, but it is still to be re-derived from
more device frames. It covers the worst codeword measured on one real Dense64
tile with a 2.3× margin.

Palette: the four inks are pure red, green, blue and black, chosen so that no ink
lies near a blend of two others. On device, the earlier green (40, 160, 60) was
read as black about 30 cells per frame. The brighter green (30, 185, 60) is meant
to fix that, and it still needs a device check.

The glyph outlines and colour values are not fixed by the spec, so they are
defined in `core/src/cgg.rs` (`SHAPES`, `PALETTE`, `Shape::contains`). Changing
any of them changes the optical format, so a tile made with one set does not
read with another. Run `protonp glyph-sheet` to see the current set.

## Status

| Area | State |
|------|-------|
| LT fountain codec, packet format, SHA-256 verification (Rust) | Implemented, with tests |
| `protonp` CLI: encode-static, encode-kinetic, decode, inspect, self-test | Implemented |
| zstd compression (on by default, `--no-compress` to disable) | Implemented |
| AES-256-GCM encryption with a caller-supplied key (`--key-file`) | Implemented; key management is manual |
| Kotlin LT codec (fallback, `LtFountainCodec`) | Implemented; reads and writes the same PTP2 packets as Rust (plain bodies only, checked against Rust golden packets) |
| RaptorQ | Not implemented (Kotlin adapter only) |
| QR fallback: `encode-qr` / `decode-qr`, one code per file (at most 2917 bytes) | Implemented, round-trip tested |
| CGG tiles: `encode-tile` / `decode-tile`, `encode-tiles` / `decode-tiles` (one fountain packet per tile; unreadable tiles are skipped), `glyph-sheet` | Implemented for Dense64, the only alphabet, with our glyph defaults (see CGG tiles above), PNG round-trip tested |
| JNI session bridge (`core/src/jni/`) | Implemented for encoder and decoder sessions, version and diagnostics; built for arm64 and packaged. Sessions with any code stack other than LT fountain with no inner code are refused. NB-LDPC, RaptorQ and policy calls throw `UnsupportedOperationException` |
| ML plane (M01–M13) | M5 (cell classifier) runs first on every photo in the native reader, and the deterministic reader runs only when M5 does not read the photo. Every result is checked by SHA-256. M1 scores each frame for telemetry. The other models are not in the live path. Measured: M5 read all 4,064 cells of a clean four-ink tile correctly, and the classifier-first read matched the deterministic reader on every simulated photo condition (19 conditions, two photos each). On a 12-thread PC a frontal photo took 229 ms classifier-first and 253 ms deterministic. Not yet measured on a device. M5 is the channel-retrained model; its held-out capture accuracy is 87.6% per cell (`m05_channel_report.json`) |
| Android app build | Debug APK builds with `libphotonp_core.so` (arm64); unit tests pass, including JNI round trips on the host; not yet run on a device |

### Android app

```bash
cd android/app
./gradlew assembleDebug
```

### Native core for Android

The app loads `libphotonp_core.so` for the JNI codec bridge. Build it for arm64
and copy it into `jniLibs/`:

```bash
rustup target add aarch64-linux-android
tools/copy_native_libs.sh
```

Point the linker at the NDK's API 26 clang first. On Windows, set
`CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER` to `tools/android_linker.cmd` and
`PROTONP_NDK_CLANG` to the NDK's `aarch64-linux-android26-clang.cmd`. The shim
drops `--eh-frame-hdr=llvm`, which the NDK clang drivers reject.

The JNI tests in the Android unit tests load the host build instead. Run
`cargo build --release` in `core/` before `./gradlew testDebugUnitTest`.

## Key features

- **No back-channel required** — fountain (LT) packets; any sufficient subset decodes
- **SHA-256 verification** — the reconstructed file is checked before it is returned
- *Planned:* native decoder pool for 60 FPS capture
- *Planned:* QR fallback when custom symbols fail to decode
- *Planned:* cross-app JSON profile format shared with KotMoE and Agentic Workbench

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for architecture details, coding
standards, and how to set up your development environment.

## License

Apache-2.0 — see [LICENSE](LICENSE).
  