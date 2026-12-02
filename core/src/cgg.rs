//! Chromatic–Geometric–Glyph (CGG) tiles: a dense visual alphabet of coloured
//! geometric shapes, and the tile format that carries bytes in it.
//!
//! Two wire-format versions can be read. Version 3 is written by `encode_tile`.
//! Version 1 is still read, so tiles made before version 2 decode. Version 2 tiles
//! are not read: none are known to be in use. The glyph
//! outlines and colour values are part of the optical format: a tile rendered
//! with one shape table or palette does not decode with another.
//!
//! A tile is a grid of cells read row by row. The four 2 × 2 corner blocks are
//! solid black fiducials that carry no data, so a camera can locate the grid.
//! The header is at 6 bits per cell (Dense64): in version 3 it is in the centre
//! rows, in version 1 at the start. The rest carry the body at the density the
//! header names, so a decoder needs no mode argument.
//!
//! Version 3 header, protected by a Reed–Solomon code with 32 check bytes:
//!   magic `CGG` (3), version 3 (1), mode (1), body check bytes (1),
//!   payload length (4, little endian), SHA-256 of the payload (32).
//!
//! Version 3 body: a whole number of 255-byte Reed–Solomon codewords, each with
//! the body check bytes the header names. The codewords are interleaved byte by
//! byte, so a run of adjacent bad bytes falls across several codewords, each of
//! which sees few errors. The SHA-256 in the header still checks the payload.
//!
//! The cells left over after the whole codewords carry no symbol. They come first, in
//! the top rows, where the camera reads worst, and the body starts below them.
//!
//! Version 1 header: magic `CGG1` (4), mode (1), payload length (4), SHA-256 (32),
//! with 16 check bytes. Its body uses 32 check bytes per codeword, in order, with
//! no interleaving.

use std::io::Cursor;

use image::{DynamicImage, ImageFormat, Rgb, RgbImage};

use crate::codec::AlphabetMode;
use crate::{hash, rs};

/// Number of shapes. A symbol's low four bits select the shape.
pub const SHAPE_COUNT: usize = 16;

/// Colours by index. A symbol's high two bits select the colour. There are four
/// individual inks and no blends: a blend such as orange or cyan sits between
/// two of these, so a camera or a screen can move it onto a neighbour. Both wire
/// versions share this palette.
pub const PALETTE: [[u8; 3]; 4] = [
    [230, 30, 30], // 0 red
    [30, 185, 60], // 1 green
    [30, 80, 230], // 2 blue
    [20, 20, 20],  // 3 black
];

/// Shapes by index in version 3, as drawn in a cell that spans [-1, 1] on both
/// axes. Version 2 replaced the star (index 2) with a diamond, and version 3 keeps it.
pub const SHAPES: [Shape; SHAPE_COUNT] = [
    Shape::Circle,
    Shape::Square,
    Shape::Diamond,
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

/// Shapes by index in version 1. Kept so version 1 tiles still decode, and
/// public so calibration tools can score version 1 captures.
pub const SHAPES_V1: [Shape; SHAPE_COUNT] = [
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

/// Check bytes that protect each header, so a few misread header cells are repaired.
const HEADER_PARITY: usize = 16;

/// Largest Reed–Solomon codeword, in bytes. A tile body is a run of these.
const BLOCK_BYTES: usize = 255;

/// Body check bytes that version 3 tiles use unless the caller asks for more or
/// fewer. 64 is final: on the device frames the worst codeword had 16 wrong bytes,
/// against a limit of 32, and the unused cells now sit in the worst rows (see
/// `docs/dense64-design.md`).
pub const DEFAULT_BODY_PARITY: usize = 64;

/// Version 1 tile header: magic (4), mode (1), payload length (4), SHA-256 (32).
const V1_MAGIC: [u8; 4] = *b"CGG1";
const V1_HEADER_BYTES: usize = 41;
const V1_HEADER_CODEWORD_BYTES: usize = V1_HEADER_BYTES + HEADER_PARITY;
const V1_HEADER_CELLS: usize = (V1_HEADER_CODEWORD_BYTES * 8).div_ceil(DENSE_BITS as usize);

/// Version 1 body check bytes per codeword.
const V1_BODY_PARITY: usize = 32;

/// Version 3 header: magic (3), version (1), mode (1), body check bytes (1),
/// payload length (4), SHA-256 (32). It has 32 check bytes, so up to 16 of its
/// bytes may be wrong. It sits in the centre rows, from data cell `header_start`.
const MAGIC_PREFIX: [u8; 3] = *b"CGG";
const VERSION_3: u8 = 3;
const V3_HEADER_BYTES: usize = 42;
const V3_HEADER_PARITY: usize = 32;
const V3_HEADER_CODEWORD_BYTES: usize = V3_HEADER_BYTES + V3_HEADER_PARITY;
const V3_HEADER_CELLS: usize = (V3_HEADER_CODEWORD_BYTES * 8).div_ceil(DENSE_BITS as usize);
/// A version 3 body codeword in cells: 255 bytes at 6 bits per cell, which is exact.
const V3_BLOCK_CELLS: usize = BLOCK_BYTES * 8 / DENSE_BITS as usize;

const MODE_DENSE64: u8 = 0;
/// Mode code of the retired DensePlus128 alphabet. It is reserved so that such a
/// tile is refused with a clear error and never misread as Dense64.
const MODE_RETIRED_DENSE_PLUS_128: u8 = 1;

/// Summed distance from white (out of 765) that a cell's strongest pixel needs
/// before the cell counts as inked at all. Below it, the cell is blank.
const INK_THRESHOLD: u32 = 150;

/// Radius of round shapes, in cell units.
const RADIUS: f64 = 0.85;

/// Side of each corner fiducial, in cells. A fiducial is solid black and
/// carries no data, so a camera can find the grid and rectify the tile.
const FIDUCIAL_SIDE: usize = 2;

/// Cells taken by the four corner fiducials.
const FIDUCIAL_CELLS: usize = 4 * FIDUCIAL_SIDE * FIDUCIAL_SIDE;

/// White cells beside the fiducials, two per fiducial edge cell. Black glyphs
/// in these places would touch a fiducial under blur and merge with it, so the
/// cells carry no data.
const MARGIN_CELLS: usize = 8 * FIDUCIAL_SIDE;

/// Cells that carry no data: the fiducials and their margins.
const RESERVED_CELLS: usize = FIDUCIAL_CELLS + MARGIN_CELLS;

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
    /// Measured in calibration and not used by any version: it confuses with circles.
    Pentagon,
    /// The shape that replaces the star from version 2 on.
    Diamond,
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
            Shape::Pentagon => inside_polygon(&PENTAGON, u, v),
            Shape::Diamond => u.abs() + v.abs() <= DIAMOND_RADIUS,
        }
    }
}

/// Half-diagonal of the diamond, in cell units.
const DIAMOND_RADIUS: f64 = 0.9;

/// Regular pentagon with apex up, circumradius 0.85, in cell units.
const PENTAGON: [(f64, f64); 5] = [
    (0.0, -0.85),
    (0.808_426, -0.262_653),
    (0.499_613, 0.687_664),
    (-0.499_613, 0.687_664),
    (-0.808_426, -0.262_653),
];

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
    /// 64 × 64 cells of 16 px, a 1024 × 1024 px tile. Cells need to be about
    /// 12 px or more in the camera's image, so denser grids read less reliably.
    pub const DEFAULT: Geometry = Geometry {
        cols: 64,
        rows: 64,
        cell_px: 16,
    };

    /// Total number of cells.
    pub fn cells(self) -> usize {
        self.cols * self.rows
    }
}

/// Renders one symbol into the cell whose top-left pixel is (`x0`, `y0`), using
/// the version 3 shapes. Only the glyph's ink is painted.
pub fn draw_glyph(image: &mut RgbImage, x0: u32, y0: u32, symbol: u8, cell_px: u32) {
    draw_symbol(image, x0, y0, symbol, cell_px, &SHAPES);
}

fn draw_symbol(image: &mut RgbImage, x0: u32, y0: u32, symbol: u8, cell_px: u32, shapes: &[Shape]) {
    let shape = shapes[usize::from(symbol & 0x0F)];
    let colour = Rgb(PALETTE[usize::from((symbol & 0x7F) >> 4)]);
    for py in 0..cell_px {
        for px in 0..cell_px {
            if shape.contains(sample(px, cell_px), sample(py, cell_px)) {
                image.put_pixel(x0 + px, y0 + py, colour);
            }
        }
    }
}

