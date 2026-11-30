//! Command-line definitions for the `protonp` binary.

use crate::codec::AlphabetMode;
use clap::{Args, Parser, Subcommand, ValueEnum};
use std::path::PathBuf;

/// Top-level `protonp` command line.
#[derive(Parser, Debug)]
#[command(
    name = "protonp",
    version,
    about = "Photon Transfer Protocol optical codec CLI"
)]
pub struct Cli {
    #[command(subcommand)]
    pub command: Command,
}

/// Subcommands. Every error exits with status 1.
#[derive(Subcommand, Debug)]
pub enum Command {
    /// Encode a file into a directory of packet files (static printable code).
    EncodeStatic(EncodeStaticArgs),
    /// Encode a file into packet files grouped into faces (kinetic stream).
    EncodeKinetic(EncodeKineticArgs),
    /// Reconstruct a file from a directory of packet files.
    Decode(DecodeArgs),
    /// Print the header fields of one packet file.
    Inspect(InspectArgs),
    /// Encode a small file into one QR code, saved as a PNG (fallback path).
    EncodeQr(EncodeQrArgs),
    /// Read a QR code PNG back into the file it carries.
    DecodeQr(DecodeQrArgs),
    /// Encode a small file into one CGG tile, saved as a PNG.
    EncodeTile(EncodeTileArgs),
    /// Read a CGG tile PNG back into the file it carries.
    DecodeTile(DecodeTileArgs),
    /// Read a photograph of a CGG tile, as the app's camera sees it, and report what it carries.
    DecodePhoto(DecodePhotoArgs),
    /// Render the CGG glyph set, one row per shape, as a PNG for review.
    GlyphSheet(GlyphSheetArgs),
    /// Encode a file into a directory of tile PNGs, one fountain packet per tile.
    EncodeTiles(EncodeTilesArgs),
    /// Reconstruct a file from a directory of tile PNGs; unreadable tiles are skipped.
    DecodeTiles(DecodeTilesArgs),
    /// Encode and decode a small payload to check the codec works.
    SelfTest,
}

/// Arguments for `encode-static`.
#[derive(Args, Debug)]
pub struct EncodeStaticArgs {
    /// File to encode.
    #[arg(long)]
    pub input: PathBuf,
    /// Output directory; created if missing.
    #[arg(long)]
    pub output: PathBuf,
    /// Bytes per symbol, which is also the packet payload size.
    #[arg(long, default_value_t = 7_500)]
    pub symbol_bytes: usize,
    /// Packets emitted per source symbol. Must be at least 1.0.
    #[arg(long, default_value_t = 1.30)]
    pub overhead: f32,
    /// Symbol alphabet recorded in the manifest.
    #[arg(long, value_enum, default_value_t = AlphabetArg::Dense64)]
    pub alphabet: AlphabetArg,
    /// Skip zstd compression.
    #[arg(long)]
    pub no_compress: bool,
    /// File holding a 64-character hex AES-256 key. Enables encryption.
    #[arg(long)]
    pub key_file: Option<PathBuf>,
}

/// Arguments for `encode-kinetic`.
#[derive(Args, Debug)]
pub struct EncodeKineticArgs {
    /// File to encode.
    #[arg(long)]
    pub input: PathBuf,
    /// Output directory; created if missing.
    #[arg(long)]
    pub output: PathBuf,
    /// Number of faces. Packet `i` is written to `face-{i % faces}`.
    #[arg(long, default_value_t = 4)]
    pub faces: u32,
    /// Bytes per symbol, which is also the packet payload size.
    #[arg(long, default_value_t = 7_500)]
    pub symbol_bytes: usize,
    /// Packets emitted per source symbol. Must be at least 1.0.
    #[arg(long, default_value_t = 1.30)]
    pub overhead: f32,
    /// Symbol alphabet recorded in the manifest.
    #[arg(long, value_enum, default_value_t = AlphabetArg::Dense64)]
    pub alphabet: AlphabetArg,
    /// Skip zstd compression.
    #[arg(long)]
    pub no_compress: bool,
    /// File holding a 64-character hex AES-256 key. Enables encryption.
    #[arg(long)]
    pub key_file: Option<PathBuf>,
}

/// Arguments for `decode`.
#[derive(Args, Debug)]
pub struct DecodeArgs {
    /// Directory to search recursively for `.bin` packet files.
    #[arg(long)]
    pub input: PathBuf,
    /// File to write the reconstructed data to.
    #[arg(long)]
    pub output: PathBuf,
    /// File holding the 64-character hex AES-256 key, if the transfer is encrypted.
    #[arg(long)]
    pub key_file: Option<PathBuf>,
}

