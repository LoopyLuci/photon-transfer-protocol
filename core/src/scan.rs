//! Reads a CGG tile out of a photograph of a screen.
//!
//! The four corner fiducials are the only solid dark squares near the corners
//! of a tile. Their centres give a homography from the ideal tile to the
//! photo. The photo is resampled into an ideal tile, which `cgg::decode_tile`
//! then reads, so the cell classifier never sees the camera's geometry.

use image::{Rgb, RgbImage};

use crate::cgg::{self, Geometry};

/// Smallest fiducial area in photo pixels. Anything smaller is noise.
const MIN_AREA: usize = 9;

/// Fraction of a fiducial's bounding box that must be dark.
const MIN_FILL: f64 = 0.85;

/// Accepted width-to-height range for a fiducial, allowing for perspective.
const ASPECT_RANGE: std::ops::RangeInclusive<f64> = 0.7..=1.43;

/// Reads the tile in `photo`. The tile may be rotated by a multiple of 90
/// degrees and may be seen at an angle. It must not be mirrored, which a
/// camera pointed at a screen never does.
pub fn decode_photo(photo: &RgbImage) -> Result<Vec<u8>, String> {
    decode_photo_with(photo, Geometry::DEFAULT)
}

/// As `decode_photo`, for a tile of the given `geometry`.
pub fn decode_photo_with(photo: &RgbImage, geometry: Geometry) -> Result<Vec<u8>, String> {
    // Levels are set on the whole photo first, so the fiducial threshold, which
    // follows the photo's brightness, works on the same scale as the cells.
    let photo = &levelled(photo);
    let found = find_fiducials(photo)?;
    let ideal = cgg::fiducial_centres(geometry);
    let size = geometry.cols as u32 * geometry.cell_px;

    // The four orientations are independent, and resampling each one dominates
    // the cost, so they run in parallel. Results are read in turn order, so the
    // answer is the same as a sequential search.
    let attempts: Vec<Option<Result<Vec<u8>, String>>> = std::thread::scope(|scope| {
        let workers: Vec<_> = (0..4)
            .map(|turn| scope.spawn(move || decode_turn(photo, found, ideal, geometry, size, turn)))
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
    let photo = &levelled(photo);
    let found = find_fiducials(photo).ok()?;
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
    ideal: [(f64, f64); 4],
    geometry: Geometry,
    size: u32,
    turn: usize,
) -> Option<Result<Vec<u8>, String>> {
    let rotated: [(f64, f64); 4] = std::array::from_fn(|i| found[(i + turn) % 4]);
    let h = solve_homography(ideal, rotated)?;
    let tile = resample(photo, &h, size, size);
    Some(cgg::decode_tile(&tile, geometry))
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
fn find_fiducials(photo: &RgbImage) -> Result<[(f64, f64); 4], String> {
    let (width, height) = (photo.width() as usize, photo.height() as usize);
    let value: Vec<u8> = photo
        .pixels()
        .map(|pixel| pixel.0.into_iter().max().unwrap_or(0))
        .collect();
    let threshold = dark_threshold(&value);
    let dark: Vec<bool> = value.iter().map(|&v| v <= threshold).collect();
    let mut dark = erode(&dark, width, height);

    let blobs = dark_blobs(&mut dark, width, height);
    let candidates: Vec<&Blob> = blobs
        .iter()
        .filter(|blob| blob.is_fiducial_like())
        .collect();
    // The four fiducials are the largest solid squares. Dark glyphs and specks
    // outside the tile are much smaller, so only candidates close to the
    // largest size are kept.
    let largest = candidates.iter().map(|blob| blob.area).max().unwrap_or(0);
    let centres: Vec<(f64, f64)> = candidates
        .iter()
        .filter(|blob| blob.area * 2 >= largest)
        .map(|blob| blob.centre())
        .collect();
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

/// Threshold for "dark": half the 95th-percentile brightness of the photo.
///
/// The screen's white background sets the scale, so the threshold follows
/// exposure. Black fiducials stay below it, and the brightest channel of every
/// palette colour stays above it. Otsu's method and the histogram tails both
/// fail here, because the fiducials cover well under 1% of the photo.
fn dark_threshold(values: &[u8]) -> u8 {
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
    (white / 2) as u8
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

    #[test]
    fn refuses_a_photo_without_a_tile() {
        let blank = RgbImage::from_pixel(640, 480, Rgb([255, 255, 255]));
        assert!(decode_photo(&blank).is_err());
    }
}