/// Centres of the four corner fiducials, in pixels, clockwise from the top
/// left: top left, top right, bottom right, bottom left.
pub fn fiducial_centres(geometry: Geometry) -> [(f64, f64); 4] {
    let half = FIDUCIAL_SIDE as f64 / 2.0;
    let cell_px = f64::from(geometry.cell_px);
    let left = half * cell_px;
    let right = (geometry.cols as f64 - half) * cell_px;
    let top = half * cell_px;
    let bottom = (geometry.rows as f64 - half) * cell_px;
    [(left, top), (right, top), (right, bottom), (left, bottom)]
}

/// Payload bytes one tile of `geometry` carries in `mode` at the default body
/// check bytes. The body is a whole number of protected codewords, so a few
/// bytes at its end go unused.
pub fn payload_capacity(mode: AlphabetMode, geometry: Geometry) -> Result<usize, String> {
    check_geometry(geometry)?;
    Ok(body_blocks(mode, geometry)? * (BLOCK_BYTES - DEFAULT_BODY_PARITY))
}

/// Codewords in one tile's body, after the header cells and excluding the
/// corner fiducials. Independent of the check byte count.
fn body_blocks(mode: AlphabetMode, geometry: Geometry) -> Result<usize, String> {
    let bits = body_bits(mode)? as usize;
    let data_cells = geometry.cells() - RESERVED_CELLS;
    Ok((data_cells - V3_HEADER_CELLS) * bits / 8 / BLOCK_BYTES)
}

/// Data cells at the start of a version 3 tile that carry no symbol. The body is a
/// whole number of codewords, so the cells left over after them are the unused ones.
/// They come first, in the top rows, where the camera reads worst, and the body starts
/// below them.
fn v3_slack_cells(geometry: Geometry) -> usize {
    (geometry.cells() - RESERVED_CELLS - V3_HEADER_CELLS) % V3_BLOCK_CELLS
}

/// Data cell where the version 3 header starts: the first data cell of the centre row,
/// so the header sits mid-tile, where the camera blurs least. The body fills the data
/// cells after the unused cells (see `v3_slack_cells`), before the header and after it.
fn header_start(geometry: Geometry) -> usize {
    data_cells(geometry)
        .take_while(|&cell| cell / geometry.cols < geometry.rows / 2)
        .count()
}

/// Encodes `payload` as a version 3 tile image in `mode`, with the default body
/// check bytes.
pub fn encode_tile(
    payload: &[u8],
    mode: AlphabetMode,
    geometry: Geometry,
) -> Result<RgbImage, String> {
    encode_tile_with_parity(payload, mode, geometry, DEFAULT_BODY_PARITY)
}

/// Encodes `payload` as a version 3 tile image in `mode`, with `parity` check
/// bytes in each body codeword. More check bytes repair more damage and carry
/// less payload. `parity` must be even and from 2 to 254.
pub fn encode_tile_with_parity(
    payload: &[u8],
    mode: AlphabetMode,
    geometry: Geometry,
    parity: usize,
) -> Result<RgbImage, String> {
    check_geometry(geometry)?;
    check_body_parity(parity)?;
    let blocks = body_blocks(mode, geometry)?;
    let data_per_block = BLOCK_BYTES - parity;
    let capacity = blocks * data_per_block;
    if payload.len() > capacity {
        return Err(format!(
            "payload is {} bytes; a {mode:?} tile of this size holds {capacity} at {parity} check bytes",
            payload.len(),
        ));
    }

    let mut header = Vec::with_capacity(V3_HEADER_BYTES);
    header.extend_from_slice(&MAGIC_PREFIX);
    header.push(VERSION_3);
    header.push(mode_code(mode)?);
    header.push(parity as u8);
    header.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    header.extend_from_slice(&hash::sha256(payload));

    let mut data = payload.to_vec();
    data.resize(blocks * data_per_block, 0);
    let codewords: Vec<Vec<u8>> = data
        .chunks(data_per_block)
        .map(|block| rs::encode(block, parity))
        .collect();
    let body = interleave(&codewords);
    render(
        &rs::encode(&header, V3_HEADER_PARITY),
        header_start(geometry),
        v3_slack_cells(geometry),
        &body,
        mode,
        geometry,
        &SHAPES,
    )
}

/// Draws a tile. The header codeword's cells go at data cell `header_at`, at Dense64;
/// the first `unused` data cells carry no symbol and are drawn as symbol 0; the body's
/// cells fill the other data cells in order, at `mode`. Fiducials and their margins
/// are drawn as they should be.
fn render(
    header_codeword: &[u8],
    header_at: usize,
    unused: usize,
    body: &[u8],
    mode: AlphabetMode,
    geometry: Geometry,
    shapes: &[Shape],
) -> Result<RgbImage, String> {
    let header = bytes_to_symbols(header_codeword, DENSE_BITS);
    let mut body = bytes_to_symbols(body, body_bits(mode)?).into_iter();
    let data_count = data_cells(geometry).count();
    let symbols: Vec<u8> = (0..data_count)
        .map(|position| {
            if position < unused {
                0
            } else if (header_at..header_at + header.len()).contains(&position) {
                header[position - header_at]
            } else {
                body.next().unwrap_or(0)
            }
        })
        .collect();
    let cell_px = geometry.cell_px;
    let mut image = RgbImage::from_pixel(
        geometry.cols as u32 * cell_px,
        geometry.rows as u32 * cell_px,
        Rgb([255, 255, 255]),
    );
    let mut symbols = symbols.into_iter();
    for cell in 0..geometry.cells() {
        let (x0, y0) = cell_origin(cell, geometry);
        if is_fiducial(cell, geometry) {
            fill_cell(&mut image, x0, y0, cell_px, Rgb([0, 0, 0]));
        } else if !is_margin(cell, geometry) {
            let symbol = symbols.next().unwrap_or(0);
            draw_symbol(&mut image, x0, y0, symbol, cell_px, shapes);
        }
    }
    Ok(image)
}

/// Every glyph outline tried while choosing the glyph set: the 16 version 1
/// shapes plus the two candidates. Calibration tools measure these against the camera.
pub const CANDIDATE_SHAPES: [Shape; 18] = [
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
    Shape::Pentagon,
    Shape::Diamond,
];

/// Indices of the data cells of a tile, in tile order. Fiducials and margins
/// are excluded.
pub fn data_cell_indices(geometry: Geometry) -> Vec<usize> {
    data_cells(geometry).collect()
}

/// One data cell as the decoder reads it, for calibration tools.
#[derive(Clone, Copy, Debug)]
pub struct CellMeasure {
    /// Index into the shape list passed to `measure_cells`.
    pub shape: usize,
    /// How far the best shape stood above the runner-up, as a correlation difference.
    pub shape_margin: f64,
    /// Direction of the ink, scaled so its largest channel is 1; `None` if blank.
    pub ink: Option<[f64; 3]>,
}

/// Measures the given cells with the decoder's own shape reader, scoring against `shapes`.
pub fn measure_cells(
    image: &RgbImage,
    geometry: Geometry,
    cells: &[usize],
    shapes: &[Shape],
) -> Vec<CellMeasure> {
    let templates = shape_templates(geometry.cell_px, shapes);
    cells
        .iter()
        .map(|&cell| {
            let peak = cell_peak(image, cell, geometry);
            let reading = read_cell(image, cell, geometry, &templates, peak, INK_THRESHOLD);
            CellMeasure {
                shape: usize::from(reading.shape),
                shape_margin: reading.shape_margin,
                ink: reading.ink,
            }
        })
        .collect()
}

/// The colour centres the decoder calibrates from the ink directions of a tile.
pub fn colour_centres(inks: &[[f64; 3]]) -> [[f64; 3]; PALETTE.len()] {
    calibrate(inks)
}

/// The colour centre nearest `ink`, and its margin over the runner-up.
pub fn nearest_colour(ink: [f64; 3], centres: &[[f64; 3]]) -> (usize, f64) {
    nearest(ink, centres)
}

/// Wire-format versions a tile can carry.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Version {
    One,
    Three,
}

impl Version {
    fn shapes(self) -> &'static [Shape] {
        match self {
            Version::One => &SHAPES_V1,
            Version::Three => &SHAPES,
        }
    }
}

