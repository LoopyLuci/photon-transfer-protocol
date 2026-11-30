//! Reads a CGG tile out of a photograph of a screen.
//!
//! The four corner fiducials are the only solid dark squares near the corners
//! of a tile. Their centres give a homography from the ideal tile to the
//! photo. The photo is resampled into an ideal tile, which `cgg::decode_tile`
//! then reads, so the cell classifier never sees the camera's geometry.

use std::time::{Duration, Instant};

use image::{Rgb, RgbImage};

use crate::cgg::{self, CellReader, Geometry};
use crate::ml::cell_reader;
use crate::ml::classifier::SymbolClassifier;

/// Longest a single photo may take to search, across every stage. A frame that
/// is still unread after this is reported as unread, so the camera keeps moving.
const SEARCH_BUDGET: Duration = Duration::from_millis(3000);

/// Share of the search the classifier may use before the deterministic reader
/// takes over. A frame the classifier cannot read still leaves the fallback most of
/// the budget.
const CLASSIFIER_BUDGET: Duration = Duration::from_millis(2000);

/// Smallest fiducial area in photo pixels. Anything smaller is noise.
const MIN_AREA: usize = 9;

/// Fraction of a fiducial's bounding box that must be dark.
const MIN_FILL: f64 = 0.85;

/// The same fraction, for a fiducial the photo's edge cuts off. Its outline is
/// only partly seen, so the bar is lower.
const CUT_MIN_FILL: f64 = 0.7;

/// Accepted width-to-height range for a fiducial, allowing for perspective.
const ASPECT_RANGE: std::ops::RangeInclusive<f64> = 0.7..=1.43;

/// Reads the tile in `photo`. The tile may be rotated by a multiple of 90
/// degrees and may be seen at an angle. It must not be mirrored, which a
/// camera pointed at a screen never does.
pub fn decode_photo(photo: &RgbImage) -> Result<Vec<u8>, String> {
    decode_photo_with(photo, Geometry::DEFAULT)
}

/// As `decode_photo`, for a tile of the given `geometry`. Runs the deterministic
/// reader only; see [`decode_photo_primary`] for the classifier-first search.
pub fn decode_photo_with(photo: &RgbImage, geometry: Geometry) -> Result<Vec<u8>, String> {
    search(photo, geometry, None, Instant::now() + SEARCH_BUDGET)
}

/// Which reader read a photo.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reader {
    /// The M5 classifier read every cell.
    Classifier,
    /// The classifier did not read the photo, and the deterministic reader did.
    Deterministic,
}

/// Reads the tile in `photo` with the M5 classifier first. When the classifier does
/// not read it, the deterministic reader runs as the fallback, so a photo that the
/// deterministic reader reads is still read. Without a classifier only the
/// deterministic reader runs.
pub fn decode_photo_primary(
    photo: &RgbImage,
    geometry: Geometry,
    classifier: Option<&SymbolClassifier>,
) -> Result<(Vec<u8>, Reader), String> {
    let started = Instant::now();
    if let Some(classifier) = classifier {
        let read = |patch: &[f32]| cell_reader::read_cell(classifier, patch);
        let reader: &CellReader<'_> = &read;
        if let Ok(data) = search(photo, geometry, Some(reader), started + CLASSIFIER_BUDGET) {
            return Ok((data, Reader::Classifier));
        }
    }
    search(photo, geometry, None, started + SEARCH_BUDGET).map(|data| (data, Reader::Deterministic))
}

/// Runs the stages in turn, reading each with `read` (or the deterministic reader
/// when `read` is `None`), until one reads the tile or `deadline` passes.
fn search(
    photo: &RgbImage,
    geometry: Geometry,
    read: Option<&CellReader<'_>>,
    deadline: Instant,
) -> Result<Vec<u8>, String> {
    let light = assess_light(photo);
    let mut errors = Vec::new();
    for stage in ordered_stages(light) {
        if Instant::now() > deadline {
            errors.push("the time budget ran out before the tile was found".to_string());
            break;
        }
        match decode_stage(photo, geometry, stage, read) {
            Ok(data) => return Ok(data),
            Err(error) => errors.push(error),
        }
    }
    Err(most_specific(&errors))
}

/// One pass over the photo with one set of choices from `stage`.
fn decode_stage(
    photo: &RgbImage,
    geometry: Geometry,
    stage: Stage,
    read: Option<&CellReader<'_>>,
) -> Result<Vec<u8>, String> {
    // Levels are set on the whole photo first, so the fiducial threshold, which
    // follows the photo's brightness, works on the same scale as the cells.
    let photo = &set_levels(photo, stage.levels);
    let found = find_fiducials(photo, stage.dark_scale, stage.erode)?;

    // The four orientations are independent, and resampling each one dominates
    // the cost, so they run in parallel. Results are read in turn order, so the
    // answer is the same as a sequential search.
    let attempts: Vec<Option<Result<Vec<u8>, String>>> = std::thread::scope(|scope| {
        let workers: Vec<_> = (0..4)
            .map(|turn| {
                scope.spawn(move || decode_turn(photo, found, geometry, turn, stage.sharpen, read))
            })
            .collect();
        workers
            .into_iter()
            .map(|worker| {
                worker
                    .join()
                    .unwrap_or(Some(Err("decoder thread failed".to_string())))
            })
            .collect()
    });

    // A wrong orientation fails with "not a CGG tile", which says nothing about
    // the right one, so keep the most specific error any orientation gave.
    let mut best_error: Option<String> = None;
    for attempt in attempts.into_iter().flatten() {
        match attempt {
            Ok(data) => return Ok(data),
            Err(error) => {
                if error != "not a CGG tile" || best_error.is_none() {
                    best_error = Some(error);
                }
            }
        }
    }
    Err(best_error.unwrap_or_else(|| "no tile could be registered in the photo".to_string()))
}

