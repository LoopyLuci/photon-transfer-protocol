//! Checks the Rust M4 runtime against NumPy outputs exported by `python/ml/train_m04.py`.
//!
//! Set `PROTONP_ML_MODELS` to the directory that holds `m04_calibrator.bin`.
//! Without it the test prints a note and passes, so plain `cargo test` works
//! on a machine with no trained models. The local CI models stage sets the variable.

use std::path::PathBuf;

use photonp_core::ml::deepsets::DeepSets;
use serde_json::Value;

fn floats(value: &Value) -> Vec<f32> {
    value
        .as_array()
        .expect("array of numbers")
        .iter()
        .map(|v| v.as_f64().expect("number") as f32)
        .collect()
}

#[test]
fn m04_matches_numpy_reference() {
    let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
        eprintln!("PROTONP_ML_MODELS not set; skipping the M04 reference check");
        return;
    };
    let fixture_path =
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ml/m04_vectors.json");
    let fixture: Value =
        serde_json::from_str(&std::fs::read_to_string(&fixture_path).expect("fixture"))
            .expect("fixture is JSON");
    let model_name = fixture["model"].as_str().expect("model name");
    let weights = std::fs::read(PathBuf::from(dir).join(model_name)).expect("model file");

    let net = DeepSets::parse(&weights).expect("valid PZS1 file");
    assert_eq!(net.element_dim(), 6, "one pilot is six packed values");
    assert_eq!(
        net.output_dim(),
        14,
        "12 affine values, residual, usable count"
    );

    for case in fixture["cases"].as_array().expect("cases") {
        let input = floats(&case["input"]);
        let expected = floats(&case["outputs"]);
        let got = net.forward(&input).expect("forward");
        assert_eq!(got.len(), expected.len());
        for (g, e) in got.iter().zip(&expected) {
            assert!((g - e).abs() < 1e-3, "output {g} differs from NumPy {e}");
        }
    }
}