/// The outcome of reading a tile as one version.
enum Attempt {
    /// The header is not this version's, so the tile may be another version.
    NotThisVersion,
    /// The header is this version's, but the tile cannot be read.
    Failed(String),
    /// The payload, checked against the header's SHA-256.
    Read(Vec<u8>),
}

/// Reads a tile image back into the payload it carries.
///
/// The image must be exactly `geometry` in pixels. The version and mode come
/// from the tile header. Returns an error for a foreign image, a corrupt tile,
/// an unsupported version, or a tile whose payload fails its SHA-256 check.
pub fn decode_tile(image: &RgbImage, geometry: Geometry) -> Result<Vec<u8>, String> {
    check_geometry(geometry)?;
    check_image(image, geometry)?;
    match decode_as(image, geometry, Version::Three) {
        Attempt::Read(payload) => Ok(payload),
        Attempt::Failed(error) => Err(error),
        Attempt::NotThisVersion => match decode_as(image, geometry, Version::One) {
            Attempt::Read(payload) => Ok(payload),
            Attempt::Failed(error) => Err(error),
            Attempt::NotThisVersion => Err("not a CGG tile".to_string()),
        },
    }
}

/// Reads every cell with `version`'s shapes, calibrates the colours on the
/// whole tile, and decodes the result as that version.
fn decode_as(image: &RgbImage, geometry: Geometry, version: Version) -> Attempt {
    let templates = shape_templates(geometry.cell_px, version.shapes());
    let cells: Vec<usize> = data_cells(geometry).collect();
    let peaks: Vec<u32> = cells
        .iter()
        .map(|&cell| cell_peak(image, cell, geometry))
        .collect();
    // The first threshold is the fixed one, which a well-exposed tile needs. A
    // dim or washed-out tile can leave every peak below it, so the next
    // threshold comes from the tile's own peaks.
    let mut best = Attempt::NotThisVersion;
    for threshold in ink_thresholds(&peaks) {
        // Every cell is read and the colour centres are calibrated on the whole
        // tile, which is far more reference than the header alone.
        let (symbols, margins) =
            read_symbols(image, geometry, &templates, &cells, &peaks, threshold);
        let attempt = match version {
            Version::One => decode_version_1(&symbols, &margins),
            Version::Three => decode_version_3(
                &symbols,
                &margins,
                header_start(geometry),
                v3_slack_cells(geometry),
            ),
        };
        match attempt {
            Attempt::Read(payload) => return Attempt::Read(payload),
            Attempt::Failed(error) => {
                best = Attempt::Failed(error);
            }
            Attempt::NotThisVersion => {}
        }
    }
    best
}

/// Reads each cell of `cells` with the deterministic reader and calibrates the
/// colour centres on the whole set. Returns one symbol and margin per cell.
fn read_symbols(
    image: &RgbImage,
    geometry: Geometry,
    templates: &[Vec<f64>],
    cells: &[usize],
    peaks: &[u32],
    threshold: u32,
) -> (Vec<u8>, Vec<f64>) {
    let readings: Vec<CellReading> = cells
        .iter()
        .zip(peaks)
        .map(|(&cell, &peak)| read_cell(image, cell, geometry, templates, peak, threshold))
        .collect();
    let centres = calibrate(&inks(&readings));
    readings
        .iter()
        .map(|&reading| read_symbol(reading, &centres))
        .unzip()
}

/// The symbols and margins the deterministic reader reads from a version 3 tile,
/// one per data cell. On a clean tile these are the symbols the encoder wrote, so
/// tests use them as the truth.
#[cfg(test)]
pub(crate) fn read_symbols_deterministic(
    image: &RgbImage,
    geometry: Geometry,
) -> (Vec<u8>, Vec<f64>) {
    let templates = shape_templates(geometry.cell_px, Version::Three.shapes());
    let cells: Vec<usize> = data_cells(geometry).collect();
    let peaks: Vec<u32> = cells
        .iter()
        .map(|&cell| cell_peak(image, cell, geometry))
        .collect();
    read_symbols(image, geometry, &templates, &cells, &peaks, INK_THRESHOLD)
}

/// Reads one cell patch (see [`cell_patch`]). Returns the symbol and its margin over
/// the runner-up, or `None` when the reader cannot read the patch.
pub type CellReader<'a> = dyn Fn(&[f32]) -> Option<(u8, f64)> + Sync + 'a;

/// Side of a cell patch, in pixels: the input size of the neural cell reader.
pub const PATCH_SIDE: u32 = 16;

/// Values in one cell patch: [`PATCH_SIDE`] squared pixels, three channels each.
pub const PATCH_LEN: usize = (PATCH_SIDE * PATCH_SIDE * 3) as usize;

/// Fills `out` with `cell` as a [`PATCH_SIDE`] square of RGB values in [0, 1],
/// row by row. Each patch pixel samples the cell at its own centre, so a cell of any
/// size fits the reader's fixed input.
pub fn cell_patch(image: &RgbImage, cell: usize, geometry: Geometry, out: &mut [f32]) {
    assert_eq!(out.len(), PATCH_LEN, "a cell patch holds PATCH_LEN values");
    let (x0, y0) = cell_origin(cell, geometry);
    let cell_px = geometry.cell_px;
    for v in 0..PATCH_SIDE {
        let py = ((2 * v + 1) * cell_px / (2 * PATCH_SIDE)).min(cell_px - 1);
        for u in 0..PATCH_SIDE {
            let px = ((2 * u + 1) * cell_px / (2 * PATCH_SIDE)).min(cell_px - 1);
            let [r, g, b] = image.get_pixel(x0 + px, y0 + py).0;
            let index = ((v * PATCH_SIDE + u) * 3) as usize;
            out[index] = f32::from(r) / 255.0;
            out[index + 1] = f32::from(g) / 255.0;
            out[index + 2] = f32::from(b) / 255.0;
        }
    }
}

/// Decodes a rectified tile with `read`, one cell at a time, and checks it as
/// `decode_tile` does. The header cells are read first. The tile's version must show
/// in the header before the body is read, so a tile in the wrong orientation costs
/// only the header.
pub fn decode_tile_classified(
    image: &RgbImage,
    geometry: Geometry,
    read: &CellReader<'_>,
) -> Result<Vec<u8>, String> {
    check_geometry(geometry)?;
    check_image(image, geometry)?;
    let cells: Vec<usize> = data_cells(geometry).collect();
    let header_at = header_start(geometry);
    let unused = v3_slack_cells(geometry);
    let header = header_at..header_at + V3_HEADER_CELLS;
    let mut symbols = vec![0u8; cells.len()];
    let mut margins = vec![0f64; cells.len()];
    // The version 3 header is read first. Its version decides which reader the body
    // needs, so a tile of another version costs only this header and, if needed, the
    // version 1 header.
    read_classified(
        image,
        geometry,
        &cells[header.clone()],
        read,
        &mut symbols[header.clone()],
        &mut margins[header.clone()],
    )?;

    // The body is still zero here. A version whose header decodes gives a result
    // other than NotThisVersion, and any other header gives NotThisVersion.
    let version = if !matches!(
        decode_version_3(&symbols, &margins, header_at, unused),
        Attempt::NotThisVersion
    ) {
        Version::Three
    } else {
        let v1_header = 0..V1_HEADER_CELLS;
        read_classified(
            image,
            geometry,
            &cells[v1_header.clone()],
            read,
            &mut symbols[v1_header.clone()],
            &mut margins[v1_header.clone()],
        )?;
        if matches!(
            decode_version_1(&symbols, &margins),
            Attempt::NotThisVersion
        ) {
            return Err("not a CGG tile".to_string());
        }
        Version::One
    };

    // Every data cell not read yet: those before the version 3 header and those after
    // it. The version 1 header cells, if they were read above, are read again to the
    // same symbols.
    read_classified_parallel(
        image,
        geometry,
        &cells[..header.start],
        read,
        &mut symbols[..header.start],
        &mut margins[..header.start],
    )?;
    read_classified_parallel(
        image,
        geometry,
        &cells[header.end..],
        read,
        &mut symbols[header.end..],
        &mut margins[header.end..],
    )?;
    let attempt = match version {
        Version::Three => decode_version_3(&symbols, &margins, header_at, unused),
        Version::One => decode_version_1(&symbols, &margins),
    };
    match attempt {
        Attempt::Read(payload) => Ok(payload),
        Attempt::Failed(error) => Err(error),
        Attempt::NotThisVersion => Err("not a CGG tile".to_string()),
    }
}