/// For calibration tools: the photo resampled to the ideal tile for one
/// orientation, with levels normalised. `None` when no tile is registered.
pub fn resampled_tile(photo: &RgbImage, geometry: Geometry, turn: usize) -> Option<RgbImage> {
    let photo = &set_levels(photo, Levels::Stretch);
    let found = find_fiducials(photo, 0.5, true).ok()?;
    let ideal = cgg::fiducial_centres(geometry);
    let size = geometry.cols as u32 * geometry.cell_px;
    let rotated: [(f64, f64); 4] = std::array::from_fn(|i| found[(i + turn) % 4]);
    let h = solve_homography(ideal, rotated)?;
    Some(resample(photo, &h, size, size))
}

/// Reads the tile with `turn` quarter-turns of the fiducials. Both arrays run
/// clockwise from the top left, so shifting `found` tries one of the four
/// orientations. `None` means no homography exists for that orientation.
fn decode_turn(
    photo: &RgbImage,
    found: [(f64, f64); 4],
    geometry: Geometry,
    turn: usize,
    sharpen: Sharpen,
    read: Option<&CellReader<'_>>,
) -> Option<Result<Vec<u8>, String>> {
    let ideal = cgg::fiducial_centres(geometry);
    let size = geometry.cols as u32 * geometry.cell_px;
    let rotated: [(f64, f64); 4] = std::array::from_fn(|i| found[(i + turn) % 4]);
    let h = solve_homography(ideal, rotated)?;
    let mut tile = resample(photo, &h, size, size);
    if let Some(sigma) = sharpen.sigma() {
        // A defocused photo blurs every cell edge. Unsharp masking restores
        // enough edge contrast for the shape reader on those tiles.
        tile = image::imageops::unsharpen(&tile, sigma, 0);
    }
    Some(match read {
        Some(read) => cgg::decode_tile_classified(&tile, geometry, read),
        None => cgg::decode_tile(&tile, geometry),
    })
}

/// A connected run of dark pixels, with the sums needed for its centre.
struct Blob {
    area: usize,
    min_x: usize,
    min_y: usize,
    max_x: usize,
    max_y: usize,
    sum_x: f64,
    sum_y: f64,
}

impl Blob {
    /// Centre in continuous photo coordinates, where pixel `i` spans [i, i + 1).
    fn centre(&self) -> (f64, f64) {
        (
            self.sum_x / self.area as f64 + 0.5,
            self.sum_y / self.area as f64 + 0.5,
        )
    }

    /// The centre of a fiducial that the photo's edge cuts off, from the part
    /// that is visible. The uncut side of the blob is the fiducial's full size, so
    /// the true centre lies that far in from the visible edge. `None` when the blob
    /// is not a solid square cut along one side.
    fn cut_fiducial_centre(&self, width: usize, height: usize) -> Option<(f64, f64)> {
        let cut_top = self.min_y == 0;
        let cut_bottom = self.max_y + 1 == height;
        let cut_left = self.min_x == 0;
        let cut_right = self.max_x + 1 == width;
        let full_width = self.max_x - self.min_x + 1;
        let full_height = self.max_y - self.min_y + 1;
        let fill = self.area as f64 / (full_width * full_height) as f64;
        if self.area < MIN_AREA || fill < CUT_MIN_FILL {
            return None;
        }
        let centre_x = (self.min_x + self.max_x + 1) as f64 / 2.0;
        let centre_y = (self.min_y + self.max_y + 1) as f64 / 2.0;
        if (cut_top ^ cut_bottom) && !(cut_left || cut_right) {
            let size = full_width as f64;
            let y = if cut_top {
                (self.max_y + 1) as f64 - size / 2.0
            } else {
                self.min_y as f64 + size / 2.0
            };
            Some((centre_x, y))
        } else if (cut_left ^ cut_right) && !(cut_top || cut_bottom) {
            let size = full_height as f64;
            let x = if cut_left {
                (self.max_x + 1) as f64 - size / 2.0
            } else {
                self.min_x as f64 + size / 2.0
            };
            Some((x, centre_y))
        } else {
            None
        }
    }

    fn is_fiducial_like(&self) -> bool {
        let width = self.max_x - self.min_x + 1;
        let height = self.max_y - self.min_y + 1;
        let aspect = width as f64 / height as f64;
        let fill = self.area as f64 / (width * height) as f64;
        self.area >= MIN_AREA && ASPECT_RANGE.contains(&aspect) && fill >= MIN_FILL
    }
}

