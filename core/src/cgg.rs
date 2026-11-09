//! Chromatic–Geometric–Glyph (CGG) tiles: a dense visual alphabet of coloured
//! geometric shapes, and the tile format that carries bytes in it.
//!
//! The spec fixes the counts (16 shapes, 4 or 8 colours) and the densities
//! (6 and 7 bits per cell). It does not fix the glyph outlines or the colour
//! values, so they are defined here. They are part of the optical wire format:
//! a tile rendered with one `SHAPES` or `PALETTE` does not decode with another.
//!
//! A tile is a grid of cells read row by row. The first `HEADER_CELLS` cells
//! always use the 6-bit Dense64 alphabet and carry the tile header: magic,
//! mode, payload length and SHA-256. The remaining cells carry the payload in
//! the mode the header names, so a decoder needs no mode argument.

use std::io::Cursor;

use image::{DynamicImage, ImageFormat, Rgb, RgbImage};

use crate::codec::AlphabetMode;
use crate::hash;

/// Number of shapes. A symbol's low four bits select the shape.
pub const SHAPE_COUNT: usize = 16;

/// Colours by index. A symbol's high bits select the colour. Dense64 uses the
/// first four entries and DensePlus128 uses all eight.
pub const PALETTE: [[u8; 3]; 8] = [
    [220, 40, 40],  // 0 red
    [40, 160, 60],  // 1 green
    [40, 90, 220],  // 2 blue
    [20, 20, 20],   // 3 black
    [245, 130, 30], // 4 orange
    [140, 60, 180], // 5 purple
    [0, 170, 190],  // 6 cyan
    [200, 170, 0],  // 7 gold
];

/// Shapes by index, as drawn in a cell that spans [-1, 1] on both axes.
pub const SHAPES: [Shape; SHAPE_COUNT] = [
    Shape::Circle,
    Shape::Square,
    Shape::Star,
    Shape::TriangleUp,
    Shape::TriangleDown,
    Shape::TriangleLeft,
    Shape::TriangleRight,
    Shape::Ring,
    Shape::Plus,
    Shape::Cross,
    Shape::HalfDiscUp,
    Shape::HalfDiscDown,
    Shape::BarHorizontal,
    Shape::BarVertical,
    Shape::Hexagon,
    Shape::QuarterDisc,
];

/// Bits per cell in the Dense64 alphabet. Header cells always use it.
const DENSE_BITS: u32 = 6;

/// Bits per cell in the DensePlus128 alphabet.
const DENSE_PLUS_BITS: u32 = 7;

/// Tile header: magic (4), mode (1), payload length (4), SHA-256 (32).
const HEADER_BYTES: usize = 41;

/// Cells that carry the header, always at Dense64 density.
const HEADER_CELLS: usize = (HEADER_BYTES * 8).div_ceil(DENSE_BITS as usize);

const MAGIC: [u8; 4] = *b"CGG1";
const MODE_DENSE64: u8 = 0;
const MODE_DENSE_PLUS_128: u8 = 1;

/// Summed distance from white (out of 765) above which a pixel counts as ink.
const INK_THRESHOLD: u32 = 150;

/// Radius of round shapes, in cell units.
const RADIUS: f64 = 0.85;

/// A geometric glyph. `contains` gives the outline.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Shape {
    Circle,
    Square,
    Star,
    TriangleUp,
    TriangleDown,
    TriangleLeft,
    TriangleRight,
    Ring,
    Plus,
    Cross,
    HalfDiscUp,
    HalfDiscDown,
    BarHorizontal,
    BarVertical,
    Hexagon,
    QuarterDisc,
}

