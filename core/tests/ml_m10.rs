//! Checks the Rust M10 runtime against NumPy outputs exported by `python/ml/train_m10.py`,
//! and checks the face-rate safety bound on the clamped suggestion.
//!
//! Set `PROTONP_ML_MODELS` to the directory that holds `m10_motor_policy.bin`.
//! Without it the test prints a note and passes, so plain `cargo test` works
//! on a machine with no trained models. The local CI models stage sets the variable.

use std::path::PathBuf;

use photonp_core::ml::motor::{MotorPolicy, FACES_PER_REVOLUTION, MIN_HZ};
use photonp_core::ml::pzm::Mlp;
use serde_json::Value;

#[test]
fn m10_matches_numpy_and_respects_face_rate() {
    let Some(dir) = std::env::var_os("PROTONP_ML_MODELS") else {
        eprintln!("PROTONP_ML_MODELS not set; skipping the M10 reference check");
        return;
    };
    let fixture_path =
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ml/m10_vectors.json");
    let fixture: Value =
        serde_json::from_str(&std::fs::read_to_string(&fixture_path).expect("fixture"))
            .expect("fixture is JSON");
    let model_name = fixture["model"].as_str().expect("model name");
    let weights = std::fs::read(PathBuf::from(dir).join(model_name)).expect("model file");

    let mlp = Mlp::parse(&weights).expect("valid PZM1 file");
    let policy = MotorPolicy::new(&weights).expect("loads as a motor policy");

    for case in fixture["cases"].as_array().expect("cases") {
        let input: Vec<f32> = case["input"]
            .as_array()
            .expect("input")
            .iter()
            .map(|v| v.as_f64().expect("number") as f32)
            .collect();
        let expected = case["output"].as_f64().expect("output") as f32;

        let raw = mlp.forward(&input).expect("forward")[0];
        assert!(
            (raw - expected).abs() < 1e-3,
            "raw {raw} differs from NumPy {expected}"
        );

        let (fps, decode, blur, current) = (input[0], input[1], input[2], input[3]);
        let hz = policy.suggest(fps, decode, blur, current).expect("suggest");
        let limit = (fps / FACES_PER_REVOLUTION).clamp(MIN_HZ, 1.5);
        assert!(
            hz >= MIN_HZ && hz <= limit + 1e-6,
            "{hz} Hz breaks the face-rate limit {limit}"
        );
    }
}