/// Locates the fiducials as photo pixel centres, clockwise from the top left.
///
/// Fiducials sit at the extreme corners of the tile. Each corner is the
/// candidate furthest towards that corner, so dark glyphs inside the grid,
/// which lie further from the corners, never win.
fn find_fiducials(
    photo: &RgbImage,
    dark_scale: f64,
    erode_pass: bool,
) -> Result<[(f64, f64); 4], String> {
    let (width, height) = (photo.width() as usize, photo.height() as usize);
    let value: Vec<u8> = photo
        .pixels()
        .map(|pixel| pixel.0.into_iter().max().unwrap_or(0))
        .collect();
    let threshold = dark_threshold(&value, dark_scale);
    let dark: Vec<bool> = value.iter().map(|&v| v <= threshold).collect();
    let mut dark = if erode_pass {
        erode(&dark, width, height)
    } else {
        dark
    };

    let blobs = dark_blobs(&mut dark, width, height);
    let candidates: Vec<&Blob> = blobs
        .iter()
        .filter(|blob| blob.is_fiducial_like())
        .collect();
    // The four fiducials are the largest solid squares. Dark glyphs and specks
    // outside the tile are much smaller, so only candidates near the largest
    // size are kept. Perspective shrinks the far fiducials by the square of
    // their distance, so the bound is a quarter rather than a half.
    let largest = candidates.iter().map(|blob| blob.area).max().unwrap_or(0);
    let mut centres: Vec<(f64, f64)> = candidates
        .iter()
        .filter(|blob| blob.area * 4 >= largest)
        .map(|blob| blob.centre())
        .collect();
    // A fiducial cut off by the photo's edge is not a fiducial-like blob, so it
    // is found from its visible part instead.
    centres.extend(
        blobs
            .iter()
            .filter(|blob| !blob.is_fiducial_like() && blob.area * 4 >= largest)
            .filter_map(|blob| blob.cut_fiducial_centre(width, height)),
    );
    if centres.len() < 4 {
        return Err(format!(
            "found {} fiducial candidates, need 4",
            centres.len()
        ));
    }

    let by = |score: fn((f64, f64)) -> f64| {
        move |a: &(f64, f64), b: &(f64, f64)| score(*a).total_cmp(&score(*b))
    };
    let sum = |(x, y): (f64, f64)| x + y;
    let difference = |(x, y): (f64, f64)| x - y;
    let top_left = centres
        .iter()
        .copied()
        .min_by(by(sum))
        .ok_or("no fiducials")?;
    let bottom_right = centres
        .iter()
        .copied()
        .max_by(by(sum))
        .ok_or("no fiducials")?;
    let top_right = centres
        .iter()
        .copied()
        .max_by(by(difference))
        .ok_or("no fiducials")?;
    let bottom_left = centres
        .iter()
        .copied()
        .min_by(by(difference))
        .ok_or("no fiducials")?;

    let corners = [top_left, top_right, bottom_right, bottom_left];
    for (i, a) in corners.iter().enumerate() {
        for b in &corners[i + 1..] {
            if (a.0 - b.0).abs() + (a.1 - b.1).abs() < 1.0 {
                return Err("fiducial candidates are not spread across the photo".to_string());
            }
        }
    }
    Ok(corners)
}

/// Keeps only dark pixels whose whole 3 × 3 neighbourhood is dark. Thin bridges
/// between a fiducial and a touching glyph fall away, while the solid
/// fiducial core survives. Pixels on the photo's border are kept as they are,
/// so a fiducial cut by the frame edge is not erased.
fn erode(dark: &[bool], width: usize, height: usize) -> Vec<bool> {
    let mut out = dark.to_vec();
    for y in 1..height.saturating_sub(1) {
        for x in 1..width.saturating_sub(1) {
            out[y * width + x] =
                (y - 1..=y + 1).all(|ny| (x - 1..=x + 1).all(|nx| dark[ny * width + nx]));
        }
    }
    out
}

/// Splits `dark` into 4-connected runs of set pixels. Each run is cleared as
/// it is visited, so `dark` is left empty.
fn dark_blobs(dark: &mut [bool], width: usize, height: usize) -> Vec<Blob> {
    let mut blobs = Vec::new();
    let mut stack = Vec::new();
    for start in 0..dark.len() {
        if !dark[start] {
            continue;
        }
        dark[start] = false;
        stack.push(start);
        let mut blob = Blob {
            area: 0,
            min_x: usize::MAX,
            min_y: usize::MAX,
            max_x: 0,
            max_y: 0,
            sum_x: 0.0,
            sum_y: 0.0,
        };
        while let Some(index) = stack.pop() {
            let (x, y) = (index % width, index / width);
            blob.area += 1;
            blob.sum_x += x as f64;
            blob.sum_y += y as f64;
            blob.min_x = blob.min_x.min(x);
            blob.min_y = blob.min_y.min(y);
            blob.max_x = blob.max_x.max(x);
            blob.max_y = blob.max_y.max(y);

            let mut visit = |next: usize| {
                if dark[next] {
                    dark[next] = false;
                    stack.push(next);
                }
            };
            if x > 0 {
                visit(index - 1);
            }
            if x + 1 < width {
                visit(index + 1);
            }
            if y > 0 {
                visit(index - width);
            }
            if y + 1 < height {
                visit(index + width);
            }
        }
        blobs.push(blob);
    }
    blobs
}

/// Threshold for "dark": `scale` times the 95th-percentile brightness of the photo.
///
/// The screen's white background sets the scale, so the threshold follows
/// exposure. Black fiducials stay below it, and the brightest channel of every
/// palette colour stays above it. Otsu's method and the histogram tails both
/// fail here, because the fiducials cover well under 1% of the photo. A stage
/// with a higher `scale` admits paler fiducial edges, for a blurred or dim photo.
fn dark_threshold(values: &[u8], scale: f64) -> u8 {
    let mut histogram = [0usize; 256];
    for &value in values {
        histogram[usize::from(value)] += 1;
    }
    let target = values.len() * 95 / 100;
    let mut seen = 0;
    let white = (0..256)
        .find(|&value| {
            seen += histogram[value];
            seen >= target
        })
        .unwrap_or(255);
    (white as f64 * scale).round().min(255.0) as u8
}