impl Shape {
    /// True when the point (`u`, `v`) lies inside the glyph. Both coordinates
    /// run from -1 to 1 across the cell, with `v` increasing downwards.
    pub fn contains(self, u: f64, v: f64) -> bool {
        let r2 = u * u + v * v;
        let r2_max = RADIUS * RADIUS;
        match self {
            Shape::Circle => r2 <= r2_max,
            Shape::Square => u.abs() <= 0.5 && v.abs() <= 0.5,
            Shape::Star => inside_polygon(&STAR, u, v),
            Shape::TriangleUp => triangle_up(u, v),
            Shape::TriangleDown => triangle_up(u, -v),
            Shape::TriangleLeft => triangle_up(v, u),
            Shape::TriangleRight => triangle_up(v, -u),
            Shape::Ring => r2 >= 0.25 && r2 <= r2_max,
            Shape::Plus => {
                (u.abs() <= 0.25 && v.abs() <= RADIUS) || (v.abs() <= 0.25 && u.abs() <= RADIUS)
            }
            Shape::Cross => {
                u.abs() <= RADIUS
                    && v.abs() <= RADIUS
                    && ((u - v).abs() <= 0.28 || (u + v).abs() <= 0.28)
            }
            Shape::HalfDiscUp => r2 <= r2_max && v <= 0.0,
            Shape::HalfDiscDown => r2 <= r2_max && v >= 0.0,
            Shape::BarHorizontal => u.abs() <= RADIUS && v.abs() <= 0.3,
            Shape::BarVertical => v.abs() <= RADIUS && u.abs() <= 0.3,
            Shape::Hexagon => {
                v.abs() <= HEX_APOTHEM && (u.abs() * SQRT3_OVER_2 + v.abs() / 2.0) <= HEX_APOTHEM
            }
            Shape::QuarterDisc => r2 <= r2_max && u >= 0.0 && v <= 0.0,
        }
    }
}

const SQRT3_OVER_2: f64 = 0.866_025_403_784_438_6;

/// Flat-top hexagon's apothem. Kept well inside the circle's radius so the
/// two stay distinct at tile resolution.
const HEX_APOTHEM: f64 = 0.68;

/// Five-point star outline, outer radius 0.9 and inner radius 0.4, point up.
const STAR: [(f64, f64); 10] = [
    (0.0, -0.9),
    (0.235_114, -0.323_607),
    (0.855_951, -0.278_115),
    (0.380_423, 0.123_607),
    (0.529_007, 0.728_115),
    (0.0, 0.4),
    (-0.529_007, 0.728_115),
    (-0.380_423, 0.123_607),
    (-0.855_951, -0.278_115),
    (-0.235_114, -0.323_607),
];

/// Even-odd point-in-polygon test: true when (`u`, `v`) is inside `points`.
fn inside_polygon(points: &[(f64, f64)], u: f64, v: f64) -> bool {
    let mut inside = false;
    let mut previous = points[points.len() - 1];
    for &(xi, yi) in points {
        let (xj, yj) = previous;
        if (yi > v) != (yj > v) && u < (xj - xi) * (v - yi) / (yj - yi) + xi {
            inside = !inside;
        }
        previous = (xi, yi);
    }
    inside
}

/// Upward-pointing triangle: apex at v = -0.9, base at v = 0.8.
fn triangle_up(u: f64, v: f64) -> bool {
    (-0.9..=0.8).contains(&v) && u.abs() <= (v + 0.9) * (0.9 / 1.7)
}

/// Tile size in cells and pixels. Each cell is `cell_px` pixels square.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Geometry {
    pub cols: usize,
    pub rows: usize,
    pub cell_px: u32,
}

impl Geometry {
    /// 100 × 100 cells of 12 px, a 1200 × 1200 px tile. Holds 7,458 payload
    /// bytes in Dense64 and 8,701 in DensePlus128.
    pub const DEFAULT: Geometry = Geometry {
        cols: 100,
        rows: 100,
        cell_px: 12,
    };

    /// Total number of cells.
    pub fn cells(self) -> usize {
        self.cols * self.rows
    }
}

/// Renders one symbol into the cell whose top-left pixel is (`x0`, `y0`).
/// Only the glyph's ink is painted; the rest of the cell is left as it was.
pub fn draw_glyph(image: &mut RgbImage, x0: u32, y0: u32, symbol: u8, cell_px: u32) {
    let shape = SHAPES[usize::from(symbol & 0x0F)];
    let colour = Rgb(PALETTE[usize::from((symbol & 0x7F) >> 4)]);
    for py in 0..cell_px {
        for px in 0..cell_px {
            if shape.contains(sample(px, cell_px), sample(py, cell_px)) {
                image.put_pixel(x0 + px, y0 + py, colour);
            }
        }
    }
}

/// Bytes one tile of `geometry` carries in `mode`, after the header cells.
pub fn payload_capacity(mode: AlphabetMode, geometry: Geometry) -> Result<usize, String> {
    check_geometry(geometry)?;
    let bits = body_bits(mode)?;
    Ok((geometry.cells() - HEADER_CELLS) * bits as usize / 8)
}

