//! M10 motor synchroniser policy on the zero-overhead runtime.
//!
//! The network maps (camera fps, decode rate, blur in px, current rotation in Hz)
//! to a target rotation in Hz. Its output is then clamped to the face-rate rule
//! `faces_per_revolution * hz <= camera_fps`, so the commanded speed stays within
//! what the slowest camera can capture, whatever the network returns. Non-finite
//! output holds the current speed.

use super::pzm::{Mlp, PzmError};

/// Faces on the rotating mass. Must match the physical design (docs/kinetic-mode.md).
pub const FACES_PER_REVOLUTION: f32 = 12.0;
/// Lowest rotation the policy will command.
pub const MIN_HZ: f32 = 0.05;
/// Highest rotation the policy will command, whatever the camera rate.
pub const MAX_HZ: f32 = 1.5;
/// Values the policy reads: camera fps, decode rate, blur px, current Hz.
pub const INPUT_DIM: usize = 4;

/// A loaded M10 policy.
#[derive(Debug, Clone, PartialEq)]
pub struct MotorPolicy {
    mlp: Mlp,
}

impl MotorPolicy {
    /// Loads a PZM1 policy with 4 inputs and 1 output.
    pub fn new(weights: &[u8]) -> Result<Self, PzmError> {
        let mlp = Mlp::parse(weights)?;
        if mlp.input_dim() != INPUT_DIM || mlp.output_dim() != 1 {
            return Err(PzmError::BadShape(format!(
                "motor policy must map {INPUT_DIM} inputs to 1 output, got {} to {}",
                mlp.input_dim(),
                mlp.output_dim()
            )));
        }
        Ok(MotorPolicy { mlp })
    }

    /// Suggests the rotation frequency in Hz.
    pub fn suggest(
        &self,
        camera_fps: f32,
        decode_rate: f32,
        blur_sigma_px: f32,
        current_hz: f32,
    ) -> Result<f32, PzmError> {
        let raw = self
            .mlp
            .forward(&[camera_fps, decode_rate, blur_sigma_px, current_hz])?[0];
        Ok(clamp_rate(raw, camera_fps, current_hz))
    }
}

/// Clamps a raw rotation suggestion to the face-rate limit and the allowed range.
pub fn clamp_rate(raw_hz: f32, camera_fps: f32, current_hz: f32) -> f32 {
    let limit = if camera_fps.is_finite() && camera_fps > 0.0 {
        (camera_fps / FACES_PER_REVOLUTION).min(MAX_HZ)
    } else {
        MIN_HZ
    }
    .max(MIN_HZ);
    if raw_hz.is_finite() {
        raw_hz.clamp(MIN_HZ, limit)
    } else if current_hz.is_finite() {
        current_hz.clamp(MIN_HZ, limit)
    } else {
        MIN_HZ
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clamp_respects_face_rate_limit() {
        // 24 fps camera, 12 faces: at most 2 Hz, but MAX_HZ caps it at 1.5.
        assert_eq!(clamp_rate(5.0, 24.0, 0.5), MAX_HZ);
        // 6 fps camera: 6 / 12 = 0.5 Hz is the limit.
        assert!((clamp_rate(0.9, 6.0, 0.5) - 0.5).abs() < 1e-6);
        assert!((clamp_rate(0.3, 6.0, 0.5) - 0.3).abs() < 1e-6);
    }

    #[test]
    fn clamp_never_goes_below_minimum() {
        assert_eq!(clamp_rate(-2.0, 30.0, 0.5), MIN_HZ);
        assert_eq!(clamp_rate(0.0, 0.0, 0.5), MIN_HZ);
    }

    #[test]
    fn non_finite_output_holds_current_speed() {
        assert!((clamp_rate(f32::NAN, 30.0, 0.7) - 0.7).abs() < 1e-6);
        assert_eq!(clamp_rate(f32::NAN, 30.0, f32::NAN), MIN_HZ);
    }

    #[test]
    fn rejects_wrong_shape() {
        // One linear layer 2 -> 1 is the wrong shape for the policy.
        let mut bytes = Vec::new();
        bytes.extend_from_slice(b"PZM1");
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.extend_from_slice(&2u32.to_le_bytes());
        bytes.extend_from_slice(&2u32.to_le_bytes());
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.extend_from_slice(&0u32.to_le_bytes());
        bytes.extend_from_slice(&1f32.to_le_bytes());
        bytes.extend_from_slice(&1f32.to_le_bytes());
        bytes.extend_from_slice(&0f32.to_le_bytes());
        assert!(matches!(
            MotorPolicy::new(&bytes),
            Err(PzmError::BadShape(_))
        ));
    }
}