/// Solves for the homography that maps each `from` point onto its `to` point.
/// Returns the eight coefficients of `[h0 .. h7]`, with `h8` fixed at 1.
fn solve_homography(from: [(f64, f64); 4], to: [(f64, f64); 4]) -> Option<[f64; 8]> {
    let mut m = [[0f64; 9]; 8];
    for i in 0..4 {
        let (x, y) = from[i];
        let (u, v) = to[i];
        m[2 * i] = [x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u];
        m[2 * i + 1] = [0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v];
    }
    // Gauss-Jordan elimination with partial pivoting.
    for col in 0..8 {
        let pivot = (col..8).max_by(|&a, &b| m[a][col].abs().total_cmp(&m[b][col].abs()))?;
        if m[pivot][col].abs() < 1e-12 {
            return None;
        }
        m.swap(col, pivot);
        let pivot_row = m[col];
        for row in 0..8 {
            if row != col {
                let factor = m[row][col] / m[col][col];
                for (dst, &src) in m[row][col..].iter_mut().zip(&pivot_row[col..]) {
                    *dst -= factor * src;
                }
            }
        }
    }
    Some(std::array::from_fn(|i| m[i][8] / m[i][i]))
}

/// Applies a homography to one point.
fn apply(h: &[f64; 8], x: f64, y: f64) -> (f64, f64) {
    let w = h[6] * x + h[7] * y + 1.0;
    (
        (h[0] * x + h[1] * y + h[2]) / w,
        (h[3] * x + h[4] * y + h[5]) / w,
    )
}

/// Builds a `width` × `height` image by sampling `source` through `h`, which
/// maps output pixel coordinates to source coordinates.
fn resample(source: &RgbImage, h: &[f64; 8], width: u32, height: u32) -> RgbImage {
    let mut out = RgbImage::new(width, height);
    for y in 0..height {
        for x in 0..width {
            let (u, v) = apply(h, f64::from(x) + 0.5, f64::from(y) + 0.5);
            out.put_pixel(x, y, bilinear(source, u - 0.5, v - 0.5));
        }
    }
    out
}

/// How the photo's levels are set before the tile is searched for.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Levels {
    /// Each channel stretched so its darkest and brightest 1% span the full range.
    Stretch,
    /// Stretched, then with the shadows lifted by a gamma below one, for a dim photo.
    Lift,
    /// The photo as the camera gave it.
    Plain,
}

/// One set of choices for finding and sampling the tile. The decoder tries the
/// stages in turn, until one reads the tile.
#[derive(Clone, Copy, Debug)]
struct Stage {
    levels: Levels,
    /// Fraction of the photo's white below which a pixel counts as dark.
    dark_scale: f64,
    /// Whether dark pixels are eroded before the fiducials are looked for.
    erode: bool,
    /// How the resampled tile is sharpened before it is read.
    sharpen: Sharpen,
}

/// Unsharp masking strength for a defocused photo.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Sharpen {
    Off,
    /// Restores the edges of a slightly defocused cell.
    Mild,
    /// For a photo defocused enough that the mild pass leaves the header unread.
    Strong,
}

impl Sharpen {
    fn sigma(self) -> Option<f32> {
        match self {
            Sharpen::Off => None,
            Sharpen::Mild => Some(1.2),
            Sharpen::Strong => Some(2.2),
        }
    }
}

impl Stage {
    /// True when this stage addresses the photo's measured condition.
    fn suits(self, light: Light) -> bool {
        (light.dim && self.levels == Levels::Lift)
            || (light.glare && self.dark_scale >= 0.6)
            || (light.blurred && self.sharpen != Sharpen::Off)
    }
}

/// The photo's lighting and sharpness, measured before any stage runs. It only
/// sets the order of the stages: every stage still runs when the earlier ones fail.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
struct Light {
    /// Paper white is well short of full scale, so the room is dim.
    dim: bool,
    /// A large share of the photo is clipped to full scale.
    glare: bool,
    /// Neighbouring pixels differ little, so the photo is out of focus.
    blurred: bool,
    /// The measurements, for diagnosis.
    white: u8,
    clipped: f64,
    edge: f64,
}

/// The stages, default first. Each one changes a single choice from the default
/// or adds one, so a failure points at the choice that did not suit the photo.
const STAGES: [Stage; 11] = [
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.5,
        erode: true,
        sharpen: Sharpen::Off,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.7,
        erode: true,
        sharpen: Sharpen::Off,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.5,
        erode: true,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Lift,
        dark_scale: 0.5,
        erode: true,
        sharpen: Sharpen::Off,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.7,
        erode: true,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Lift,
        dark_scale: 0.6,
        erode: true,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.5,
        erode: false,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.35,
        erode: true,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Plain,
        dark_scale: 0.5,
        erode: true,
        sharpen: Sharpen::Off,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.85,
        erode: false,
        sharpen: Sharpen::Mild,
    },
    Stage {
        levels: Levels::Stretch,
        dark_scale: 0.6,
        erode: true,
        sharpen: Sharpen::Strong,
    },
];

/// The stages, with the ones that suit the photo's measured condition first.
/// The sort is stable, so with nothing to suit the default order is kept.
fn ordered_stages(light: Light) -> Vec<Stage> {
    let mut stages = STAGES.to_vec();
    stages.sort_by_key(|stage| !stage.suits(light));
    stages
}

