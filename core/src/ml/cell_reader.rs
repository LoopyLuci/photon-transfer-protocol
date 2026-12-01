//! The neural cell reader: M5 classifies one cell of a rectified tile.
//!
//! The classifier reads a 16 × 16 RGB patch and returns a probability for each of
//! the 64 Dense64 symbols. This module turns those probabilities into the symbol
//! and the margin the tile decoder ranks its erasures by.

use super::classifier::SymbolClassifier;

/// The symbol with the highest probability, and the gap between it and the
/// runner-up. `None` when there are fewer than two probabilities or the top
/// index does not fit a symbol.
pub fn top_two(probabilities: &[f32]) -> Option<(u8, f64)> {
    if probabilities.len() < 2 {
        return None;
    }
    let mut best = (f32::NEG_INFINITY, 0usize);
    let mut second = f32::NEG_INFINITY;
    for (index, &p) in probabilities.iter().enumerate() {
        if p > best.0 {
            second = best.0;
            best = (p, index);
        } else if p > second {
            second = p;
        }
    }
    let symbol = u8::try_from(best.1).ok()?;
    Some((symbol, f64::from(best.0 - second)))
}

/// Reads one cell patch with `classifier`. `None` when the classifier rejects the
/// patch, for example one of the wrong length.
pub fn read_cell(classifier: &SymbolClassifier, patch: &[f32]) -> Option<(u8, f64)> {
    top_two(&classifier.probabilities(patch).ok()?)
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;

    use super::*;
    use crate::cgg::{self, Geometry};
    use crate::codec::AlphabetMode;

    #[test]
    fn top_two_picks_the_largest_and_the_gap_to_the_next() {
        let (symbol, margin) = top_two(&[0.1, 0.6, 0.3]).unwrap();
        assert_eq!(symbol, 1);
        assert!((margin - 0.3).abs() < 1e-6);
    }

    #[test]
    fn top_two_needs_two_probabilities() {
        assert_eq!(top_two(&[1.0]), None);
        assert_eq!(top_two(&[]), None);
    }

    /// M5 on every cell of a clean four-ink tile, against the symbols the
    /// deterministic reader reads from it. Needs the trained weights:
    /// set `PROTONP_ML_MODELS` to the folder that holds `m05_classifier_f32.bin`.
    /// Without it the test prints a note and passes.
    #[test]
    fn m05_reads_the_cells_of_a_clean_four_ink_tile() {
        let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
            eprintln!("PROTONP_ML_MODELS not set; skipping the M05 cell check");
            return;
        };
        let weights =
            std::fs::read(PathBuf::from(dir).join("m05_classifier_f32.bin")).expect("M05 weights");
        // Temperature only rescales the probabilities, so it does not change the symbol.
        let classifier = SymbolClassifier::new(&weights, 64, 1.0).expect("M05 loads");

        let geometry = Geometry::DEFAULT;
        let capacity = cgg::payload_capacity(AlphabetMode::Dense64, geometry).unwrap();
        let payload: Vec<u8> = (0..capacity).map(|i| (i * 131 + 7) as u8).collect();
        let image = cgg::encode_tile(&payload, AlphabetMode::Dense64, geometry).unwrap();
        let (truth, _) = cgg::read_symbols_deterministic(&image, geometry);

        let cells = cgg::data_cell_indices(geometry);
        let mut patch = [0f32; cgg::PATCH_LEN];
        let mut correct = 0usize;
        let mut wrong: Vec<(u8, u8)> = Vec::new();
        for (index, &cell) in cells.iter().enumerate() {
            cgg::cell_patch(&image, cell, geometry, &mut patch);
            match read_cell(&classifier, &patch) {
                Some((symbol, _)) if symbol == truth[index] => correct += 1,
                Some((symbol, _)) => wrong.push((truth[index], symbol)),
                None => wrong.push((truth[index], u8::MAX)),
            }
        }
        let accuracy = correct as f64 / cells.len() as f64;
        println!(
            "M05 on a clean four-ink tile: {correct}/{} cells right ({accuracy:.4}); first wrong (true, read): {:?}",
            cells.len(),
            &wrong[..wrong.len().min(8)]
        );
        assert!(
            accuracy >= 0.99,
            "M05 reads {accuracy:.4} of the cells of a clean tile"
        );
    }
}