/// Encodes `payload` as a tile image in `mode`.
pub fn encode_tile(
    payload: &[u8],
    mode: AlphabetMode,
    geometry: Geometry,
) -> Result<RgbImage, String> {
    check_geometry(geometry)?;
    let bits = body_bits(mode)?;
    let capacity = payload_capacity(mode, geometry)?;
    if payload.len() > capacity {
        return Err(format!(
            "payload is {} bytes; a {:?} tile of this size holds {capacity}",
            payload.len(),
            mode
        ));
    }

    let mut header = Vec::with_capacity(HEADER_BYTES);
    header.extend_from_slice(&MAGIC);
    header.push(mode_code(mode)?);
    header.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    header.extend_from_slice(&hash::sha256(payload));

    let mut symbols = bytes_to_symbols(&header, DENSE_BITS);
    symbols.extend(bytes_to_symbols(payload, bits));
    symbols.resize(geometry.cells(), 0);

    let cell_px = geometry.cell_px;
    let mut image = RgbImage::from_pixel(
        geometry.cols as u32 * cell_px,
        geometry.rows as u32 * cell_px,
        Rgb([255, 255, 255]),
    );
    for (index, &symbol) in symbols.iter().enumerate() {
        let col = (index % geometry.cols) as u32;
        let row = (index / geometry.cols) as u32;
        draw_glyph(&mut image, col * cell_px, row * cell_px, symbol, cell_px);
    }
    Ok(image)
}

/// Reads a tile image back into the payload it carries.
///
/// The image must be exactly `geometry` in pixels. The mode comes from the
/// tile header. Returns an error for a foreign image, a corrupt tile, or a
/// tile whose payload fails its SHA-256 check.
pub fn decode_tile(image: &RgbImage, geometry: Geometry) -> Result<Vec<u8>, String> {
    check_geometry(geometry)?;
    let expected = (
        geometry.cols as u32 * geometry.cell_px,
        geometry.rows as u32 * geometry.cell_px,
    );
    if image.dimensions() != expected {
        return Err(format!(
            "image is {}×{} px; this geometry needs {}×{}",
            image.width(),
            image.height(),
            expected.0,
            expected.1
        ));
    }

    let templates = shape_templates(geometry.cell_px);
    let symbols: Vec<u8> = (0..geometry.cells())
        .map(|cell| read_cell(image, cell, geometry, &templates))
        .collect();

    let header = symbols_to_bytes(&symbols[..HEADER_CELLS], DENSE_BITS);
    if header[..MAGIC.len()] != MAGIC {
        return Err("not a CGG tile".to_string());
    }
    let bits = body_bits_for_code(header[MAGIC.len()])?;
    let length = u32::from_le_bytes([header[5], header[6], header[7], header[8]]) as usize;
    let digest = &header[9..HEADER_BYTES];

    let body_capacity = (geometry.cells() - HEADER_CELLS) * bits as usize / 8;
    if length > body_capacity {
        return Err("header declares more bytes than the tile holds".to_string());
    }
    let body = symbols_to_bytes(&symbols[HEADER_CELLS..], bits)[..length].to_vec();
    if hash::sha256(&body).as_slice() != digest {
        return Err("SHA-256 mismatch: tile payload is corrupt".to_string());
    }
    Ok(body)
}

/// Renders `payload` as a PNG holding one default-sized tile.
pub fn encode_png(payload: &[u8], mode: AlphabetMode) -> Result<Vec<u8>, String> {
    to_png(encode_tile(payload, mode, Geometry::DEFAULT)?)
}

/// Reads the tile in a PNG. The image must be a whole number of default-sized
/// cells across and down, and the cell grid is taken from its size.
pub fn decode_png(png: &[u8]) -> Result<Vec<u8>, String> {
    let image = image::load_from_memory(png)
        .map_err(|e| format!("cannot read image: {e}"))?
        .to_rgb8();
    let cell_px = Geometry::DEFAULT.cell_px;
    let (width, height) = image.dimensions();
    if width % cell_px != 0 || height % cell_px != 0 {
        return Err(format!(
            "image is {width}×{height} px, not a whole number of {cell_px} px cells"
        ));
    }
    let geometry = Geometry {
        cols: (width / cell_px) as usize,
        rows: (height / cell_px) as usize,
        cell_px,
    };
    decode_tile(&image, geometry)
}

