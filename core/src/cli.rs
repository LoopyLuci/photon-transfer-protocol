//! Command-line definitions for the `prism` binary.

use crate::codec::AlphabetMode;
use clap::{Args, Parser, Subcommand, ValueEnum};
use std::path::PathBuf;

/// Top-level `prism` command line.
#[derive(Parser, Debug)]
#[command(
    name = "prism",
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
    /// Print the header fields of one packet file.
    Inspect(InspectArgs),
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
}

/// Arguments for `inspect`.
#[derive(Args, Debug)]
pub struct InspectArgs {
    /// Packet file to inspect.
    pub path: PathBuf,
}

/// Symbol alphabet, as selectable on the command line.
#[derive(ValueEnum, Clone, Copy, Debug)]
pub enum AlphabetArg {
    Dense64,
    DensePlus128,
    Readable52,
}

impl From<AlphabetArg> for AlphabetMode {
    fn from(arg: AlphabetArg) -> Self {
        match arg {
            AlphabetArg::Dense64 => AlphabetMode::Dense64,
            AlphabetArg::DensePlus128 => AlphabetMode::DensePlus128,
            AlphabetArg::Readable52 => AlphabetMode::Readable52,
        }
    }
}
