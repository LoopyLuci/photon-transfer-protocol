//! PZM1 weight files: small dense networks for the zero-overhead runtime.
//!
//! Little-endian throughout. The header is the magic `PZM1`, then u32 version
//! (1), u32 layer count and u32 input dimension. Each layer is u32 input size,
//! u32 output size and u32 activation (0 = linear, 1 = ReLU), then f32 weights
//! in row-major `[out][in]` order and f32 biases. The last layer's output is
//! returned as logits. Mirrors `python/ml/protonp_ml/pzm.py`.

use std::fmt;

/// File magic, `PZM1`.
pub const MAGIC: &[u8; 4] = b"PZM1";
/// Format version this reader understands.
pub const VERSION: u32 = 1;
const HEADER_LEN: usize = 16;
const LAYER_HEADER_LEN: usize = 12;
/// Upper bound on any dimension, so a corrupt file cannot request absurd memory.
const MAX_DIM: usize = 1 << 16;

/// Activation applied to a layer's output.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Activation {
    Linear,
    Relu,
}

/// One dense layer.
#[derive(Debug, Clone, PartialEq)]
pub struct Layer {
    in_dim: usize,
    out_dim: usize,
    activation: Activation,
    weights: Vec<f32>,
    bias: Vec<f32>,
}

/// A dense network read from a PZM1 file.
#[derive(Debug, Clone, PartialEq)]
pub struct Mlp {
    input_dim: usize,
    layers: Vec<Layer>,
}

/// Errors from reading a PZM1 file or running it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PzmError {
    Truncated,
    BadMagic,
    UnsupportedVersion(u32),
    BadActivation(u32),
    BadShape(String),
    TrailingBytes(usize),
    InputLength { expected: usize, got: usize },
}

impl fmt::Display for PzmError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            PzmError::Truncated => write!(f, "weight file is truncated"),
            PzmError::BadMagic => write!(f, "weight file does not start with PZM1"),
            PzmError::UnsupportedVersion(v) => write!(f, "unsupported PZM version {v}"),
            PzmError::BadActivation(a) => write!(f, "unknown activation code {a}"),
            PzmError::BadShape(msg) => write!(f, "bad layer shape: {msg}"),
            PzmError::TrailingBytes(n) => write!(f, "{n} unread bytes after the last layer"),
            PzmError::InputLength { expected, got } => {
                write!(f, "input has {got} values, the model expects {expected}")
            }
        }
    }
}

impl std::error::Error for PzmError {}

impl Mlp {
    /// Parses a PZM1 file. Every length is checked before it is read.
    pub fn parse(bytes: &[u8]) -> Result<Self, PzmError> {
        if bytes.len() < HEADER_LEN {
            return Err(PzmError::Truncated);
        }
        if &bytes[0..4] != MAGIC {
            return Err(PzmError::BadMagic);
        }
        let version = u32_at(bytes, 4);
        if version != VERSION {
            return Err(PzmError::UnsupportedVersion(version));
        }
        let count = u32_at(bytes, 8) as usize;
        let input_dim = dim(u32_at(bytes, 12))?;

        let mut offset = HEADER_LEN;
        let mut prev = input_dim;
        let mut layers = Vec::new();
        for _ in 0..count {
            let header = take(bytes, &mut offset, LAYER_HEADER_LEN)?;
            let in_dim = dim(u32_at(header, 0))?;
            let out_dim = dim(u32_at(header, 4))?;
            let activation = match u32_at(header, 8) {
                0 => Activation::Linear,
                1 => Activation::Relu,
                other => return Err(PzmError::BadActivation(other)),
            };
            if in_dim != prev {
                return Err(PzmError::BadShape(format!(
                    "layer reads {in_dim} inputs but the previous layer gives {prev}"
                )));
            }
            let weight_count = in_dim
                .checked_mul(out_dim)
                .ok_or_else(|| PzmError::BadShape("weight count overflows".to_string()))?;
            let weights = read_f32s(bytes, &mut offset, weight_count)?;
            let bias = read_f32s(bytes, &mut offset, out_dim)?;
            layers.push(Layer {
                in_dim,
                out_dim,
                activation,
                weights,
                bias,
            });
            prev = out_dim;
        }
        if layers.is_empty() {
            return Err(PzmError::BadShape("the file has no layers".to_string()));
        }
        if offset != bytes.len() {
            return Err(PzmError::TrailingBytes(bytes.len() - offset));
        }
        Ok(Mlp { input_dim, layers })
    }

    /// Number of inputs the network expects.
    pub fn input_dim(&self) -> usize {
        self.input_dim
    }

    /// Number of outputs (logits) the network produces.
    pub fn output_dim(&self) -> usize {
        self.layers.last().map_or(0, |layer| layer.out_dim)
    }