/// Arguments for `inspect`.
#[derive(Args, Debug)]
pub struct InspectArgs {
    /// Packet file to inspect.
    pub path: PathBuf,
}

/// Arguments for `encode-qr`.
#[derive(Args, Debug)]
pub struct EncodeQrArgs {
    /// File to encode. Must fit in one QR code (at most `qr::MAX_PAYLOAD` bytes).
    #[arg(long)]
    pub input: PathBuf,
    /// PNG file to write.
    #[arg(long)]
    pub output: PathBuf,
}

/// Arguments for `decode-qr`.
#[derive(Args, Debug)]
pub struct DecodeQrArgs {
    /// PNG file holding one QR code.
    #[arg(long)]
    pub input: PathBuf,
    /// File to write the recovered data to.
    #[arg(long)]
    pub output: PathBuf,
}

/// Arguments for `encode-tile`.
#[derive(Args, Debug)]
pub struct EncodeTileArgs {
    /// File to encode. Must fit in one tile (see `cgg::Geometry::DEFAULT`).
    #[arg(long)]
    pub input: PathBuf,
    /// PNG file to write.
    #[arg(long)]
    pub output: PathBuf,
    /// Symbol alphabet: dense64, four pure inks by 16 shapes (6 bits per cell).
    #[arg(long, value_enum, default_value_t = AlphabetArg::Dense64)]
    pub alphabet: AlphabetArg,
}

/// Arguments for `decode-tile`.
#[derive(Args, Debug)]
pub struct DecodeTileArgs {
    /// PNG file holding one tile.
    #[arg(long)]
    pub input: PathBuf,
    /// File to write the recovered data to.
    #[arg(long)]
    pub output: PathBuf,
}

/// Arguments for `decode-photo`.
#[derive(Args, Debug)]
pub struct DecodePhotoArgs {
    /// PNG file holding a photograph of one tile.
    #[arg(long)]
    pub input: PathBuf,
    /// Directory holding `m05_classifier_f32.bin`. Without it only the
    /// deterministic reader runs, which is the same as the app's fallback.
    #[arg(long)]
    pub models: Option<PathBuf>,
    /// Print the light measurement and each stage's fiducials and result.
    #[arg(long)]
    pub explain: bool,
    /// PNG file to write the photo resampled to the ideal tile, to see what the reader sees.
    #[arg(long)]
    pub resampled: Option<PathBuf>,
    /// File to write the recovered data to.
    #[arg(long)]
    pub output: Option<PathBuf>,
}

/// Arguments for `glyph-sheet`.
#[derive(Args, Debug)]
pub struct GlyphSheetArgs {
    /// PNG file to write.
    #[arg(long)]
    pub output: PathBuf,
    /// Pixels per glyph cell.
    #[arg(long, default_value_t = 48)]
    pub cell_px: u32,
}

/// Arguments for `encode-tiles`.
#[derive(Args, Debug)]
pub struct EncodeTilesArgs {
    /// File to encode.
    #[arg(long)]
    pub input: PathBuf,
    /// Output directory; created if missing. Tiles are written as `tile-NNNNN.png`.
    #[arg(long)]
    pub output: PathBuf,
    /// Symbol alphabet: dense64, four pure inks by 16 shapes (6 bits per cell).
    #[arg(long, value_enum, default_value_t = AlphabetArg::Dense64)]
    pub alphabet: AlphabetArg,
    /// Packets emitted per source symbol. Must be at least 1.0.
    #[arg(long, default_value_t = 1.30)]
    pub overhead: f32,
    /// Skip zstd compression.
    #[arg(long)]
    pub no_compress: bool,
    /// File holding a 64-character hex AES-256 key. Enables encryption.
    #[arg(long)]
    pub key_file: Option<PathBuf>,
}

/// Arguments for `decode-tiles`.
#[derive(Args, Debug)]
pub struct DecodeTilesArgs {
    /// Directory holding the tile PNG files.
    #[arg(long)]
    pub input: PathBuf,
    /// File to write the reconstructed data to.
    #[arg(long)]
    pub output: PathBuf,
    /// File holding the 64-character hex AES-256 key, if the transfer is encrypted.
    #[arg(long)]
    pub key_file: Option<PathBuf>,
}

/// Symbol alphabet, as selectable on the command line.
#[derive(ValueEnum, Clone, Copy, Debug)]
pub enum AlphabetArg {
    Dense64,
}

impl From<AlphabetArg> for AlphabetMode {
    fn from(arg: AlphabetArg) -> Self {
        match arg {
            AlphabetArg::Dense64 => AlphabetMode::Dense64,
        }
    }
}
