//! Luby-transform (LT) fountain code with a robust soliton degree distribution.
//!
//! The neighbourhood of every packet is derived from its sequence number
//! alone, so the decoder reconstructs the encoder's equations without any of
//! them appearing on the wire.

/// Domain separator mixed into every packet seed.
const DOMAIN: u64 = 0x5054_4C54_0000_0001;

/// Robust soliton parameters (Luby, 2002): `C` scales the spike and `DELTA`
/// bounds the probability that decoding fails.
const C: f64 = 0.1;
const DELTA: f64 = 0.5;

/// Deterministic 64-bit generator (SplitMix64).
///
/// Its output sequence is part of the wire contract: changing it breaks
/// decoding of transfers encoded by an older build.
pub struct SplitMix64 {
    state: u64,
}

impl SplitMix64 {
    /// Creates a generator seeded with `seed`.
    pub fn new(seed: u64) -> Self {
        Self { state: seed }
    }

    /// Returns the next 64-bit value.
    pub fn next_u64(&mut self) -> u64 {
        self.state = self.state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.state;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }

    /// Returns a value uniformly distributed in `[0, 1)`.
    pub fn next_unit(&mut self) -> f64 {
        (self.next_u64() >> 11) as f64 / (1u64 << 53) as f64
    }
}

/// Returns the cumulative robust-soliton distribution for `k` source symbols.
///
/// Entry `i` is `P(degree <= i + 1)`, so the last entry is (approximately) 1.
pub fn degree_cdf(k: usize) -> Vec<f64> {
    if k <= 1 {
        return vec![1.0];
    }
    let kf = k as f64;
    let r = C * (kf / DELTA).ln() * kf.sqrt();
    let spike = (kf / r).floor();

    // Ideal soliton: rho(1) = 1/k, rho(d) = 1 / (d (d - 1)).
    let mut mass = vec![0.0_f64; k];
    mass[0] = 1.0 / kf;
    for d in 2..=k {
        let df = d as f64;
        mass[d - 1] = 1.0 / (df * (df - 1.0));
    }

    // Robust correction tau(d).
    for d in 1..=k {
        let df = d as f64;
        if df < spike {
            mass[d - 1] += r / (kf * df);
        } else if df == spike {
            mass[d - 1] += r * (r / DELTA).ln().max(0.0) / kf;
        }
    }

    let total: f64 = mass.iter().sum();
    let mut acc = 0.0;
    mass.iter()
        .map(|m| {
            acc += m / total;
            acc
        })
        .collect()
}

/// Maps a uniform sample `u` in `[0, 1)` to a degree using `cdf`.
pub fn sample_degree(cdf: &[f64], u: f64) -> usize {
    let index = cdf.partition_point(|&c| c <= u);
    (index + 1).min(cdf.len())
}

/// Returns the sorted, distinct source-symbol indices XOR-ed into packet `seq`.
///
/// `k` must be at least 1 and `cdf` must be `degree_cdf(k)`.
pub fn neighbours(seq: u32, k: usize, cdf: &[f64]) -> Vec<usize> {
    let mut rng = SplitMix64::new(DOMAIN ^ u64::from(seq));
    let degree = sample_degree(cdf, rng.next_unit());
    let mut taken = vec![false; k];
    let mut chosen = Vec::with_capacity(degree);
    while chosen.len() < degree {
        let index = (rng.next_u64() % k as u64) as usize;
        if !taken[index] {
            taken[index] = true;
            chosen.push(index);
        }
    }
    chosen.sort_unstable();
    chosen
}

/// XORs `src` into `dst`. Both slices must have the same length.
pub fn xor_into(dst: &mut [u8], src: &[u8]) {
    for (d, s) in dst.iter_mut().zip(src) {
        *d ^= s;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cdf_is_monotonic_and_ends_at_one() {
        for k in [1, 2, 3, 8, 64, 500] {
            let cdf = degree_cdf(k);
            assert_eq!(cdf.len(), k);
            assert!(cdf.windows(2).all(|w| w[0] <= w[1]), "k={k}");
            assert!((cdf[k - 1] - 1.0).abs() < 1e-9, "k={k}");
        }
    }

    #[test]
    fn neighbours_are_deterministic_distinct_and_in_range() {
        let k = 32;
        let cdf = degree_cdf(k);
        for seq in 0..200 {
            let first = neighbours(seq, k, &cdf);
            assert_eq!(first, neighbours(seq, k, &cdf));
            assert!(!first.is_empty());
            assert!(first.iter().all(|&i| i < k));
            assert!(first.windows(2).all(|w| w[0] < w[1]));
        }
    }

    #[test]
    fn xor_is_its_own_inverse() {
        let mut dst = vec![0b1010_1010u8; 4];
        let src = [1u8, 2, 3, 4];
        xor_into(&mut dst, &src);
        xor_into(&mut dst, &src);
        assert_eq!(dst, vec![0b1010_1010u8; 4]);
    }
}
