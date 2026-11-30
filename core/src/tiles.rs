//! Tile transport: one fountain packet per CGG tile.
//!
//! Each tile carries exactly one PTP2 packet, sized so the packet fills the
//! tile's payload. A tile that cannot be read is then just one lost packet,
//! which the fountain code already tolerates.

use crate::cgg::{self, Geometry};
use crate::codec::packet::HEADER_LEN;
use crate::codec::transform::EncryptionKey;
use crate::codec::{AlphabetMode, Decoder, Encoder, SessionConfig};

/// Packet payload size that makes one packet fill one default-sized tile in `mode`.
pub fn symbol_bytes(mode: AlphabetMode) -> Result<usize, String> {
    cgg::payload_capacity(mode, Geometry::DEFAULT)?
        .checked_sub(HEADER_LEN)
        .ok_or_else(|| "a tile is too small for one packet header".to_string())
}

/// Encodes `data` into one PNG tile per fountain packet, in transmission order.
///
/// `config.symbol_bytes` is set from the alphabet mode, so the caller's value
/// is ignored.
pub fn encode_tiles(data: &[u8], mut config: SessionConfig) -> Result<Vec<Vec<u8>>, String> {
    let mode = config.alphabet_mode;
    config.symbol_bytes = symbol_bytes(mode)?;
    let mut encoder = Encoder::new(config)?;
    let packets = encoder.encode(data)?;
    packets
        .iter()
        .map(|packet| cgg::encode_png(packet, mode))
        .collect()
}

/// A reconstructed file and how the tiles that carried it were used.
#[derive(Debug, PartialEq, Eq)]
pub struct TileDecode {
    pub data: Vec<u8>,
    /// Tiles fed to the decoder up to and including the one that completed it.
    pub tiles_used: usize,
    /// Tiles that were not readable, failed their own digest, or belonged to
    /// another transfer.
    pub tiles_skipped: usize,
}

/// Reads tile PNGs in order until the file is reconstructed.
///
/// Unreadable tiles are skipped and counted rather than treated as fatal: the
/// fountain code needs enough good packets, not every one.
pub fn decode_tiles(pngs: &[Vec<u8>], key: Option<EncryptionKey>) -> Result<TileDecode, String> {
    let mut decoder = Decoder::new(SessionConfig {
        encryption_key: key,
        ..Default::default()
    })?;
    let mut tiles_used = 0;
    let mut tiles_skipped = 0;
    for png in pngs {
        let Ok(packet) = cgg::decode_png(png) else {
            tiles_skipped += 1;
            continue;
        };
        match decoder.ingest(&packet) {
            Ok(complete) => {
                tiles_used += 1;
                if complete {
                    let data = decoder
                        .take_file()?
                        .ok_or_else(|| "decoder reported completion without data".to_string())?;
                    return Ok(TileDecode {
                        data,
                        tiles_used,
                        tiles_skipped,
                    });
                }
            }
            Err(_) => tiles_skipped += 1,
        }
    }
    Err(format!(
        "transfer incomplete: {tiles_used} usable tiles read, {tiles_skipped} skipped, \
         of {} given; more are needed",
        pngs.len()
    ))
}

#[cfg(test)]
mod tests {
    /// The alphabets the test tiles are written in. Only Dense64 remains.
    const MODES: [AlphabetMode; 1] = [AlphabetMode::Dense64];
    use super::*;

    /// Incompressible bytes, so the fountain needs one packet per 7 KB or so.
    /// A repeating pattern would compress to a single packet and hide losses.
    fn sample(len: usize) -> Vec<u8> {
        let mut state = 0x9E37_79B9_7F4A_7C15u64;
        (0..len)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                (state >> 32) as u8
            })
            .collect()
    }

    fn config(mode: AlphabetMode, overhead: f32, key: Option<EncryptionKey>) -> SessionConfig {
        SessionConfig {
            alphabet_mode: mode,
            target_overhead: overhead,
            encryption_key: key,
            ..Default::default()
        }
    }

    #[test]
    fn packets_fill_a_tile() {
        for mode in MODES {
            let capacity = cgg::payload_capacity(mode, Geometry::DEFAULT).unwrap();
            assert_eq!(symbol_bytes(mode).unwrap() + HEADER_LEN, capacity);
        }
    }

    #[test]
    fn tiles_round_trip() {
        for mode in MODES {
            let data = sample(20_000);
            let tiles = encode_tiles(&data, config(mode, 2.0, None)).unwrap();
            let decoded = decode_tiles(&tiles, None).unwrap();
            assert_eq!(decoded.data, data, "{mode:?}");
            assert_eq!(decoded.tiles_skipped, 0, "{mode:?}");
        }
    }

    #[test]
    fn lost_and_unreadable_tiles_are_tolerated() {
        let data = sample(20_000);
        let tiles = encode_tiles(&data, config(AlphabetMode::Dense64, 2.0, None)).unwrap();
        // Lose the first two tiles and replace a third with a picture that is not a tile.
        let mut received: Vec<Vec<u8>> = tiles[2..].to_vec();
        received[0] = cgg::glyph_sheet_png(12).unwrap();

        let decoded = decode_tiles(&received, None).unwrap();
        assert_eq!(decoded.data, data);
        assert!(decoded.tiles_skipped >= 1);
    }

    #[test]
    fn too_few_tiles_is_an_error_that_counts_them() {
        let tiles =
            encode_tiles(&sample(20_000), config(AlphabetMode::Dense64, 2.0, None)).unwrap();
        let error = decode_tiles(&tiles[..1], None).err().unwrap_or_default();
        assert!(error.contains("incomplete"), "{error}");
        assert!(error.contains("of 1 given"), "{error}");
    }

    #[test]
    fn encrypted_tiles_need_the_right_key() {
        let data = sample(5_000);
        let tiles = encode_tiles(
            &data,
            config(AlphabetMode::Dense64, 2.0, Some(EncryptionKey([7u8; 32]))),
        )
        .unwrap();

        let decoded = decode_tiles(&tiles, Some(EncryptionKey([7u8; 32]))).unwrap();
        assert_eq!(decoded.data, data);
        assert!(decode_tiles(&tiles, Some(EncryptionKey([8u8; 32]))).is_err());
    }
}