/// Reads each cell in `cells` with `read`, writing its symbol and margin.
fn read_classified(
    image: &RgbImage,
    geometry: Geometry,
    cells: &[usize],
    read: &CellReader<'_>,
    symbols: &mut [u8],
    margins: &mut [f64],
) -> Result<(), String> {
    let mut patch = [0f32; PATCH_LEN];
    for ((&cell, symbol), margin) in cells.iter().zip(symbols.iter_mut()).zip(margins.iter_mut()) {
        cell_patch(image, cell, geometry, &mut patch);
        let (value, gap) =
            read(&patch).ok_or_else(|| "the cell reader could not read a cell".to_string())?;
        *symbol = value;
        *margin = gap;
    }
    Ok(())
}

/// `read_classified` with the cells split across threads. Each cell is read on its
/// own, so the result does not depend on how the cells are split.
fn read_classified_parallel(
    image: &RgbImage,
    geometry: Geometry,
    cells: &[usize],
    read: &CellReader<'_>,
    symbols: &mut [u8],
    margins: &mut [f64],
) -> Result<(), String> {
    let threads = std::thread::available_parallelism()
        .map_or(1, |n| n.get())
        .clamp(1, 4);
    let chunk = cells.len().div_ceil(threads).max(1);
    std::thread::scope(|scope| {
        let workers: Vec<_> = cells
            .chunks(chunk)
            .zip(symbols.chunks_mut(chunk))
            .zip(margins.chunks_mut(chunk))
            .map(|((cells, symbols), margins)| {
                scope.spawn(move || read_classified(image, geometry, cells, read, symbols, margins))
            })
            .collect();
        workers.into_iter().try_for_each(|worker| {
            worker
                .join()
                .unwrap_or_else(|_| Err("the cell reader thread failed".to_string()))
        })
    })
}

/// Ink thresholds to try, in order: the fixed threshold, then Otsu's split of the
/// tile's own cell peaks into blank and inked cells. The second only applies
/// when the two differ and the split is a real one.
fn ink_thresholds(peaks: &[u32]) -> Vec<u32> {
    let mut thresholds = vec![INK_THRESHOLD];
    if let Some(split) = otsu_split(peaks) {
        if split.abs_diff(INK_THRESHOLD) > 10 {
            thresholds.push(split);
        }
    }
    thresholds
}

/// Otsu's threshold over the cell peaks: the value that best separates blank
/// cells from inked ones. `None` when the peaks have no clear two-group shape.
fn otsu_split(peaks: &[u32]) -> Option<u32> {
    const LEVELS: usize = 766;
    let mut histogram = vec![0f64; LEVELS];
    for &peak in peaks {
        histogram[(peak as usize).min(LEVELS - 1)] += 1.0;
    }
    let total = peaks.len() as f64;
    if total == 0.0 {
        return None;
    }
    let total_sum: f64 = histogram
        .iter()
        .enumerate()
        .map(|(v, &n)| v as f64 * n)
        .sum();
    let (mut weight_below, mut sum_below) = (0.0, 0.0);
    let mut best: Option<(f64, u32)> = None;
    for (level, &count) in histogram.iter().enumerate().take(LEVELS - 1) {
        weight_below += count;
        sum_below += level as f64 * count;
        let weight_above = total - weight_below;
        if weight_below == 0.0 || weight_above == 0.0 {
            continue;
        }
        let mean_below = sum_below / weight_below;
        let mean_above = (total_sum - sum_below) / weight_above;
        let between = weight_below * weight_above * (mean_below - mean_above).powi(2);
        if best.is_none_or(|(score, _)| between > score) {
            best = Some((between, level as u32));
        }
    }
    best.and_then(|(score, level)| {
        // A real split separates the groups by a margin, so require some spread.
        (score > 0.0 && level > 0 && level < 765).then_some(level)
    })
}

/// Decodes a version 3 tile from its data-cell symbols and margins. The header sits at
/// data cell `header_at`; the first `unused` data cells carry no symbol; the body is
/// every other data cell, in order.
fn decode_version_3(symbols: &[u8], margins: &[f64], header_at: usize, unused: usize) -> Attempt {
    let header_cells = header_at..header_at + V3_HEADER_CELLS;
    let header_bytes = symbols_to_bytes(&symbols[header_cells.clone()], DENSE_BITS);
    let header_certainty = byte_certainty(&margins[header_cells], DENSE_BITS, header_bytes.len());
    let Ok(header) = decode_block(
        &header_bytes[..V3_HEADER_CODEWORD_BYTES],
        V3_HEADER_PARITY,
        &header_certainty[..V3_HEADER_CODEWORD_BYTES],
    ) else {
        return Attempt::NotThisVersion;
    };
    if header[..MAGIC_PREFIX.len()] != MAGIC_PREFIX {
        return Attempt::NotThisVersion;
    }
    match header[3] {
        VERSION_3 => {}
        // A version 1 tile starts `CGG1`, so its header is not this version's.
        b'1' => return Attempt::NotThisVersion,
        other => {
            return Attempt::Failed(format!(
                "tile is CGG version {other}; this reader reads versions 1 and 3"
            ))
        }
    }
    let bits = match body_bits_for_code(header[4]) {
        Ok(bits) => bits,
        Err(error) => return Attempt::Failed(error),
    };
    let parity = usize::from(header[5]);
    if check_body_parity(parity).is_err() {
        return Attempt::Failed(format!(
            "tile declares {parity} body check bytes, which is not allowed"
        ));
    }
    let length = u32::from_le_bytes([header[6], header[7], header[8], header[9]]) as usize;
    let digest = &header[10..V3_HEADER_BYTES];

    // The body is every data cell outside the header and the unused cells, in order.
    let body_symbols: Vec<u8> = symbols[unused..header_at]
        .iter()
        .chain(&symbols[header_at + V3_HEADER_CELLS..])
        .copied()
        .collect();
    let body_margins: Vec<f64> = margins[unused..header_at]
        .iter()
        .chain(&margins[header_at + V3_HEADER_CELLS..])
        .copied()
        .collect();
    let body = symbols_to_bytes(&body_symbols, bits);
    let body_certainty = byte_certainty(&body_margins, bits, body.len());
    let codewords = body.len() / BLOCK_BYTES;
    if codewords == 0 {
        return Attempt::Failed("tile body holds no codeword".to_string());
    }
    let data_per_codeword = BLOCK_BYTES - parity;
    if length > codewords * data_per_codeword {
        return Attempt::Failed("header declares more bytes than the tile holds".to_string());
    }
    let stream = &body[..codewords * BLOCK_BYTES];
    let stream_certainty = &body_certainty[..codewords * BLOCK_BYTES];
    let words = deinterleave(stream, codewords);
    let certainties = deinterleave(stream_certainty, codewords);
    let mut payload = Vec::with_capacity(codewords * data_per_codeword);
    for (word, certainty) in words.iter().zip(&certainties) {
        match decode_block(word, parity, certainty) {
            Ok(data) => payload.extend(data),
            Err(error) => {
                return Attempt::Failed(format!("tile payload is damaged beyond repair: {error}"))
            }
        }
    }
    payload.truncate(length);
    verified(payload, digest)
}