/// Measures the photo's white, clipped share and edge sharpness from a sample of
/// its pixels. Cheap enough to run on every photo.
fn assess_light(photo: &RgbImage) -> Light {
    let (width, height) = (photo.width() as usize, photo.height() as usize);
    let max_channel = |x: usize, y: usize| {
        let pixel = photo.get_pixel(x as u32, y as u32).0;
        pixel.into_iter().max().unwrap_or(0)
    };
    let mut values: Vec<u8> = Vec::new();
    let mut clipped = 0usize;
    for y in (0..height).step_by(4) {
        for x in (0..width).step_by(4) {
            let value = max_channel(x, y);
            values.push(value);
            clipped += usize::from(value >= 250);
        }
    }
    if values.is_empty() {
        return Light::default();
    }
    values.sort_unstable();
    let white = values[values.len() * 95 / 100];

    let mut step_sum = 0u64;
    let mut steps = 0u64;
    for y in (0..height).step_by(4) {
        for x in (0..width.saturating_sub(1)).step_by(4) {
            step_sum += u64::from(max_channel(x, y).abs_diff(max_channel(x + 1, y)));
            steps += 1;
        }
    }
    let edge = step_sum as f64 / steps.max(1) as f64;
    let clipped = clipped as f64 / values.len() as f64;
    Light {
        dim: white < 170,
        glare: clipped > 0.12,
        blurred: edge < 4.0,
        white,
        clipped,
        edge,
    }
}

/// The error that says most about the photo. A tile whose header was read is
/// more informative than a photo where no tile was registered at all.
fn most_specific(errors: &[String]) -> String {
    fn rank(error: &str) -> u8 {
        if error.contains("damaged") {
            3
        } else if error.contains("not a CGG tile") {
            2
        } else if error.contains("fiducial") {
            1
        } else {
            0
        }
    }
    errors
        .iter()
        .max_by_key(|error| rank(error))
        .cloned()
        .unwrap_or_else(|| "no tile could be registered in the photo".to_string())
}

/// The photo with its levels set as `levels` says.
fn set_levels(photo: &RgbImage, levels: Levels) -> RgbImage {
    match levels {
        Levels::Plain => photo.clone(),
        Levels::Stretch => levelled(photo),
        Levels::Lift => {
            let mut out = levelled(photo);
            let lut: [u8; 256] =
                std::array::from_fn(|v| (255.0 * (v as f64 / 255.0).powf(0.6)).round() as u8);
            for pixel in out.pixels_mut() {
                for channel in pixel.0.iter_mut() {
                    *channel = lut[usize::from(*channel)];
                }
            }
            out
        }
    }
}

/// A copy of `photo` with its levels stretched by `normalise_levels`.
fn levelled(photo: &RgbImage) -> RgbImage {
    let mut out = photo.clone();
    normalise_levels(&mut out);
    out
}

/// Stretches each colour channel of `tile` so that its darkest 1% of pixels
/// map to 0 and its brightest 1% to 255. A photo of a screen can be washed out,
/// with paper white well short of 255 and ink well short of black. The cell
/// reader's ink threshold assumes the full range, so a low-contrast tile reads
/// as blank. Stretching the black point as well as the white fixes that case,
/// and a tile that already spans the range is left as it is.
fn normalise_levels(tile: &mut RgbImage) {
    let cut = u64::from(tile.width()) * u64::from(tile.height()) / 100;
    let mut histograms = [[0u64; 256]; 3];
    for pixel in tile.pixels() {
        for (channel, &value) in pixel.0.iter().enumerate() {
            histograms[channel][usize::from(value)] += 1;
        }
    }
    let luts: [[u8; 256]; 3] = std::array::from_fn(|channel| {
        let (low, high) = percentile_span(&histograms[channel], cut);
        if high <= low {
            return std::array::from_fn(|v| v as u8);
        }
        let gain = 255.0 / (high - low) as f64;
        std::array::from_fn(|v| ((v as f64 - low as f64) * gain).clamp(0.0, 255.0).round() as u8)
    });
    for pixel in tile.pixels_mut() {
        for (channel, value) in pixel.0.iter_mut().enumerate() {
            *value = luts[channel][usize::from(*value)];
        }
    }
}

/// The darkest and brightest levels of `histogram` once `cut` pixels have been
/// discarded from each end.
fn percentile_span(histogram: &[u64; 256], cut: u64) -> (usize, usize) {
    let mut low = 0;
    let mut seen = 0;
    while low < 255 && seen + histogram[low] <= cut {
        seen += histogram[low];
        low += 1;
    }
    let mut high = 255;
    let mut seen = 0;
    while high > low && seen + histogram[high] <= cut {
        seen += histogram[high];
        high -= 1;
    }
    (low, high)
}

