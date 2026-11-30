//! PZS1 set encoders (DeepSets) for the zero-overhead runtime.
//!
//! A PZS1 file is the magic `PZS1`, then u32 version (1) and u32 `phi_len`,
//! then a PZM1 block `phi` applied to each element and a PZM1 block `rho` applied
//! to the mean of the `phi` outputs. The result does not depend on the order of
//! the elements. Mirrors `python/ml/protonp_ml/pzm.py`.

use super::pzm::{Mlp, PzmError};

/// File magic, `PZS1`.
pub const SET_MAGIC: &[u8; 4] = b"PZS1";
/// Format version this reader understands.
pub const SET_VERSION: u32 = 1;
const HEADER_LEN: usize = 12;

/// A permutation-invariant set encoder: `rho(mean(phi(element)))`.
#[derive(Debug, Clone, PartialEq)]
pub struct DeepSets {
    phi: Mlp,
    rho: Mlp,
}

impl DeepSets {
    /// Parses a PZS1 file.
    pub fn parse(bytes: &[u8]) -> Result<Self, PzmError> {
        if bytes.len() < HEADER_LEN {
            return Err(PzmError::Truncated);
        }
        if &bytes[0..4] != SET_MAGIC {
            return Err(PzmError::BadMagic);
        }
        let version = u32_at(bytes, 4);
        if version != SET_VERSION {
            return Err(PzmError::UnsupportedVersion(version));
        }
        let phi_len = u32_at(bytes, 8) as usize;
        let phi_end = HEADER_LEN
            .checked_add(phi_len)
            .filter(|&end| end <= bytes.len())
            .ok_or(PzmError::Truncated)?;
        let phi = Mlp::parse(&bytes[HEADER_LEN..phi_end])?;
        let rho = Mlp::parse(&bytes[phi_end..])?;
        if phi.output_dim() != rho.input_dim() {
            return Err(PzmError::BadShape(format!(
                "phi outputs {} values but rho reads {}",
                phi.output_dim(),
                rho.input_dim()
            )));
        }
        Ok(DeepSets { phi, rho })
    }

    /// Values per element (6 for the M4 pilots).
    pub fn element_dim(&self) -> usize {
        self.phi.input_dim()
    }

    /// Values produced for the whole set.
    pub fn output_dim(&self) -> usize {
        self.rho.output_dim()
    }

    /// Encodes a set. `elements` holds `count * element_dim` values, element by element.
    pub fn forward(&self, elements: &[f32]) -> Result<Vec<f32>, PzmError> {
        let dim = self.element_dim();
        if elements.is_empty() || elements.len() % dim != 0 {
            return Err(PzmError::InputLength {
                expected: dim,
                got: elements.len(),
            });
        }
        let count = elements.len() / dim;
        let mut pooled = vec![0.0f32; self.phi.output_dim()];
        for element in elements.chunks_exact(dim) {
            let h = self.phi.forward(element)?;
            for (p, v) in pooled.iter_mut().zip(h) {
                *p += v;
            }
        }
        let scale = 1.0 / count as f32;
        for p in &mut pooled {
            *p *= scale;
        }
        self.rho.forward(&pooled)
    }
}

fn u32_at(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ml::pzm::MAGIC;

    /// A PZM1 block with one linear layer `out = weights * x + bias`.
    fn linear_block(in_dim: u32, out_dim: u32, weights: &[f32], bias: &[f32]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&1u32.to_le_bytes());
        out.extend_from_slice(&1u32.to_le_bytes());
        out.extend_from_slice(&in_dim.to_le_bytes());
        out.extend_from_slice(&in_dim.to_le_bytes());
        out.extend_from_slice(&out_dim.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        for w in weights {
            out.extend_from_slice(&w.to_le_bytes());
        }
        for b in bias {
            out.extend_from_slice(&b.to_le_bytes());
        }
        out
    }

    fn set_file(phi: &[u8], rho: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(SET_MAGIC);
        out.extend_from_slice(&SET_VERSION.to_le_bytes());
        out.extend_from_slice(&(phi.len() as u32).to_le_bytes());
        out.extend_from_slice(phi);
        out.extend_from_slice(rho);
        out
    }

    #[test]
    fn mean_pooling_is_order_independent() {
        // phi(x) = 2x (1 -> 1), rho(m) = m + 1 (1 -> 1). Set {1, 3} pools to 4, so 5.
        let phi = linear_block(1, 1, &[2.0], &[0.0]);
        let rho = linear_block(1, 1, &[1.0], &[1.0]);
        let net = DeepSets::parse(&set_file(&phi, &rho)).expect("valid");
        assert_eq!(net.element_dim(), 1);
        assert_eq!(net.output_dim(), 1);

        let a = net.forward(&[1.0, 3.0]).expect("forward");
        let b = net.forward(&[3.0, 1.0]).expect("forward");
        assert!((a[0] - 5.0).abs() < 1e-6, "got {}", a[0]);
        assert_eq!(a, b);
    }

    #[test]
    fn rejects_mismatched_blocks_and_bad_input() {
        let phi = linear_block(1, 2, &[1.0, 1.0], &[0.0, 0.0]);
        let rho = linear_block(3, 1, &[1.0, 1.0, 1.0], &[0.0]);
        assert!(matches!(
            DeepSets::parse(&set_file(&phi, &rho)),
            Err(PzmError::BadShape(_))
        ));

        let phi = linear_block(2, 1, &[1.0, 1.0], &[0.0]);
        let rho = linear_block(1, 1, &[1.0], &[0.0]);
        let net = DeepSets::parse(&set_file(&phi, &rho)).expect("valid");
        assert!(matches!(
            net.forward(&[1.0, 2.0, 3.0]),
            Err(PzmError::InputLength { .. })
        ));
        assert!(net.forward(&[]).is_err());
    }
}