/// Decodes a version 1 tile from its symbols and their margins.
fn decode_version_1(symbols: &[u8], margins: &[f64]) -> Attempt {
    let header_bytes = symbols_to_bytes(&symbols[..V1_HEADER_CELLS], DENSE_BITS);
    let header_certainty =
        byte_certainty(&margins[..V1_HEADER_CELLS], DENSE_BITS, header_bytes.len());
    let Ok(header) = decode_block(
        &header_bytes[..V1_HEADER_CODEWORD_BYTES],
        HEADER_PARITY,
        &header_certainty[..V1_HEADER_CODEWORD_BYTES],
    ) else {
        return Attempt::NotThisVersion;
    };
    if header[..V1_MAGIC.len()] != V1_MAGIC {
        return Attempt::NotThisVersion;
    }
    let bits = match body_bits_for_code(header[4]) {
        Ok(bits) => bits,
        Err(error) => return Attempt::Failed(error),
    };
    let length = u32::from_le_bytes([header[5], header[6], header[7], header[8]]) as usize;
    let digest = &header[9..V1_HEADER_BYTES];

    let body = symbols_to_bytes(&symbols[V1_HEADER_CELLS..], bits);
    let body_certainty = byte_certainty(&margins[V1_HEADER_CELLS..], bits, body.len());
    let blocks = body.len() / BLOCK_BYTES;
    let data_per_block = BLOCK_BYTES - V1_BODY_PARITY;
    if length > blocks * data_per_block {
        return Attempt::Failed("header declares more bytes than the tile holds".to_string());
    }
    let mut payload = Vec::with_capacity(blocks * data_per_block);
    for (index, block) in body[..blocks * BLOCK_BYTES].chunks(BLOCK_BYTES).enumerate() {
        let start = index * BLOCK_BYTES;
        let certainty = &body_certainty[start..start + block.len()];
        match decode_block(block, V1_BODY_PARITY, certainty) {
            Ok(data) => payload.extend(data),
            Err(error) => {
                return Attempt::Failed(format!("tile payload is damaged beyond repair: {error}"))
            }
        }
    }
    payload.truncate(length);
    verified(payload, digest)
}