    /// Runs the network and returns the last layer's output.
    pub fn forward(&self, input: &[f32]) -> Result<Vec<f32>, PzmError> {
        if input.len() != self.input_dim {
            return Err(PzmError::InputLength {
                expected: self.input_dim,
                got: input.len(),
            });
        }
        let mut activations = input.to_vec();
        for layer in &self.layers {
            let mut next = vec![0.0f32; layer.out_dim];
            for (o, out) in next.iter_mut().enumerate() {
                let row = &layer.weights[o * layer.in_dim..(o + 1) * layer.in_dim];
                let mut acc = layer.bias[o];
                for (w, x) in row.iter().zip(&activations) {
                    acc += w * x;
                }
                *out = match layer.activation {
                    Activation::Linear => acc,
                    Activation::Relu => acc.max(0.0),
                };
            }
            activations = next;
        }
        Ok(activations)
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

fn dim(value: u32) -> Result<usize, PzmError> {
    let value = value as usize;
    if value == 0 || value > MAX_DIM {
        return Err(PzmError::BadShape(format!(
            "dimension {value} is out of range"
        )));
    }
    Ok(value)
}

fn take<'a>(bytes: &'a [u8], offset: &mut usize, len: usize) -> Result<&'a [u8], PzmError> {
    let end = offset.checked_add(len).ok_or(PzmError::Truncated)?;
    if end > bytes.len() {
        return Err(PzmError::Truncated);
    }
    let slice = &bytes[*offset..end];
    *offset = end;
    Ok(slice)
}

fn read_f32s(bytes: &[u8], offset: &mut usize, count: usize) -> Result<Vec<f32>, PzmError> {
    let raw = take(
        bytes,
        offset,
        count.checked_mul(4).ok_or(PzmError::Truncated)?,
    )?;
    Ok(raw
        .chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect())
}

#[cfg(test)]
mod tests {
    /// One PZM1 layer: (in, out, activation, weights, bias).
    type TestLayer = (u32, u32, u32, Vec<f32>, Vec<f32>);
    use super::*;

    /// Builds a PZM1 file in memory from (in, out, activation, weights, bias) layers.
    fn build(input_dim: u32, layers: &[TestLayer]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&VERSION.to_le_bytes());
        out.extend_from_slice(&(layers.len() as u32).to_le_bytes());
        out.extend_from_slice(&input_dim.to_le_bytes());
        for (in_dim, out_dim, act, weights, bias) in layers {
            out.extend_from_slice(&in_dim.to_le_bytes());
            out.extend_from_slice(&out_dim.to_le_bytes());
            out.extend_from_slice(&act.to_le_bytes());
            for w in weights {
                out.extend_from_slice(&w.to_le_bytes());
            }
            for b in bias {
                out.extend_from_slice(&b.to_le_bytes());
            }
        }
        out
    }

    #[test]
    fn forward_matches_hand_computed_result() {
        // y = relu(W1 x + b1), then z = W2 y + b2, with W1 = [[1, -1], [2, 0]].
        let bytes = build(
            2,
            &[
                (2, 2, 1, vec![1.0, -1.0, 2.0, 0.0], vec![0.5, 0.0]),
                (2, 1, 0, vec![3.0, 1.0], vec![-1.0]),
            ],
        );
        let mlp = Mlp::parse(&bytes).expect("valid file");
        assert_eq!(mlp.input_dim(), 2);
        assert_eq!(mlp.output_dim(), 1);
        // x = (1, 2): W1 x + b1 = (1 - 2 + 0.5, 2) = (-0.5, 2); relu -> (0, 2).
        // z = 3*0 + 1*2 - 1 = 1.
        let out = mlp.forward(&[1.0, 2.0]).expect("forward");
        assert_eq!(out.len(), 1);
        assert!((out[0] - 1.0).abs() < 1e-6, "got {}", out[0]);
    }

    #[test]
    fn rejects_bad_magic_and_version() {
        let mut bytes = build(1, &[(1, 1, 0, vec![1.0], vec![0.0])]);
        bytes[0] = b'X';
        assert_eq!(Mlp::parse(&bytes), Err(PzmError::BadMagic));

        let mut bytes = build(1, &[(1, 1, 0, vec![1.0], vec![0.0])]);
        bytes[4] = 2;
        assert_eq!(Mlp::parse(&bytes), Err(PzmError::UnsupportedVersion(2)));
    }

    #[test]
    fn rejects_truncated_and_trailing_data() {
        let bytes = build(1, &[(1, 1, 0, vec![1.0], vec![0.0])]);
        assert_eq!(
            Mlp::parse(&bytes[..bytes.len() - 1]),
            Err(PzmError::Truncated)
        );

        let mut extra = bytes.clone();
        extra.push(0);
        assert_eq!(Mlp::parse(&extra), Err(PzmError::TrailingBytes(1)));
    }

    #[test]
    fn rejects_mismatched_layer_chain_and_bad_activation() {
        let bytes = build(2, &[(3, 1, 0, vec![1.0, 1.0, 1.0], vec![0.0])]);
        assert!(matches!(Mlp::parse(&bytes), Err(PzmError::BadShape(_))));

        let bytes = build(1, &[(1, 1, 7, vec![1.0], vec![0.0])]);
        assert_eq!(Mlp::parse(&bytes), Err(PzmError::BadActivation(7)));
    }

    #[test]
    fn rejects_wrong_input_length() {
        let bytes = build(2, &[(2, 1, 0, vec![1.0, 1.0], vec![0.0])]);
        let mlp = Mlp::parse(&bytes).expect("valid");
        assert_eq!(
            mlp.forward(&[1.0]),
            Err(PzmError::InputLength {
                expected: 2,
                got: 1
            })
        );
    }
}
