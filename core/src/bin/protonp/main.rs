use clap::Parser;
use photonp_core::cli::{Cli, Command};

mod commands;

fn main() {
    let cli = Cli::parse();

    let outcome = match cli.command {
        Command::EncodeStatic(args) => commands::encode_static::run(args),
        Command::EncodeKinetic(args) => commands::encode_kinetic::run(args),
        Command::Decode(args) => commands::decode::run(args),
        Command::Inspect(args) => commands::inspect::run(args),
        Command::EncodeQr(args) => commands::encode_qr::run(args),
        Command::DecodeQr(args) => commands::decode_qr::run(args),
        Command::EncodeTile(args) => commands::encode_tile::run(args),
        Command::DecodeTile(args) => commands::decode_tile::run(args),
        Command::DecodePhoto(args) => commands::decode_photo::run(args),
        Command::GlyphSheet(args) => commands::glyph_sheet::run(args),
        Command::EncodeTiles(args) => commands::encode_tiles::run(args),
        Command::DecodeTiles(args) => commands::decode_tiles::run(args),
        Command::SelfTest => commands::self_test::run(),
    };

    // Exit status is a contract with the shell: 0 = success, 1 = any error.
    if let Err(err) = outcome {
        eprintln!("protonp: {err:#}");
        std::process::exit(1);
    }
}