/// Renders the glyph set for review as a PNG: one row per shape and one
/// column per palette colour, each cell a symbol of the DensePlus128 alphabet.
pub fn glyph_sheet_png(cell_px: u32) -> Result<Vec<u8>, String> {
    if cell_px < 4 {
        return Err("glyph cells need at least 4 px".to_string());
    }
    to_png(glyph_sheet(cell_px))
}

/// Builds the glyph sheet image described in `glyph_sheet_png`.
pub fn glyph_sheet(cell_px: u32) -> RgbImage {
    const GAP: u32 = 2;
    let pitch = cell_px + GAP;
    let colours = PALETTE.len() as u32;
    let shapes = SHAPE_COUNT as u32;
    let mut image = RgbImage::from_pixel(
        colours * pitch + GAP,
        shapes * pitch + GAP,
        Rgb([200, 200, 200]),
    );
    for shape in 0..shapes {
        for colour in 0..colours {
            let (x0, y0) = (GAP + colour * pitch, GAP + shape * pitch);
            for py in 0..cell_px {
                for px in 0..cell_px {
                    image.put_pixel(x0 + px, y0 + py, Rgb([255, 255, 255]));
                }
            }
            let symbol = ((colour << 4) | shape) as u8;
            draw_glyph(&mut image, x0, y0, symbol, cell_px);
        }
    }
    image
}

fn to_png(image: RgbImage) -> Result<Vec<u8>, String> {
    let mut png = Cursor::new(Vec::new());
    DynamicImage::ImageRgb8(image)
        .write_to(&mut png, ImageFormat::Png)
        .map_err(|e| format!("PNG encoding failed: {e}"))?;
    Ok(png.into_inner())
}

fn check_geometry(geometry: Geometry) -> Result<(), String> {
    if geometry.cols == 0 || geometry.rows == 0 || geometry.cell_px < 4 {
        return Err("geometry needs at least one cell and cells of at least 4 px".to_string());
    }
    if geometry.cells() <= HEADER_CELLS {
        return Err(format!(
            "a tile needs more than {HEADER_CELLS} cells for its header"
        ));
    }
    Ok(())
}

fn body_bits(mode: AlphabetMode) -> Result<u32, String> {
    match mode {
        AlphabetMode::Dense64 => Ok(DENSE_BITS),
        AlphabetMode::DensePlus128 => Ok(DENSE_PLUS_BITS),
        AlphabetMode::Readable52 => {
            Err("Readable52 needs alphanumeric glyphs, which are not implemented yet".to_string())
        }
    }
}

/// Header code for a mode. Callers have already passed `body_bits`, so
/// Readable52 is never seen here.
fn mode_code(mode: AlphabetMode) -> Result<u8, String> {
    match mode {
        AlphabetMode::Dense64 => Ok(MODE_DENSE64),
        AlphabetMode::DensePlus128 => Ok(MODE_DENSE_PLUS_128),
        AlphabetMode::Readable52 => Err("Readable52 has no tile mode code yet".to_string()),
    }
}

fn body_bits_for_code(code: u8) -> Result<u32, String> {
    match code {
        MODE_DENSE64 => Ok(DENSE_BITS),
        MODE_DENSE_PLUS_128 => Ok(DENSE_PLUS_BITS),
        other => Err(format!("unknown tile mode {other}")),
    }
}

/// Pixel-centre coordinate of pixel `index` in [-1, 1].
fn sample(index: u32, cell_px: u32) -> f64 {
    (f64::from(index) + 0.5) / f64::from(cell_px) * 2.0 - 1.0
}

/// For each shape, whether each pixel of a cell lies inside it. Indexed by
/// `py * cell_px + px`, the same order `read_cell` uses.
fn shape_templates(cell_px: u32) -> Vec<Vec<bool>> {
    let pixels = cell_px * cell_px;
    SHAPES
        .iter()
        .map(|shape| {
            (0..pixels)
                .map(|i| shape.contains(sample(i % cell_px, cell_px), sample(i / cell_px, cell_px)))
                .collect()
        })
        .collect()
}

