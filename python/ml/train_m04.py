"""Trains M4, the chromatic calibrator, and exports it for the Rust ZOI runtime.

Input: the four pilot patches of one tile, each as six raw values in the order the
app packs them: [intended L, a, b, received r, g, b], received channels in [0, 1].

Output (14 values): the 3 x 4 CIELAB affine map (row-major, 12 values, applied as
labOut = M * [L, a, b, 1]), the residual CIEDE2000 after that map on the usable
pilots, and the count of usable pilots.

Training target. Four pilots cannot pin down a 12-parameter affine map, so a
least-squares fit to the pilots alone is exactly determined and fits noise. The
target here is the oracle affine: a fit over 48 random colours pushed through the
same simulated camera, with no noise and no occlusion. The network sees only the
four noisy, sometimes corrupted pilots and has to estimate that map, so it must
learn to reject corrupted pilots and to average noise away.

Intended colours are the codec's own palette, read from core/src/cgg.rs.

Artifacts (under --out):
    m04_calibrator.bin   PZS1 weights
    m04_report.json      validation results, with the baselines
    m04_vectors.json     reference inputs and outputs for the Rust tests
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np

from protonp_ml import colour, pzm

PILOTS = 4  # pilot patches per tile (the first four codec colours)
IN_DIM = 6
OUT_DIM = 14
DENSE = 48  # random colours per sample for the oracle fit
RIDGE = 1e-6


def _solve_affine(design: np.ndarray, target: np.ndarray, weights: np.ndarray) -> np.ndarray:
    """Weighted least squares: design (n, k, 4), target (n, k, 3) -> affine (n, 3, 4)."""
    weighted = design * weights[..., None]
    gram = np.einsum("nki,nkj->nij", weighted, design) + RIDGE * np.eye(4)[None]
    rhs = np.einsum("nki,nkj->nij", weighted, target)
    coeffs = np.linalg.solve(gram, rhs)  # (n, 4, 3)
    return np.transpose(coeffs, (0, 2, 1))


def simulate(n: int, rng: np.random.Generator) -> dict[str, np.ndarray]:
    """Generates n tiles of pilots with their oracle calibration targets."""
    palette = colour.codec_palette_srgb()[:PILOTS]  # (4, 3) sRGB in [0, 1]
    lab_pilot = colour.srgb_to_lab(palette)  # (4, 3) intended CIELAB

    gain = rng.uniform(0.7, 1.3, size=(n, 1, 3))
    bias = rng.uniform(-0.1, 0.1, size=(n, 1, 3))
    gamma = rng.uniform(0.8, 1.25, size=(n, 1, 1))
    crosstalk = np.eye(3)[None] + rng.normal(0.0, 0.05, size=(n, 3, 3))
    noise = rng.uniform(0.0, 0.03, size=(n, 1, 1))

    def camera(c: np.ndarray) -> np.ndarray:
        mixed = np.einsum("nkj,nij->nki", c, crosstalk)
        return np.clip(np.clip(mixed, 0.0, 1.0) ** gamma * gain + bias, 0.0, 1.0)

    # Pilots: the palette through the camera, with noise and corrupted patches.
    base = np.broadcast_to(palette[None], (n, PILOTS, 3))
    received = camera(base)
    received = np.clip(received + rng.normal(0.0, 1.0, size=received.shape) * noise, 0.0, 1.0)
    corrupt = rng.random((n, PILOTS)) < 0.15
    random_colour = rng.uniform(0.0, 1.0, size=(n, PILOTS, 3))
    received = np.where(corrupt[..., None], random_colour, received)
    usable = (~corrupt).astype(np.float64)

    # Oracle affine: dense random colours through the same camera, no noise.
    dense_true = rng.uniform(0.0, 1.0, size=(n, DENSE, 3))
    dense_rec = camera(dense_true)
    dense_design = np.concatenate([colour.srgb_to_lab(dense_rec),
                                   np.ones((n, DENSE, 1))], axis=2)
    oracle = _solve_affine(dense_design, colour.srgb_to_lab(dense_true),
                           np.ones((n, DENSE)))

    # Residual and usable-count targets, evaluated on the pilots with the oracle map.
    rec_lab = colour.srgb_to_lab(received)
    design = np.concatenate([rec_lab, np.ones((n, PILOTS, 1))], axis=2)
    lab_true = np.broadcast_to(lab_pilot[None], (n, PILOTS, 3))
    fitted = np.einsum("npi,nji->npj", design, oracle)
    de = colour.delta_e00(fitted, lab_true)
    count = usable.sum(axis=1)
    residual = (de * usable).sum(axis=1) / np.maximum(count, 1.0)

    # Baseline: the pilot-only least-squares fit, with the same ridge as above.
    ls_affine = _solve_affine(design, lab_true, usable)
    too_few = count < 3
    identity = np.concatenate([np.eye(3), np.zeros((3, 1))], axis=1)
    ls_affine = np.where(too_few[:, None, None], identity[None], ls_affine)

    features = np.concatenate([np.broadcast_to(lab_pilot[None], (n, PILOTS, 3)), received],
                              axis=2).astype(np.float32)  # (n, 4, 6), packed order
    targets = np.concatenate([oracle.reshape(n, 12), residual[:, None], count[:, None]],
                             axis=1).astype(np.float32)  # (n, 14)

    return {
        "x": features,
        "y": targets,
        "ls_affine": ls_affine,
        "usable": usable,
        "lab_true": lab_true,
        "rec_lab": rec_lab,
    }


def _corrected_de(affine: np.ndarray, rec_lab: np.ndarray, lab_true: np.ndarray,
                  usable: np.ndarray) -> float:
    """Median over tiles of the mean CIEDE2000 on usable pilots after correction."""
    design = np.concatenate([rec_lab, np.ones((len(rec_lab), PILOTS, 1))], axis=2)
    corrected = np.einsum("npi,nji->npj", design, affine)
    de = colour.delta_e00(corrected, lab_true)
    per_tile = (de * usable).sum(axis=1) / np.maximum(usable.sum(axis=1), 1.0)
    return float(np.median(per_tile))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--vectors", type=Path, required=True)
    parser.add_argument("--train", type=int, default=200_000)
    parser.add_argument("--val", type=int, default=20_000)
    parser.add_argument("--epochs", type=int, default=80)
    parser.add_argument("--seed", type=int, default=20261129)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    train = simulate(args.train, np.random.default_rng(args.seed))
    val = simulate(args.val, np.random.default_rng(args.seed + 1))

    # Standardise inputs and targets. Both statistics are folded into the exported network.
    x_flat = train["x"].reshape(-1, IN_DIM)
    x_mean = x_flat.mean(axis=0)
    x_std = x_flat.std(axis=0) + 1e-6
    x_train = (train["x"] - x_mean) / x_std
    x_val = (val["x"] - x_mean) / x_std
    y_mean = train["y"].mean(axis=0)
    y_std = train["y"].std(axis=0) + 1e-6
    y_train = (train["y"] - y_mean) / y_std
    y_val = (val["y"] - y_mean) / y_std

    inputs = tf.keras.Input(shape=(PILOTS, IN_DIM))
    phi = tf.keras.layers.TimeDistributed(tf.keras.layers.Dense(64, activation="relu"))(inputs)
    phi = tf.keras.layers.TimeDistributed(tf.keras.layers.Dense(64, activation="relu"))(phi)
    pooled = tf.keras.layers.GlobalAveragePooling1D()(phi)
    rho = tf.keras.layers.Dense(64, activation="relu")(pooled)
    rho = tf.keras.layers.Dense(64, activation="relu")(rho)
    outputs = tf.keras.layers.Dense(OUT_DIM)(rho)
    model = tf.keras.Model(inputs, outputs)
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3), loss="mse")
    history = model.fit(
        x_train, y_train,
        validation_data=(x_val, y_val),
        epochs=args.epochs, batch_size=512, shuffle=True,
        callbacks=[
            tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", patience=5, factor=0.5),
            tf.keras.callbacks.EarlyStopping(monitor="val_loss", patience=12,
                                             restore_best_weights=True),
        ],
        verbose=0,
    )

    # Export. Raw packed inputs go in and raw targets come out.
    dense_layers = [layer for layer in model.layers if isinstance(layer, tf.keras.layers.Dense)]
    time_layers = [layer.layer for layer in model.layers
                   if isinstance(layer, tf.keras.layers.TimeDistributed)]
    phi_layers = [
        pzm.fold_input_affine(pzm.from_keras_dense(*time_layers[0].get_weights(), "relu"),
                              x_mean, x_std),
        pzm.from_keras_dense(*time_layers[1].get_weights(), "relu"),
    ]
    rho_layers = [
        pzm.from_keras_dense(*dense_layers[0].get_weights(), "relu"),
        pzm.from_keras_dense(*dense_layers[1].get_weights(), "relu"),
        pzm.fold_output_affine(pzm.from_keras_dense(*dense_layers[2].get_weights(), "linear"),
                               y_std, y_mean),
    ]
    phi_bytes = pzm.encode_pzm(IN_DIM, phi_layers)
    rho_bytes = pzm.encode_pzm(64, rho_layers)
    args.out.mkdir(parents=True, exist_ok=True)
    size = pzm.write_pzs(args.out / "m04_calibrator.bin", phi_bytes, rho_bytes)

    # Export check: the NumPy reader of the file must reproduce Keras on validation inputs.
    data = (args.out / "m04_calibrator.bin").read_bytes()
    keras_pred = model.predict(x_val, verbose=0) * y_std + y_mean
    sample = min(256, len(val["x"]))
    exported = np.stack([pzm.forward_set(data, val["x"][i]) for i in range(sample)])
    export_error = float(np.abs(exported - keras_pred[:sample]).max())
    if export_error > 1e-2:
        raise RuntimeError(f"exported weights disagree with Keras (max error {export_error})")

    # Accuracy: learned affine against the oracle, the pilot least squares, and no correction.
    pred_affine = keras_pred[:, :12].reshape(-1, 3, 4)
    oracle_affine = val["y"][:, :12].reshape(-1, 3, 4)
    affine_mae = float(np.abs(pred_affine - oracle_affine).mean())
    residual_mae = float(np.abs(keras_pred[:, 12] - val["y"][:, 12]).mean())
    count_acc = float((np.rint(keras_pred[:, 13]) == val["y"][:, 13]).mean())
    identity = np.concatenate([np.eye(3), np.zeros((3, 1))], axis=1)[None].repeat(len(val["x"]), 0)
    report = {
        "pilots_per_tile": PILOTS,
        "weights_bytes": size,
        "train_tiles": args.train,
        "val_tiles": args.val,
        "epochs_run": len(history.history["loss"]),
        "val_affine_mae_vs_oracle": affine_mae,
        "val_residual_mae": residual_mae,
        "val_usable_count_accuracy": count_acc,
        "median_de00_uncorrected": _corrected_de(identity, val["rec_lab"], val["lab_true"],
                                                 val["usable"]),
        "median_de00_pilot_least_squares": _corrected_de(val["ls_affine"], val["rec_lab"],
                                                         val["lab_true"], val["usable"]),
        "median_de00_learned": _corrected_de(pred_affine, val["rec_lab"], val["lab_true"],
                                             val["usable"]),
        "median_de00_oracle": _corrected_de(oracle_affine, val["rec_lab"], val["lab_true"],
                                            val["usable"]),
        "export_max_error": export_error,
    }
    (args.out / "m04_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    vectors = {
        "model": "m04_calibrator.bin",
        "cases": [
            {
                "input": [round(float(v), 6) for v in val["x"][i].reshape(-1)],
                "outputs": [round(float(v), 5) for v in pzm.forward_set(data, val["x"][i])],
            }
            for i in range(4)
        ],
    }
    args.vectors.parent.mkdir(parents=True, exist_ok=True)
    args.vectors.write_text(json.dumps(vectors))


if __name__ == "__main__":
    main()