/// Samples `image` at a fractional position, clamping at the edges.
fn bilinear(image: &RgbImage, x: f64, y: f64) -> Rgb<u8> {
    let (max_x, max_y) = (image.width() - 1, image.height() - 1);
    let x = x.clamp(0.0, f64::from(max_x));
    let y = y.clamp(0.0, f64::from(max_y));
    let (x0, y0) = (x.floor() as u32, y.floor() as u32);
    let (x1, y1) = ((x0 + 1).min(max_x), (y0 + 1).min(max_y));
    let (fx, fy) = (x - f64::from(x0), y - f64::from(y0));

    let top_left = image.get_pixel(x0, y0).0;
    let top_right = image.get_pixel(x1, y0).0;
    let bottom_left = image.get_pixel(x0, y1).0;
    let bottom_right = image.get_pixel(x1, y1).0;
    Rgb(std::array::from_fn(|channel| {
        let top = f64::from(top_left[channel]) * (1.0 - fx) + f64::from(top_right[channel]) * fx;
        let bottom =
            f64::from(bottom_left[channel]) * (1.0 - fx) + f64::from(bottom_right[channel]) * fx;
        (top * (1.0 - fy) + bottom * fy).round() as u8
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::imageops::{self, FilterType};

    /// Shows `tile` centred on a 1920 × 1080 white screen, `tile_px` across, then
    /// photographs the screen through `camera_quad`, a region of the screen seen
    /// as a 1024 px square.
    fn photograph(
        tile: &RgbImage,
        tile_px: u32,
        camera_quad: [(f64, f64); 4],
        blur_sigma: f32,
        brightness: f64,
    ) -> RgbImage {
        let mut screen = RgbImage::from_pixel(1920, 1080, Rgb([255, 255, 255]));
        let shown = imageops::resize(tile, tile_px, tile_px, FilterType::Triangle);
        let offset = (1920 - tile_px) as i64 / 2;
        let top = (1080 - tile_px) as i64 / 2;
        imageops::replace(&mut screen, &shown, offset, top);

        let camera_frame = [(0.0, 0.0), (1024.0, 0.0), (1024.0, 1024.0), (0.0, 1024.0)];
        let h = solve_homography(camera_frame, camera_quad).expect("camera quad is valid");
        let mut photo = resample(&screen, &h, 1024, 1024);
        if blur_sigma > 0.0 {
            photo = imageops::blur(&photo, blur_sigma);
        }

        let mut state = 0x9E37_79B9u32;
        for pixel in photo.pixels_mut() {
            for channel in pixel.0.iter_mut() {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let noise = f64::from((state >> 24) % 25) - 12.0;
                let value = f64::from(*channel) * brightness + noise;
                *channel = value.clamp(0.0, 255.0).round() as u8;
            }
        }
        photo
    }

    /// Fills a whole tile, so every body block carries glyphs.
    fn payload() -> Vec<u8> {
        let capacity =
            cgg::payload_capacity(crate::codec::AlphabetMode::Dense64, Geometry::DEFAULT).unwrap();
        let mut state = 0x2545_F491u32;
        (0..capacity)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (state >> 24) as u8
            })
            .collect()
    }

    fn tile(payload: &[u8]) -> RgbImage {
        cgg::encode_tile(
            payload,
            crate::codec::AlphabetMode::Dense64,
            Geometry::DEFAULT,
        )
        .unwrap()
    }

    /// The 900 px tile sits at (510, 90) on the screen. The camera sees a 970 px
    /// square around it, so the tile fills most of the frame. Cells then span
    /// about 15 px, which is what a camera at arm's length sees of a tile shown
    /// on a monitor.
    const FRONTAL: [(f64, f64); 4] = [
        (475.0, 55.0),
        (1445.0, 55.0),
        (1445.0, 1025.0),
        (475.0, 1025.0),
    ];

    #[test]
    fn reads_a_frontal_photo() {
        let data = payload();
        let photo = photograph(&tile(&data), 900, FRONTAL, 0.0, 1.0);
        assert_eq!(decode_photo(&photo).unwrap(), data);
    }

    #[test]
    fn reads_an_angled_blurred_noisy_photo() {
        let data = payload();
        let angled = [
            (480.0, 60.0),
            (1440.0, 35.0),
            (1465.0, 1015.0),
            (465.0, 1040.0),
        ];
        let photo = photograph(&tile(&data), 900, angled, 0.7, 0.85);
        assert_eq!(decode_photo(&photo).unwrap(), data);
    }

    #[test]
    fn reads_a_tile_turned_ninety_degrees_in_the_photo() {
        let data = payload();
        let photo = photograph(&tile(&data), 900, FRONTAL, 0.0, 1.0);
        let turned = imageops::rotate90(&photo);
        assert_eq!(decode_photo(&turned).unwrap(), data);
    }

    /// How a camera sees the screen: exposure and colour gains per channel, the
    /// camera's gamma, lifted blacks from glare on the glass, sensor noise, and
    /// defocus. `quad` is where the camera sees the screen.
    struct Condition {
        name: &'static str,
        gain: [f64; 3],
        gamma: f64,
        lift: f64,
        noise: f64,
        blur: f32,
        quad: [(f64, f64); 4],
        /// The screen's colour response: each output channel is a mix of the input.
        mix: [[f64; 3]; 3],
        /// How much the screen washes its colours toward white, from 0 to 1.
        desat: f64,
        /// The tile's side on the screen, in screen pixels. A smaller tile is a
        /// tile seen from further away.
        shown: u32,
    }

    const IDENTITY: [[f64; 3]; 3] = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];

    const NEUTRAL: Condition = Condition {
        name: "normal light",
        gain: [1.0, 1.0, 1.0],
        gamma: 1.0,
        lift: 0.0,
        noise: 10.0,
        blur: 0.0,
        quad: FRONTAL,
        mix: IDENTITY,
        desat: 0.0,
        shown: 900,
    };

    fn photograph_under(tile: &RgbImage, condition: &Condition, seed: u32) -> RgbImage {
        let mut screen = RgbImage::from_pixel(1920, 1080, Rgb([255, 255, 255]));
        let side = condition.shown;
        let mut shown = imageops::resize(tile, side, side, FilterType::Triangle);
        for pixel in shown.pixels_mut() {
            let input = pixel.0.map(f64::from);
            for (channel, value) in pixel.0.iter_mut().enumerate() {
                let mixed: f64 = (0..3).map(|c| condition.mix[channel][c] * input[c]).sum();
                let washed = mixed * (1.0 - condition.desat) + 255.0 * condition.desat;
                *value = washed.clamp(0.0, 255.0).round() as u8;
            }
        }
        // The tile stays centred on the screen whatever its size.
        let offset = (960 - side / 2, 540 - side / 2);
        imageops::replace(
            &mut screen,
            &shown,
            i64::from(offset.0),
            i64::from(offset.1),
        );
        let camera_frame = [(0.0, 0.0), (1024.0, 0.0), (1024.0, 1024.0), (0.0, 1024.0)];
        let h = solve_homography(camera_frame, condition.quad).expect("camera quad is valid");
        let mut photo = resample(&screen, &h, 1024, 1024);
        if condition.blur > 0.0 {
            photo = imageops::blur(&photo, condition.blur);
        }
        let mut state = seed.wrapping_mul(2_654_435_761).wrapping_add(0x9E37_79B9);
        for pixel in photo.pixels_mut() {
            for (channel, value) in pixel.0.iter_mut().enumerate() {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let noise = f64::from((state >> 24) % 21) - 10.0;
                let x = f64::from(*value) / 255.0;
                let x = condition.lift + (1.0 - condition.lift) * x;
                let x = (x * condition.gain[channel]).min(1.0).powf(condition.gamma);
                let out = x * 255.0 + noise * condition.noise / 10.0;
                *value = out.clamp(0.0, 255.0).round() as u8;
            }
        }
        photo
    }

    fn payload_seeded(seed: u32) -> Vec<u8> {
        let capacity =
            cgg::payload_capacity(crate::codec::AlphabetMode::Dense64, Geometry::DEFAULT).unwrap();
        let mut state = seed.wrapping_mul(747_796_405).wrapping_add(2_891_336_453);
        (0..capacity)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (state >> 24) as u8
            })
            .collect()
    }

    /// The conditions a tile must survive. Each one is a plausible way a phone
    /// camera sees a screen, from a dim room to a blown-out window behind it.
    fn conditions() -> Vec<Condition> {
        // A screen whose blue reads a little purple and whose red reads orange.
        let drifted = [[1.0, 0.0, 0.12], [0.10, 1.0, 0.0], [0.18, 0.0, 1.0]];
        vec![
            NEUTRAL,
            Condition {
                name: "dim room",
                gain: [0.42; 3],
                ..NEUTRAL
            },
            Condition {
                name: "very dim",
                gain: [0.25; 3],
                noise: 14.0,
                ..NEUTRAL
            },
            Condition {
                name: "dim, camera gamma",
                gain: [0.5; 3],
                gamma: 1.8,
                ..NEUTRAL
            },
            Condition {
                name: "dim with glare",
                gain: [0.3; 3],
                lift: 0.25,
                ..NEUTRAL
            },
            Condition {
                name: "dim, heavy noise",
                gain: [0.4; 3],
                noise: 40.0,
                ..NEUTRAL
            },
            Condition {
                name: "dim and defocused",
                gain: [0.4; 3],
                blur: 1.4,
                ..NEUTRAL
            },
            Condition {
                name: "blown out",
                gain: [1.7; 3],
                ..NEUTRAL
            },
            Condition {
                name: "blown, warm",
                gain: [2.0, 1.6, 1.1],
                ..NEUTRAL
            },
            Condition {
                name: "warm white balance",
                gain: [1.0, 0.86, 0.66],
                ..NEUTRAL
            },
            Condition {
                name: "cool white balance",
                gain: [0.72, 0.9, 1.0],
                ..NEUTRAL
            },
            Condition {
                name: "glare on glass",
                lift: 0.22,
                ..NEUTRAL
            },
            Condition {
                name: "defocused",
                blur: 1.6,
                ..NEUTRAL
            },
            Condition {
                name: "washed-out screen",
                desat: 0.35,
                ..NEUTRAL
            },
            Condition {
                name: "screen gamut drift",
                mix: drifted,
                ..NEUTRAL
            },
            Condition {
                name: "heavy sensor noise",
                gain: [0.8; 3],
                noise: 40.0,
                ..NEUTRAL
            },
            Condition {
                name: "angled",
                quad: [
                    (480.0, 60.0),
                    (1440.0, 35.0),
                    (1465.0, 1015.0),
                    (465.0, 1040.0),
                ],
                ..NEUTRAL
            },
            Condition {
                name: "steep angle",
                quad: [
                    (420.0, 120.0),
                    (1500.0, 20.0),
                    (1520.0, 1040.0),
                    (400.0, 1000.0),
                ],
                ..NEUTRAL
            },
            Condition {
                name: "tile at arm's length plus",
                shown: 560,
                ..NEUTRAL
            },
        ]
    }

    /// Reads each condition `TRIALS` times and returns the report and the names of
    /// the conditions that were not read every time.
    fn read_report(conditions: &[Condition]) -> (String, Vec<&'static str>) {
        const TRIALS: u32 = 2;
        let mut report = String::new();
        let mut failed = Vec::new();
        for condition in conditions {
            let mut read = 0;
            let mut last_error = String::new();
            for trial in 0..TRIALS {
                let data = payload_seeded(trial);
                let photo = photograph_under(&tile(&data), condition, trial);
                match decode_photo(&photo) {
                    Ok(bytes) if bytes == data => read += 1,
                    Ok(_) => last_error = "decoded a different payload".to_string(),
                    Err(error) => last_error = error,
                }
            }
            report.push_str(&format!(
                "{:<26} {read}/{TRIALS}  {last_error}\n",
                condition.name
            ));
            if read < TRIALS {
                failed.push(condition.name);
            }
        }
        (report, failed)
    }

    /// The conditions the decoder must read. Release builds only: each failing
    /// photo runs every stage, which is too slow for an unoptimised test build.
    #[test]
    #[cfg_attr(debug_assertions, ignore = "run with cargo test --release")]
    fn reads_under_the_lighting_and_colour_conditions_a_phone_meets() {
        let (report, failed) = read_report(&conditions());
        println!("{report}");
        assert!(failed.is_empty(), "conditions not read:\n{report}");
    }

    /// Where the decoder stops working. Printed, not asserted: these are the
    /// limits that exposure control and holding still have to cover.
    #[test]
    #[cfg_attr(debug_assertions, ignore = "run with cargo test --release")]
    fn reports_the_limits_of_the_decoder() {
        let limits = [
            Condition {
                name: "extreme blow-out (2.6x)",
                gain: [2.6; 3],
                ..NEUTRAL
            },
            Condition {
                name: "hard defocus (2.4 px)",
                blur: 2.4,
                ..NEUTRAL
            },
        ];
        let (report, _) = read_report(&limits);
        println!("decoder limits:\n{report}");
    }

    /// The classifier-first search under the phone conditions, against the
    /// deterministic reader alone. The fallback means the classifier-first search
    /// must read at least what the deterministic reader reads. Needs
    /// `PROTONP_ML_MODELS`; release builds only.
    #[test]
    #[cfg_attr(debug_assertions, ignore = "run with cargo test --release")]
    fn classifier_first_reads_at_least_what_the_deterministic_reader_reads() {
        let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
            eprintln!("PROTONP_ML_MODELS not set; skipping the classifier-first check");
            return;
        };
        let weights = std::fs::read(std::path::PathBuf::from(dir).join("m05_classifier_f32.bin"))
            .expect("M05 weights");
        let classifier = SymbolClassifier::new(&weights, 64, 1.325).expect("M05 loads");

        let mut report = String::new();
        let mut regressions = Vec::new();
        for condition in &conditions() {
            let (mut by_classifier, mut by_fallback, mut deterministic) = (0, 0, 0);
            for trial in 0..2 {
                let data = payload_seeded(trial);
                let photo = photograph_under(&tile(&data), condition, trial);
                if decode_photo(&photo).is_ok_and(|bytes| bytes == data) {
                    deterministic += 1;
                }
                if let Ok((bytes, reader)) =
                    decode_photo_primary(&photo, Geometry::DEFAULT, Some(&classifier))
                {
                    if bytes == data {
                        match reader {
                            Reader::Classifier => by_classifier += 1,
                            Reader::Deterministic => by_fallback += 1,
                        }
                    }
                }
            }
            report.push_str(&format!(
                "{:<26} classifier {by_classifier}/2  fallback {by_fallback}/2  deterministic alone {deterministic}/2\n",
                condition.name
            ));
            if by_classifier + by_fallback < deterministic {
                regressions.push(condition.name);
            }
        }
        println!("{report}");
        assert!(
            regressions.is_empty(),
            "classifier-first read less than the deterministic reader under {regressions:?}:\n{report}"
        );
    }

    /// Time per frontal photo: the classifier-first read against the deterministic
    /// reader alone. Printed only. Needs `PROTONP_ML_MODELS`; release builds only.
    #[test]
    #[cfg_attr(debug_assertions, ignore = "run with cargo test --release")]
    fn photo_read_time_with_and_without_the_classifier() {
        let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
            eprintln!("PROTONP_ML_MODELS not set; skipping the timing");
            return;
        };
        let weights = std::fs::read(std::path::PathBuf::from(dir).join("m05_classifier_f32.bin"))
            .expect("M05 weights");
        let classifier = SymbolClassifier::new(&weights, 64, 1.325).expect("M05 loads");
        let data = payload_seeded(0);
        let photo = photograph(&tile(&data), 900, FRONTAL, 0.0, 1.0);
        const RUNS: u32 = 5;

        let started = Instant::now();
        for _ in 0..RUNS {
            assert_eq!(decode_photo(&photo).unwrap(), data);
        }
        let deterministic_ms = started.elapsed().as_secs_f64() * 1000.0 / f64::from(RUNS);

        let started = Instant::now();
        for _ in 0..RUNS {
            let (bytes, reader) =
                decode_photo_primary(&photo, Geometry::DEFAULT, Some(&classifier)).unwrap();
            assert_eq!(bytes, data);
            assert_eq!(reader, Reader::Classifier);
        }
        let classifier_ms = started.elapsed().as_secs_f64() * 1000.0 / f64::from(RUNS);
        println!(
            "frontal photo, mean of {RUNS}: deterministic {deterministic_ms:.1} ms, classifier-first {classifier_ms:.1} ms"
        );
    }

    #[test]
    fn refuses_a_photo_without_a_tile() {
        let blank = RgbImage::from_pixel(640, 480, Rgb([255, 255, 255]));
        assert!(decode_photo(&blank).is_err());
    }
}
