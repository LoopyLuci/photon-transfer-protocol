//! Shape-colour symbol classifier (M5) on the zero-overhead runtime.
//!
//! The network maps one cell crop to logits over the symbol alphabet. Soft
//! probabilities are `softmax(logits / temperature)`. A temperature above 1
//! flattens the output and below 1 sharpens it, so the value is fitted on held-out
//! data rather than fixed.

use std::fmt;

use super::pzm::{Mlp, PzmError};

/// A loaded M5 classifier.
#[derive(Debug, Clone, PartialEq)]
pub struct SymbolClassifier {
    mlp: Mlp,
    temperature: f32,
}

/// Errors from loading or running the classifier.
#[derive(Debug, Clone, PartialEq)]
pub enum ClassifierError {
    Weights(PzmError),
    AlphabetMismatch { model: usize, expected: usize },
    BadTemperature(f32),
}

impl fmt::Display for ClassifierError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ClassifierError::Weights(e) => write!(f, "{e}"),
            ClassifierError::AlphabetMismatch { model, expected } => write!(
                f,
                "model outputs {model} symbols but the alphabet has {expected}"
            ),
            ClassifierError::BadTemperature(t) => {
                write!(f, "temperature must be positive and finite, got {t}")
            }
        }
    }
}

impl std::error::Error for ClassifierError {}

impl From<PzmError> for ClassifierError {
    fn from(error: PzmError) -> Self {
        ClassifierError::Weights(error)
    }
}

impl SymbolClassifier {
    /// Loads a PZM1 classifier whose output size must equal `alphabet_size`.
    pub fn new(
        weights: &[u8],
        alphabet_size: usize,
        temperature: f32,
    ) -> Result<Self, ClassifierError> {
        if !(temperature.is_finite() && temperature > 0.0) {
            return Err(ClassifierError::BadTemperature(temperature));
        }
        let mlp = Mlp::parse(weights)?;
        if mlp.output_dim() != alphabet_size {
            return Err(ClassifierError::AlphabetMismatch {
                model: mlp.output_dim(),
                expected: alphabet_size,
            });
        }
        Ok(SymbolClassifier { mlp, temperature })
    }

    /// Number of input values per cell (16 x 16 x 3 for M5).
    pub fn input_len(&self) -> usize {
        self.mlp.input_dim()
    }

    /// Soft probabilities over the alphabet for one cell.
    pub fn probabilities(&self, input: &[f32]) -> Result<Vec<f32>, ClassifierError> {
        let logits = self.mlp.forward(input)?;
        Ok(softmax_with_temperature(&logits, self.temperature))
    }
}

/// Numerically stable `softmax(logits / temperature)`.
pub fn softmax_with_temperature(logits: &[f32], temperature: f32) -> Vec<f32> {
    let scaled: Vec<f32> = logits.iter().map(|l| l / temperature).collect();
    let max = scaled.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let exps: Vec<f32> = scaled.iter().map(|s| (s - max).exp()).collect();
    let sum: f32 = exps.iter().sum();
    exps.into_iter().map(|e| e / sum).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn softmax_sums_to_one_and_respects_order() {
        let p = softmax_with_temperature(&[1.0, 2.0, 3.0], 1.0);
        let sum: f32 = p.iter().sum();
        assert!((sum - 1.0).abs() < 1e-6);
        assert!(p[2] > p[1] && p[1] > p[0]);
    }

    #[test]
    fn lower_temperature_sharpens() {
        let soft = softmax_with_temperature(&[1.0, 2.0], 2.0);
        let sharp = softmax_with_temperature(&[1.0, 2.0], 0.5);
        assert!(sharp[1] > soft[1]);
    }

    #[test]
    fn softmax_is_stable_for_large_logits() {
        let p = softmax_with_temperature(&[1000.0, 1001.0], 1.0);
        assert!(p.iter().all(|v| v.is_finite()));
        assert!((p.iter().sum::<f32>() - 1.0).abs() < 1e-6);
    }
}