/// Accepts the payload only when its SHA-256 matches the header's digest.
fn verified(payload: Vec<u8>, digest: &[u8]) -> Attempt {
    if hash::sha256(&payload).as_slice() != digest {
        return Attempt::Failed("SHA-256 mismatch: tile payload is corrupt".to_string());
    }
    Attempt::Read(payload)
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
/// column per palette colour, each cell a symbol of the Dense64 alphabet.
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

/// Checks that `image` is exactly the size `geometry` draws.
fn check_image(image: &RgbImage, geometry: Geometry) -> Result<(), String> {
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
    Ok(())
}

fn check_geometry(geometry: Geometry) -> Result<(), String> {
    if geometry.cols == 0 || geometry.rows == 0 || geometry.cell_px < 4 {
        return Err("geometry needs at least one cell and cells of at least 4 px".to_string());
    }
    let room = 2 * FIDUCIAL_SIDE + 2;
    if geometry.cols < room || geometry.rows < room {
        return Err(
            "a tile needs room for its four corner fiducials and their margins".to_string(),
        );
    }
    let data_count = geometry.cells() - RESERVED_CELLS;
    if data_count <= V3_HEADER_CELLS {
        return Err(format!(
            "a tile needs more than {V3_HEADER_CELLS} data cells for its header"
        ));
    }
    if header_start(geometry) + V3_HEADER_CELLS > data_count {
        return Err("a tile needs room for its header below its centre row".to_string());
    }
    if v3_slack_cells(geometry) > header_start(geometry) {
        return Err("a tile needs room for its unused cells above its header".to_string());
    }
    Ok(())
}

/// Accepts body check byte counts that leave at least one payload byte per codeword.
fn check_body_parity(parity: usize) -> Result<(), String> {
    if parity >= 2 && parity % 2 == 0 && parity < BLOCK_BYTES {
        Ok(())
    } else {
        Err(format!(
            "body check bytes must be an even number from 2 to {}, not {parity}",
            BLOCK_BYTES - 1
        ))
    }
}

/// True when `cell` lies in one of the four corner fiducials.
fn is_fiducial(cell: usize, geometry: Geometry) -> bool {
    let col = cell % geometry.cols;
    let row = cell / geometry.cols;
    (col < FIDUCIAL_SIDE || col >= geometry.cols - FIDUCIAL_SIDE)
        && (row < FIDUCIAL_SIDE || row >= geometry.rows - FIDUCIAL_SIDE)
}

/// True when `cell` lies beside a corner fiducial, along one of its edges and
/// within the span of that fiducial's block.
fn is_margin(cell: usize, geometry: Geometry) -> bool {
    let col = cell % geometry.cols;
    let row = cell / geometry.cols;
    let (cols, rows) = (geometry.cols, geometry.rows);
    let beside_col = |c: usize| c == FIDUCIAL_SIDE || c + FIDUCIAL_SIDE + 1 == cols;
    let beside_row = |r: usize| r == FIDUCIAL_SIDE || r + FIDUCIAL_SIDE + 1 == rows;
    let in_col_span = |c: usize| c < FIDUCIAL_SIDE || c >= cols - FIDUCIAL_SIDE;
    let in_row_span = |r: usize| r < FIDUCIAL_SIDE || r >= rows - FIDUCIAL_SIDE;
    (beside_col(col) && in_row_span(row)) || (beside_row(row) && in_col_span(col))
}

/// Indices of the data cells, in the order the payload fills them.
fn data_cells(geometry: Geometry) -> impl Iterator<Item = usize> {
    (0..geometry.cells())
        .filter(move |&cell| !is_fiducial(cell, geometry) && !is_margin(cell, geometry))
}

/// Pixel position of the top-left corner of `cell`.
fn cell_origin(cell: usize, geometry: Geometry) -> (u32, u32) {
    let col = (cell % geometry.cols) as u32;
    let row = (cell / geometry.cols) as u32;
    (col * geometry.cell_px, row * geometry.cell_px)
}

/// Paints one whole cell a single colour.
fn fill_cell(image: &mut RgbImage, x0: u32, y0: u32, cell_px: u32, colour: Rgb<u8>) {
    for py in 0..cell_px {
        for px in 0..cell_px {
            image.put_pixel(x0 + px, y0 + py, colour);
        }
    }
}

fn body_bits(mode: AlphabetMode) -> Result<u32, String> {
    match mode {
        AlphabetMode::Dense64 => Ok(DENSE_BITS),
    }
}

/// Header code for a mode.
fn mode_code(mode: AlphabetMode) -> Result<u8, String> {
    match mode {
        AlphabetMode::Dense64 => Ok(MODE_DENSE64),
    }
}

fn body_bits_for_code(code: u8) -> Result<u32, String> {
    match code {
        MODE_DENSE64 => Ok(DENSE_BITS),
        MODE_RETIRED_DENSE_PLUS_128 => Err(
            "this tile uses the retired DensePlus128 alphabet, which is no longer read".to_string(),
        ),
        other => Err(format!("unknown tile mode {other}")),
    }
}

/// Pixel-centre coordinate of pixel `index` in [-1, 1].
fn sample(index: u32, cell_px: u32) -> f64 {
    (f64::from(index) + 0.5) / f64::from(cell_px) * 2.0 - 1.0
}

/// For each shape, whether each pixel of a cell lies inside it, as zero-mean
/// values of unit length. Indexed by `py * cell_px + px`, the same order
/// `read_cell` uses.
fn shape_templates(cell_px: u32, shapes: &[Shape]) -> Vec<Vec<f64>> {
    let pixels = cell_px * cell_px;
    shapes
        .iter()
        .map(|shape| {
            let outline: Vec<f64> = (0..pixels)
                .map(|i| {
                    let inside =
                        shape.contains(sample(i % cell_px, cell_px), sample(i / cell_px, cell_px));
                    if inside {
                        1.0
                    } else {
                        0.0
                    }
                })
                .collect();
            centred_unit(&outline)
        })
        .collect()
}

/// `values` with their mean removed, scaled to unit length. Correlating two
/// such vectors compares their shapes regardless of brightness and contrast.
fn centred_unit(values: &[f64]) -> Vec<f64> {
    let mean = values.iter().sum::<f64>() / values.len() as f64;
    let centred: Vec<f64> = values.iter().map(|v| v - mean).collect();
    let length = centred.iter().map(|v| v * v).sum::<f64>().sqrt().max(1e-9);
    centred.iter().map(|v| v / length).collect()
}

/// One data cell as the camera shows it: its shape, how far that shape stood
/// above the runner-up, and the direction of its ink (`None` for a blank cell).
#[derive(Clone, Copy)]
struct CellReading {
    shape: u8,
    shape_margin: f64,
    ink: Option<[f64; 3]>,
}

/// Reads one cell: the shape whose outline correlates best with the cell's
/// darkness, and the direction of the mean of its ink.
/// The darkest pixel of `cell`, as summed distance from white (out of 765).
fn cell_peak(image: &RgbImage, cell: usize, geometry: Geometry) -> u32 {
    let cell_px = geometry.cell_px;
    let (x0, y0) = cell_origin(cell, geometry);
    (0..cell_px * cell_px)
        .map(|i| {
            let [r, g, b] = image.get_pixel(x0 + i % cell_px, y0 + i / cell_px).0;
            765 - (u32::from(r) + u32::from(g) + u32::from(b))
        })
        .max()
        .unwrap_or(0)
}

fn read_cell(
    image: &RgbImage,
    cell: usize,
    geometry: Geometry,
    templates: &[Vec<f64>],
    peak: u32,
    ink_threshold: u32,
) -> CellReading {
    let cell_px = geometry.cell_px;
    let (x0, y0) = cell_origin(cell, geometry);
    let darkness = |px: u32, py: u32| {
        let [r, g, b] = image.get_pixel(x0 + px, y0 + py).0;
        765 - (u32::from(r) + u32::from(g) + u32::from(b))
    };
    // A blurred edge is judged at the midpoint between white and the cell's
    // strongest ink, where the true edge lies. A cell with no strong ink is blank.
    let level = if peak > ink_threshold {
        peak / 2
    } else {
        u32::MAX
    };

    // Ink measured as its distance from white, per channel.
    let mut away_sum = [0u64; 3];
    let mut ink_count = 0u64;

    for py in 0..cell_px {
        for px in 0..cell_px {
            let [r, g, b] = image.get_pixel(x0 + px, y0 + py).0;
            let ink = darkness(px, py) > level;
            if ink {
                away_sum[0] += u64::from(255 - r);
                away_sum[1] += u64::from(255 - g);
                away_sum[2] += u64::from(255 - b);
                ink_count += 1;
            }
        }
    }

    // Correlating with the whole darkness profile, not a thresholded ink mask,
    // keeps a faint notch in a star or a hexagon, which the mask would blur
    // into a square.
    let profile = centred_unit(
        &(0..cell_px * cell_px)
            .map(|i| f64::from(darkness(i % cell_px, i / cell_px)))
            .collect::<Vec<f64>>(),
    );
    let mut shape = 0;
    let mut best_score = f64::MIN;
    let mut runner_up = f64::MIN;
    for (index, template) in templates.iter().enumerate() {
        let score: f64 = template.iter().zip(&profile).map(|(t, d)| t * d).sum();
        if score > best_score {
            runner_up = best_score;
            best_score = score;
            shape = index;
        } else if score > runner_up {
            runner_up = score;
        }
    }
    let ink =
        (ink_count > 0).then(|| direction(away_sum.map(|total| total as f64 / ink_count as f64)));
    CellReading {
        shape: shape as u8,
        shape_margin: best_score - runner_up,
        ink,
    }
}

/// Scales `v` so its largest channel is 1. Ink of one hue then has one
/// direction whatever its brightness, and anti-aliased or washed-out ink
/// keeps the hue of the colour it is a mix of.
fn direction(v: [f64; 3]) -> [f64; 3] {
    let largest = v.iter().copied().fold(f64::MIN, f64::max).max(1e-9);
    v.map(|c| c / largest)
}

/// Passes of the per-frame colour calibration, and the fewest cells a colour
/// needs before its centre moves.
const CALIBRATION_PASSES: usize = 5;
const MIN_CALIBRATION_CELLS: usize = 8;

/// Smallest distance between two calibrated colour directions (each of unit
/// length). Closer centres mean the photo merged two inks.
const MIN_CENTRE_SEPARATION: f64 = 0.12;

/// The direction of each palette colour as this camera shows it. Starts from
/// the palette and moves each centre to the mean of the cells that read as it
/// (k-means). A camera shifts hues in ways a fixed table cannot follow, but the
/// cells of the tile itself show how each colour looks in this photo.
fn calibrate(inks: &[[f64; 3]]) -> [[f64; 3]; PALETTE.len()] {
    let palette = palette_centres();
    let mut centres = palette;
    for _ in 0..CALIBRATION_PASSES {
        let mut sums = [[0f64; 3]; PALETTE.len()];
        let mut counts = [0usize; PALETTE.len()];
        for &ink in inks {
            let (index, _) = nearest(ink, &centres);
            for (sum, value) in sums[index].iter_mut().zip(ink) {
                *sum += value;
            }
            counts[index] += 1;
        }
        for index in 0..PALETTE.len() {
            if counts[index] >= MIN_CALIBRATION_CELLS {
                let count = counts[index] as f64;
                centres[index] = direction(sums[index].map(|sum| sum / count));
            }
        }
    }
    // Centres that have collapsed onto one another do not describe this photo's
    // inks, so the palette's own centres are used instead of a merged colour.
    let separated = (0..PALETTE.len()).all(|i| {
        (i + 1..PALETTE.len()).all(|j| {
            let gap: f64 = (0..3)
                .map(|c| (centres[i][c] - centres[j][c]).powi(2))
                .sum();
            gap.sqrt() >= MIN_CENTRE_SEPARATION
        })
    });
    if separated {
        centres
    } else {
        palette
    }
}

/// The palette's colours as ink directions, before any calibration.
fn palette_centres() -> [[f64; 3]; PALETTE.len()] {
    PALETTE.map(|colour| direction(colour.map(|c| f64::from(255 - c))))
}

/// Index of the centre nearest `ink`, and how much nearer it is than the
/// runner-up, as a difference of squared distances. Small means unsure.
fn nearest(ink: [f64; 3], centres: &[[f64; 3]]) -> (usize, f64) {
    let mut best = 0;
    let mut best_distance = f64::MAX;
    let mut runner_up = f64::MAX;
    for (index, centre) in centres.iter().enumerate() {
        let distance: f64 = (0..3).map(|c| (ink[c] - centre[c]).powi(2)).sum();
        if distance < best_distance {
            runner_up = best_distance;
            best = index;
            best_distance = distance;
        } else if distance < runner_up {
            runner_up = distance;
        }
    }
    (best, runner_up - best_distance)
}

/// The symbol (colour << 4 | shape) of a reading given the colour centres, and
/// how sure the reader is of it: the smaller of the shape's and the colour's margin.
fn read_symbol(reading: CellReading, centres: &[[f64; 3]]) -> (u8, f64) {
    let (colour, colour_margin) = match reading.ink {
        Some(ink) => {
            let (index, margin) = nearest(ink, centres);
            (index as u8, margin)
        }
        // A cell with no ink has no colour to read. It is unsure, so the
        // error correction treats it as an erasure rather than trusting it.
        None => (0, 0.0),
    };
    (
        (colour << 4) | reading.shape,
        reading.shape_margin.min(colour_margin),
    )
}

/// The ink directions of the readings that have ink.
fn inks(readings: &[CellReading]) -> Vec<[f64; 3]> {
    readings.iter().filter_map(|reading| reading.ink).collect()
}

/// How certain each byte of a packed stream is: the least certain of the
/// symbols holding one of its bits. `margins[k]` belongs to symbol `k`, which
/// holds `bits` bits.
fn byte_certainty(margins: &[f64], bits: u32, byte_count: usize) -> Vec<f64> {
    let mut certainty = vec![f64::MAX; byte_count];
    for (index, &margin) in margins.iter().enumerate() {
        let first_bit = index * bits as usize;
        let last_bit = first_bit + bits as usize - 1;
        for byte in first_bit / 8..=last_bit / 8 {
            if let Some(slot) = certainty.get_mut(byte) {
                *slot = slot.min(margin);
            }
        }
    }
    certainty
}

/// Decodes one Reed–Solomon codeword. A codeword damaged beyond its check bytes
/// is retried with its least certain bytes as erasures, which the check bytes
/// repair at half the cost of unknown errors. The tile's SHA-256 still judges
/// the payload, so a wrong guess cannot pass.
fn decode_block(block: &[u8], parity: usize, certainty: &[f64]) -> Result<Vec<u8>, String> {
    let mut result = rs::decode(block, parity);
    if result.is_ok() {
        return result;
    }
    let mut order: Vec<usize> = (0..block.len()).collect();
    order.sort_by(|&a, &b| certainty[a].total_cmp(&certainty[b]));
    // At most half the check bytes are erasures. With all of them, the erased
    // bytes are recomputed from the rest and nothing is checked, so an unflagged
    // error would pass silently.
    for erased in [parity / 8, parity / 4, 3 * parity / 8, parity / 2] {
        result = rs::decode_with_erasures(block, parity, &order[..erased]);
        if result.is_ok() {
            break;
        }
    }
    result
}

/// Interleaves equal-length codewords byte by byte: byte `j` of codeword `i`
/// goes to stream position `j * codewords + i`. A run of adjacent bad bytes in
/// the stream then falls across different codewords.
fn interleave<T: Copy>(codewords: &[Vec<T>]) -> Vec<T> {
    let length = codewords.first().map_or(0, Vec::len);
    (0..length)
        .flat_map(|j| codewords.iter().map(move |word| word[j]))
        .collect()
}

/// Splits an interleaved stream back into `codewords` codewords.
fn deinterleave<T: Copy>(stream: &[T], codewords: usize) -> Vec<Vec<T>> {
    if codewords == 0 {
        return Vec::new();
    }
    let length = stream.len() / codewords;
    (0..codewords)
        .map(|i| (0..length).map(|j| stream[j * codewords + i]).collect())
        .collect()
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
    /// The alphabets the test tiles are written in. Only Dense64 remains.
    const MODES: [AlphabetMode; 1] = [AlphabetMode::Dense64];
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

    /// Each shape's outline as a yes/no mask over the cell.
    fn masks(cell_px: u32, shapes: &[Shape]) -> Vec<Vec<bool>> {
        shapes
            .iter()
            .map(|shape| {
                (0..cell_px * cell_px)
                    .map(|i| {
                        shape.contains(sample(i % cell_px, cell_px), sample(i / cell_px, cell_px))
                    })
                    .collect()
            })
            .collect()
    }

    /// Version 1 encoder, kept only so the tests can check that version 1 tiles
    /// still decode.
    fn encode_version_1(payload: &[u8], mode: AlphabetMode, geometry: Geometry) -> RgbImage {
        let bits = body_bits(mode).unwrap() as usize;
        let data_per_block = BLOCK_BYTES - V1_BODY_PARITY;
        let blocks = (geometry.cells() - RESERVED_CELLS - V1_HEADER_CELLS) * bits / 8 / BLOCK_BYTES;
        let mut header = Vec::new();
        header.extend_from_slice(&V1_MAGIC);
        header.push(mode_code(mode).unwrap());
        header.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        header.extend_from_slice(&hash::sha256(payload));
        let mut data = payload.to_vec();
        data.resize(blocks * data_per_block, 0);
        let body: Vec<u8> = data
            .chunks(data_per_block)
            .flat_map(|block| rs::encode(block, V1_BODY_PARITY))
            .collect();
        render(
            &rs::encode(&header, HEADER_PARITY),
            0,
            0,
            &body,
            mode,
            geometry,
            &SHAPES_V1,
        )
        .unwrap()
    }

    #[test]
    fn shapes_are_pairwise_distinct_at_tile_resolution() {
        // The diamond differs from the plus and the hexagon by 12 of 144 pixels
        // at 12 px cells (8.3%). Those pairs are measured on real captures at
        // 0.9% and 4.0% confusion, so the guard is 8%, not 10%.
        let templates = masks(12, &SHAPES);
        let pixels = 12 * 12;
        let mut too_close = Vec::new();
        for a in 0..SHAPE_COUNT {
            for b in a + 1..SHAPE_COUNT {
                let differ = mismatches(&templates[a], &templates[b]);
                if differ < pixels * 2 / 25 {
                    too_close.push(format!("{:?}/{:?}={differ}", SHAPES[a], SHAPES[b]));
                }
            }
        }
        assert!(
            too_close.is_empty(),
            "shape pairs under 8% apart: {too_close:?}"
        );
    }

    #[test]
    fn version_2_drops_the_star_for_a_diamond() {
        assert!(SHAPES.contains(&Shape::Diamond));
        assert!(!SHAPES.contains(&Shape::Star));
        assert!(SHAPES_V1.contains(&Shape::Star));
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
        let capacity = payload_capacity(AlphabetMode::Dense64, SMALL).unwrap();
        let data = payload(capacity);
        let image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn no_palette_colour_is_a_blend_of_two_others() {
        // A blend sits near the midpoint of two other colours. Each colour must
        // stay well away from every such midpoint and from every other colour.
        assert_eq!(PALETTE.len(), 4);
        let distance =
            |a: [f64; 3], b: [f64; 3]| (0..3).map(|c| (a[c] - b[c]).powi(2)).sum::<f64>().sqrt();
        let as_f64 = |c: [u8; 3]| c.map(f64::from);
        for (i, &colour) in PALETTE.iter().enumerate() {
            let c = as_f64(colour);
            for (j, &a) in PALETTE.iter().enumerate() {
                if j == i {
                    continue;
                }
                assert!(
                    distance(c, as_f64(a)) >= 150.0,
                    "{colour:?} is too close to {a:?}"
                );
                for (k, &b) in PALETTE.iter().enumerate() {
                    if k == i || k == j {
                        continue;
                    }
                    let midpoint = [0, 1, 2].map(|ch| (f64::from(a[ch]) + f64::from(b[ch])) / 2.0);
                    assert!(
                        distance(c, midpoint) >= 60.0,
                        "{colour:?} is a blend of {a:?} and {b:?}"
                    );
                }
            }
        }
    }

    #[test]
    fn a_tile_in_the_retired_dense_plus_mode_is_refused() {
        let mut header = Vec::new();
        header.extend_from_slice(&MAGIC_PREFIX);
        header.push(VERSION_3);
        header.push(MODE_RETIRED_DENSE_PLUS_128);
        header.push(32);
        header.extend_from_slice(&0u32.to_le_bytes());
        header.extend_from_slice(&hash::sha256(&[]));
        let body = interleave(&vec![rs::encode(&[0u8; 223], 32); 4]);
        let image = render(
            &rs::encode(&header, V3_HEADER_PARITY),
            header_start(SMALL),
            v3_slack_cells(SMALL),
            &body,
            AlphabetMode::Dense64,
            SMALL,
            &SHAPES,
        )
        .unwrap();
        let error = decode_tile(&image, SMALL).unwrap_err();
        assert!(error.contains("retired"), "{error}");
    }

    #[test]
    fn version_3_round_trips_at_several_check_byte_counts() {
        for parity in [2usize, 32, 96, 200, 254] {
            for mode in MODES {
                let capacity = body_blocks(mode, SMALL).unwrap() * (BLOCK_BYTES - parity);
                let data = payload(capacity);
                let image = encode_tile_with_parity(&data, mode, SMALL, parity).unwrap();
                assert_eq!(
                    decode_tile(&image, SMALL).unwrap(),
                    data,
                    "parity {parity} {mode:?}"
                );
            }
        }
    }

    #[test]
    fn body_check_byte_counts_that_cannot_work_are_refused() {
        for parity in [0usize, 1, 33, 256] {
            assert!(
                encode_tile_with_parity(&payload(4), AlphabetMode::Dense64, SMALL, parity).is_err(),
                "parity {parity}"
            );
        }
    }

    #[test]
    fn version_1_tiles_still_decode() {
        for mode in MODES {
            let data = payload(200);
            let image = encode_version_1(&data, mode, SMALL);
            assert_eq!(decode_tile(&image, SMALL).unwrap(), data, "{mode:?}");
        }
    }

    #[test]
    fn a_tile_of_an_unknown_version_is_refused() {
        let mut header = Vec::new();
        header.extend_from_slice(&MAGIC_PREFIX);
        header.push(4);
        header.push(MODE_DENSE64);
        header.push(32);
        header.extend_from_slice(&0u32.to_le_bytes());
        header.extend_from_slice(&hash::sha256(&[]));
        let body = interleave(&vec![rs::encode(&[0u8; 223], 32); 4]);
        let image = render(
            &rs::encode(&header, V3_HEADER_PARITY),
            header_start(SMALL),
            v3_slack_cells(SMALL),
            &body,
            AlphabetMode::Dense64,
            SMALL,
            &SHAPES,
        )
        .unwrap();
        let error = decode_tile(&image, SMALL).unwrap_err();
        assert!(error.contains("version 4"), "{error}");
    }

    #[test]
    fn decoding_survives_gain_loss_and_noise() {
        let data = payload(200);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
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
    fn oversized_payload_is_refused() {
        let capacity = payload_capacity(AlphabetMode::Dense64, SMALL).unwrap();
        assert!(encode_tile(&payload(capacity + 1), AlphabetMode::Dense64, SMALL).is_err());
    }

    #[test]
    fn a_damaged_cell_is_repaired() {
        let data = payload(300);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        // Counted from the first body cell, past the unused cells.
        damage_data_cell(&mut image, v3_slack_cells(SMALL) + 20);
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn a_run_of_bad_cells_is_spread_across_codewords() {
        let data = payload(800);
        let mut image = encode_tile_with_parity(&data, AlphabetMode::Dense64, SMALL, 32).unwrap();
        let unused = v3_slack_cells(SMALL);
        for index in unused + 100..unused + 140 {
            damage_data_cell(&mut image, index);
        }
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn a_run_of_bad_header_cells_is_repaired() {
        // Fourteen cells are 84 bits, which spans at most 13 of the header's bytes.
        // The header's 32 check bytes repair up to 16.
        let data = payload(300);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        let start = header_start(SMALL);
        for index in start + 10..start + 24 {
            damage_data_cell(&mut image, index);
        }
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn a_version_2_tile_is_refused() {
        // A version 2 header as the previous layout wrote it: at the start of the tile,
        // with 16 check bytes.
        let mut header = Vec::new();
        header.extend_from_slice(&MAGIC_PREFIX);
        header.push(2);
        header.push(MODE_DENSE64);
        header.push(32);
        header.extend_from_slice(&0u32.to_le_bytes());
        header.extend_from_slice(&hash::sha256(&[]));
        let body = interleave(&vec![rs::encode(&[0u8; 223], 32); 4]);
        let image = render(
            &rs::encode(&header, HEADER_PARITY),
            0,
            0,
            &body,
            AlphabetMode::Dense64,
            SMALL,
            &SHAPES,
        )
        .unwrap();
        assert!(decode_tile(&image, SMALL).is_err());
    }

    #[test]
    fn the_header_starts_in_the_centre_row() {
        let first = data_cells(SMALL).nth(header_start(SMALL)).unwrap();
        assert_eq!(first / SMALL.cols, SMALL.rows / 2);
        assert_eq!(first % SMALL.cols, 0);
    }

    #[test]
    fn the_unused_cells_are_in_the_top_rows_and_their_content_is_ignored() {
        let unused = v3_slack_cells(SMALL);
        assert!(unused > 0 && unused < V3_BLOCK_CELLS, "{unused}");
        let last = data_cells(SMALL).nth(unused - 1).unwrap();
        assert!(
            last / SMALL.cols < SMALL.rows / 4,
            "row {}",
            last / SMALL.cols
        );
        let data = payload(300);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        for index in 0..unused {
            damage_data_cell(&mut image, index);
        }
        assert_eq!(decode_tile(&image, SMALL).unwrap(), data);
    }

    #[test]
    fn heavy_damage_fails_the_tile() {
        let data = payload(300);
        let mut image = encode_tile(&data, AlphabetMode::Dense64, SMALL).unwrap();
        let unused = v3_slack_cells(SMALL);
        for index in unused + 20..unused + 220 {
            damage_data_cell(&mut image, index);
        }
        assert!(decode_tile(&image, SMALL).is_err());
    }

    /// Paints data cell number `index`, counting from the first, white and then
    /// with a different glyph.
    fn damage_data_cell(image: &mut RgbImage, index: usize) {
        let cell = data_cells(SMALL).nth(index).unwrap();
        let (x0, y0) = cell_origin(cell, SMALL);
        fill_cell(image, x0, y0, SMALL.cell_px, Rgb([255, 255, 255]));
        draw_glyph(image, x0, y0, 0x3F, SMALL.cell_px);
    }

    /// A reader that returns the true symbol of every cell, looked up by the
    /// cell's exact patch. Patches of different symbols differ, so the lookup is exact.
    fn oracle_for(image: &RgbImage, geometry: Geometry) -> std::collections::HashMap<Vec<u32>, u8> {
        let cells: Vec<usize> = data_cells(geometry).collect();
        let (truth, _) = read_symbols_deterministic(image, geometry);
        let mut known = std::collections::HashMap::new();
        let mut patch = [0f32; PATCH_LEN];
        for (&cell, &symbol) in cells.iter().zip(&truth) {
            cell_patch(image, cell, geometry, &mut patch);
            known.insert(patch.iter().map(|v| v.to_bits()).collect(), symbol);
        }
        known
    }

    #[test]
    fn classified_read_with_the_true_symbols_decodes_the_tile() {
        let data = payload(1000);
        let image = encode_tile(&data, AlphabetMode::Dense64, Geometry::DEFAULT).unwrap();
        let known = oracle_for(&image, Geometry::DEFAULT);
        let oracle = |patch: &[f32]| {
            let key: Vec<u32> = patch.iter().map(|v| v.to_bits()).collect();
            known.get(&key).map(|&symbol| (symbol, 1.0))
        };
        assert_eq!(
            decode_tile_classified(&image, Geometry::DEFAULT, &oracle).unwrap(),
            data
        );
    }

    #[test]
    fn classified_read_fails_when_the_reader_refuses_a_cell() {
        let data = payload(1000);
        let image = encode_tile(&data, AlphabetMode::Dense64, Geometry::DEFAULT).unwrap();
        let refuse = |_: &[f32]| -> Option<(u8, f64)> { None };
        assert!(decode_tile_classified(&image, Geometry::DEFAULT, &refuse).is_err());
    }

    #[test]
    fn classified_read_refuses_a_blank_image_without_reading_the_body() {
        let blank = RgbImage::from_pixel(1024, 1024, Rgb([255, 255, 255]));
        let constant = |_: &[f32]| Some((0u8, 1.0f64));
        let error = decode_tile_classified(&blank, Geometry::DEFAULT, &constant).unwrap_err();
        assert_eq!(error, "not a CGG tile");
    }

    #[test]
    fn every_symbol_reads_back_as_itself() {
        let geometry = Geometry {
            cols: 1,
            rows: 1,
            cell_px: 12,
        };
        let templates = shape_templates(12, &SHAPES);
        // One cell cannot calibrate the colours, so the palette's own centres apply.
        let centres = calibrate(&[]);
        for symbol in 0..=63u8 {
            let mut image = RgbImage::from_pixel(12, 12, Rgb([255, 255, 255]));
            draw_glyph(&mut image, 0, 0, symbol, 12);
            let peak = cell_peak(&image, 0, geometry);
            let reading = read_cell(&image, 0, geometry, &templates, peak, INK_THRESHOLD);
            assert_eq!(read_symbol(reading, &centres).0, symbol, "symbol {symbol}");
        }
    }

    #[test]
    fn glyph_sheet_has_one_cell_per_shape_and_colour() {
        assert_eq!(glyph_sheet(12).dimensions(), (4 * 14 + 2, 16 * 14 + 2));
        assert!(glyph_sheet_png(2).is_err());
    }

    #[test]
    fn png_round_trips_in_both_modes_and_rejects_non_images() {
        for mode in MODES {
            let data = payload(500);
            let png = encode_png(&data, mode).unwrap();
            assert_eq!(decode_png(&png).unwrap(), data, "{mode:?}");
        }
        assert!(decode_png(b"not an image").is_err());
    }

    #[test]
    fn corner_fiducials_are_solid_black_and_hold_no_data() {
        let image = encode_tile(&payload(300), AlphabetMode::Dense64, SMALL).unwrap();
        for cell in 0..SMALL.cells() {
            if is_fiducial(cell, SMALL) {
                let (x0, y0) = cell_origin(cell, SMALL);
                assert_eq!(image.get_pixel(x0, y0), &Rgb([0, 0, 0]), "fiducial {cell}");
            }
        }
        assert_eq!(data_cells(SMALL).count(), SMALL.cells() - RESERVED_CELLS);
    }

    #[test]
    fn foreign_and_mis_sized_images_are_refused() {
        let blank = RgbImage::from_pixel(480, 480, Rgb([255, 255, 255]));
        assert!(decode_tile(&blank, SMALL).is_err());
        let wrong_size = RgbImage::from_pixel(100, 100, Rgb([255, 255, 255]));
        assert!(decode_tile(&wrong_size, SMALL).unwrap_err().contains("px"));
    }

    #[test]
    fn interleaving_round_trips_and_spreads_neighbours() {
        let words = vec![vec![1u8, 2, 3], vec![4, 5, 6]];
        let stream = interleave(&words);
        assert_eq!(stream, vec![1, 4, 2, 5, 3, 6]);
        assert_eq!(deinterleave(&stream, 2), words);
    }
}