/// Reads one cell: the shape whose outline agrees with the most pixels, and
/// the palette colour nearest the mean of the ink.
fn read_cell(image: &RgbImage, cell: usize, geometry: Geometry, templates: &[Vec<bool>]) -> u8 {
    let cell_px = geometry.cell_px;
    let x0 = (cell % geometry.cols) as u32 * cell_px;
    let y0 = (cell / geometry.cols) as u32 * cell_px;
    let mut scores = [0usize; SHAPE_COUNT];
    let mut ink_sum = [0u64; 3];
    let mut ink_count = 0u64;

    for py in 0..cell_px {
        for px in 0..cell_px {
            let [r, g, b] = image.get_pixel(x0 + px, y0 + py).0;
            let ink = 765 - (u32::from(r) + u32::from(g) + u32::from(b)) > INK_THRESHOLD;
            let index = (py * cell_px + px) as usize;
            for (score, template) in scores.iter_mut().zip(templates) {
                if template[index] == ink {
                    *score += 1;
                }
            }
            if ink {
                ink_sum[0] += u64::from(r);
                ink_sum[1] += u64::from(g);
                ink_sum[2] += u64::from(b);
                ink_count += 1;
            }
        }
    }

    let shape = scores.iter().enumerate().fold(
        0,
        |best, (index, &score)| if score > scores[best] { index } else { best },
    );
    let colour = if ink_count == 0 {
        0
    } else {
        nearest_colour(ink_sum.map(|total| total as f64 / ink_count as f64))
    };
    (colour << 4) | shape as u8
}

fn nearest_colour(mean: [f64; 3]) -> u8 {
    let mut best = 0;
    let mut best_distance = f64::MAX;
    for (index, colour) in PALETTE.iter().enumerate() {
        let distance: f64 = (0..3)
            .map(|c| (mean[c] - f64::from(colour[c])).powi(2))
            .sum();
        if distance < best_distance {
            best = index;
            best_distance = distance;
        }
    }
    best as u8
}

/// Splits `bytes` into `bits`-wide symbols, most significant bit first. The
/// last symbol is padded with zero bits.
fn bytes_to_symbols(bytes: &[u8], bits: u32) -> Vec<u8> {
    let mut symbols = Vec::with_capacity((bytes.len() * 8).div_ceil(bits as usize));
    let mut acc = 0u32;
    let mut filled = 0u32;
    for &byte in bytes {
        for shift in (0..8).rev() {
            acc = (acc << 1) | u32::from((byte >> shift) & 1);
            filled += 1;
            if filled == bits {
                symbols.push(acc as u8);
                acc = 0;
                filled = 0;
            }
        }
    }
    if filled > 0 {
        symbols.push((acc << (bits - filled)) as u8);
    }
    symbols
}

/// Joins `bits`-wide symbols back into bytes. Trailing bits that do not fill
/// a whole byte are dropped.
fn symbols_to_bytes(symbols: &[u8], bits: u32) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(symbols.len() * bits as usize / 8);
    let mut acc = 0u32;
    let mut filled = 0u32;
    for &symbol in symbols {
        for shift in (0..bits).rev() {
            acc = (acc << 1) | (u32::from(symbol) >> shift & 1);
            filled += 1;
            if filled == 8 {
                bytes.push(acc as u8);
                acc = 0;
                filled = 0;
            }
        }
    }
    bytes
}

#[cfg(test)]
mod tests {
    use super::*;

    const SMALL: Geometry = Geometry {
        cols: 40,
        rows: 40,
        cell_px: 12,
    };

