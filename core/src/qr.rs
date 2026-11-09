//! QR fallback for payloads that fit in one code.
//!
//! A QR code carries the whole payload framed as `MAGIC`, the SHA-256 of the
//! payload, and the payload itself. The digest is checked on decode, so a code
//! that is misread is refused rather than returned as data.
//!
//! The lowest error-correction level is used to keep the most capacity. A
//! version-40 code holds 2953 bytes at level L.

use std::io::Cursor;

use image::{DynamicImage, GrayImage, ImageFormat, Luma};
use qrcode::{Color, EcLevel, QrCode};

use crate::hash;

/// Magic bytes that open a framed QR payload.
const MAGIC: [u8; 4] = *b"PTQR";

/// Length of the SHA-256 digest in the frame.
const DIGEST_LEN: usize = 32;

/// Bytes a version-40 QR code holds at error-correction level L.
const CAPACITY_LEVEL_L: usize = 2953;

/// Largest payload that fits in one code once the frame is added.
pub const MAX_PAYLOAD: usize = CAPACITY_LEVEL_L - MAGIC.len() - DIGEST_LEN;

/// Pixels per QR module in the rendered image.
const MODULE_PIXELS: u32 = 8;

/// Quiet-zone width in modules on each side, as the QR standard requires.
const QUIET_ZONE: u32 = 4;

/// Renders `payload` as a PNG holding one QR code.
pub fn encode_png(payload: &[u8]) -> Result<Vec<u8>, String> {
    if payload.len() > MAX_PAYLOAD {
        return Err(format!(
            "payload is {} bytes; one QR code holds at most {MAX_PAYLOAD}",
            payload.len()
        ));
    }
    let mut framed = Vec::with_capacity(MAGIC.len() + DIGEST_LEN + payload.len());
    framed.extend_from_slice(&MAGIC);
    framed.extend_from_slice(&hash::sha256(payload));
    framed.extend_from_slice(payload);

    let code = QrCode::with_error_correction_level(&framed, EcLevel::L)
        .map_err(|e| format!("QR encoding failed: {e}"))?;
    let modules = code.width() as u32;
    let side = (modules + 2 * QUIET_ZONE) * MODULE_PIXELS;
    let mut image = GrayImage::from_pixel(side, side, Luma([255]));
    for (index, color) in code.to_colors().iter().enumerate() {
        if matches!(color, Color::Dark) {
            let x = (index as u32 % modules + QUIET_ZONE) * MODULE_PIXELS;
            let y = (index as u32 / modules + QUIET_ZONE) * MODULE_PIXELS;
            for dy in 0..MODULE_PIXELS {
                for dx in 0..MODULE_PIXELS {
                    image.put_pixel(x + dx, y + dy, Luma([0]));
                }
            }
        }
    }

    let mut png = Cursor::new(Vec::new());
    DynamicImage::ImageLuma8(image)
        .write_to(&mut png, ImageFormat::Png)
        .map_err(|e| format!("PNG encoding failed: {e}"))?;
    Ok(png.into_inner())
}

/// Reads the first QR code in a PNG and returns its verified payload.
pub fn decode_png(png: &[u8]) -> Result<Vec<u8>, String> {
    let gray = image::load_from_memory(png)
        .map_err(|e| format!("cannot read image: {e}"))?
        .to_luma8();
    let (width, height) = gray.dimensions();
    let mut decoder = quircs::Quirc::new();
    let mut last_error = String::from("no QR code found");
    for found in decoder.identify(width as usize, height as usize, gray.as_raw()) {
        let code = match found {
            Ok(code) => code,
            Err(e) => {
                last_error = e.to_string();
                continue;
            }
        };
        match code.decode() {
            Ok(data) => return unframe(&data.payload),
            Err(e) => last_error = e.to_string(),
        }
    }
    Err(last_error)
}

/// Checks the frame and returns the payload it carries.
fn unframe(data: &[u8]) -> Result<Vec<u8>, String> {
    if data.len() < MAGIC.len() + DIGEST_LEN || data[..MAGIC.len()] != MAGIC {
        return Err("QR code does not carry a protonp payload".to_string());
    }
    let (digest, body) = data[MAGIC.len()..].split_at(DIGEST_LEN);
    if digest != hash::sha256(body).as_slice() {
        return Err("SHA-256 mismatch: QR payload is corrupt".to_string());
    }
    Ok(body.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i * 13 % 256) as u8).collect()
    }

    #[test]
    fn small_payloads_round_trip_through_png() {
        for len in [0, 1, 100, 1_000] {
            let payload = sample(len);
            let png = encode_png(&payload).unwrap();
            assert_eq!(decode_png(&png).unwrap(), payload, "len {len}");
        }
    }

    #[test]
    fn payload_at_the_limit_round_trips() {
        let payload = sample(MAX_PAYLOAD);
        let png = encode_png(&payload).unwrap();
        assert_eq!(decode_png(&png).unwrap(), payload);
    }

    #[test]
    fn oversized_payload_is_refused() {
        assert!(encode_png(&sample(MAX_PAYLOAD + 1)).is_err());
    }

    #[test]
    fn image_without_a_code_is_refused() {
        let blank = GrayImage::from_pixel(200, 200, Luma([255]));
        let mut png = Cursor::new(Vec::new());
        DynamicImage::ImageLuma8(blank)
            .write_to(&mut png, ImageFormat::Png)
            .unwrap();
        assert!(decode_png(&png.into_inner()).is_err());
    }

    #[test]
    fn unframe_rejects_foreign_and_corrupt_frames() {
        assert!(unframe(b"not a frame at all, just text").is_err());

        let mut framed = Vec::new();
        framed.extend_from_slice(&MAGIC);
        framed.extend_from_slice(&[0u8; DIGEST_LEN]);
        framed.extend_from_slice(b"payload");
        assert!(unframe(&framed).unwrap_err().contains("SHA-256"));
    }
}
