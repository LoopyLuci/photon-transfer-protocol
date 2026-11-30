//! Checks the Rust M5 runtime against NumPy logits exported by `python/ml/train_m05.py`.
//!
//! Set `PROTONP_ML_MODELS` to the directory that holds `m05_classifier_f32.bin`.
//! Without it the test prints a note and passes, so plain `cargo test` works
//! on a machine with no trained models. The local CI models stage sets the variable.

use std::path::PathBuf;

use photonp_core::ml::classifier::SymbolClassifier;
use photonp_core::ml::pzm::Mlp;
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
fn m05_matches_numpy_reference() {
    let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
        eprintln!("PROTONP_ML_MODELS not set; skipping the M05 reference check");
        return;
    };
    let fixture_path =
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ml/m05_vectors.json");
    let fixture: Value =
        serde_json::from_str(&std::fs::read_to_string(&fixture_path).expect("fixture"))
            .expect("fixture is JSON");
    let model_name = fixture["model"].as_str().expect("model name");
    let weights = std::fs::read(PathBuf::from(dir).join(model_name)).expect("model file");

    let mlp = Mlp::parse(&weights).expect("valid PZM1 file");
    assert_eq!(
        mlp.output_dim(),
        64,
        "M05 has one output per Dense64 symbol"
    );

    let classifier = SymbolClassifier::new(&weights, 64, 1.0).expect("classifier loads");
    for case in fixture["cases"].as_array().expect("cases") {
        let input = floats(&case["input"]);
        let expected = floats(&case["logits"]);
        assert_eq!(input.len(), classifier.input_len());

        let got = mlp.forward(&input).expect("forward");
        assert_eq!(got.len(), expected.len());
        for (g, e) in got.iter().zip(&expected) {
            assert!((g - e).abs() < 1e-3, "logit {g} differs from NumPy {e}");
        }

        let probabilities = classifier.probabilities(&input).expect("probabilities");
        let sum: f32 = probabilities.iter().sum();
        assert!((sum - 1.0).abs() < 1e-4, "probabilities sum to {sum}");
    }
}