    fn payload(len: usize) -> Vec<u8> {
        let mut state = 0x2545_F491u32;
        (0..len)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (state >> 24) as u8
            })
            .collect()
    }

    fn mismatches(a: &[bool], b: &[bool]) -> usize {
        a.iter().zip(b).filter(|(x, y)| x != y).count()
    }

    #[test]
    fn shapes_are_pairwise_distinct_at_tile_resolution() {
        let templates = shape_templates(12);
        let pixels = 12 * 12;
        let mut too_close = Vec::new();
        for a in 0..SHAPE_COUNT {
            for b in a + 1..SHAPE_COUNT {
                let differ = mismatches(&templates[a], &templates[b]);
                if differ < pixels / 10 {
                    too_close.push(format!("{:?}/{:?}={differ}", SHAPES[a], SHAPES[b]));
                }
            }
        }
        assert!(
            too_close.is_empty(),
            "shape pairs under 10% apart: {too_close:?}"
        );
    }

    #[test]
    fn palette_colours_are_pairwise_distinct() {
        for (index, a) in PALETTE.iter().enumerate() {
            for b in &PALETTE[index + 1..] {
                let distance: f64 = (0..3)
                    .map(|c| (f64::from(a[c]) - f64::from(b[c])).powi(2))
                    .sum::<f64>()
                    .sqrt();
                assert!(
                    distance >= 60.0,
                    "colours {a:?} and {b:?} are only {distance:.0} apart"
                );
            }
        }
    }

    #[test]
    fn dense64_tile_round_trips_at_full_capacity() {
        let capacity = (SMALL.cells() - HEADER_CELLS) * 6 / 8;
        let data = payload(capacity);
        let image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn dense_plus_tile_round_trips_and_the_decoder_finds_its_mode() {
        let capacity = (SMALL.cells() - HEADER_CELLS) * 7 / 8;
        let data = payload(capacity);
        let image = encode_tile(&data, AlphabetMode::DensePlus128, SMALL).unwrap();
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn decoding_survives_gain_loss_and_noise() {
        let data = payload(200);
        let mut image = encode_tile(&data, AlphabetMode::DensePlus128, SMALL).unwrap();
        let mut state = 0x9E37_79B9u32;
        for pixel in image.pixels_mut() {
            for channel in pixel.0.iter_mut() {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let noise = (state >> 24) as i32 % 41 - 20;
                let value = (f64::from(*channel) * 0.9) as i32 + noise;
                *channel = value.clamp(0, 255) as u8;
            }
        }
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn readable52_is_refused_until_glyphs_exist() {
        let error = encode_tile(b"x", AlphabetMode::Readable52, SMALL).unwrap_err();
        assert!(error.contains("Readable52"));
    }

    #[test]
    fn oversized_payload_is_refused() {
        let capacity = (SMALL.cells() - HEADER_CELLS) * 6 / 8;
        assert!(encode_tile(&payload(capacity + 1), AlphabetMode::Dense64, SMALL).is_err());
    }

    #[test]
    fn a_damaged_cell_fails_the_digest() {
        let data = payload(300);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        // Paint a whole body cell white, then a different glyph into it.
        let cell = HEADER_CELLS + 20;
        let (x0, y0) = (
            (cell % SMALL.cols) as u32 * SMALL.cell_px,
            (cell / SMALL.cols) as u32 * SMALL.cell_px,
        );
        for py in 0..SMALL.cell_px {
            for px in 0..SMALL.cell_px {
                image.put_pixel(x0 + px, y0 + py, Rgb([255, 255, 255]));
            }
        }
        draw_glyph(&mut image, x0, y0, 0x3F, SMALL.cell_px);
        assert!(decode_tile(&image, SMALL).unwrap_err().contains("SHA-256"));
    }

    #[test]
    fn every_symbol_reads_back_as_itself() {
        let geometry = Geometry {
            cols: 1,
            rows: 1,
            cell_px: 12,
        };
        let templates = shape_templates(12);
        for symbol in 0..=127u8 {
            let mut image = RgbImage::from_pixel(12, 12, Rgb([255, 255, 255]));
            draw_glyph(&mut image, 0, 0, symbol, 12);
            assert_eq!(
                read_cell(&image, 0, geometry, &templates),
                symbol,
                "symbol {symbol}"
            );
        }
    }

    #[test]
    fn glyph_sheet_has_one_cell_per_shape_and_colour() {
        assert_eq!(glyph_sheet(12).dimensions(), (8 * 14 + 2, 16 * 14 + 2));
        assert!(glyph_sheet_png(2).is_err());
    }

    #[test]
    fn png_round_trips_in_both_modes_and_rejects_non_images() {
        for mode in [AlphabetMode::Dense64, AlphabetMode::DensePlus128] {
            let data = payload(500);
            let png = encode_png(&data, mode).unwrap();
            assert_eq!(decode_png(&png).unwrap(), data, "{mode:?}");
        }
        assert!(decode_png(b"not an image").is_err());
    }

    #[test]
    fn foreign_and_mis_sized_images_are_refused() {
        let blank = RgbImage::from_pixel(480, 480, Rgb([255, 255, 255]));
        assert!(decode_tile(&blank, SMALL).is_err());
        let wrong_size = RgbImage::from_pixel(100, 100, Rgb([255, 255, 255]));
        assert!(decode_tile(&wrong_size, SMALL).unwrap_err().contains("px"));
    }
}
