"""Trains M10, the motor synchroniser policy, and exports it for the Rust ZOI runtime.

Input (raw, in this order): camera fps, decode rate in [0, 1], blur sigma in px,
current rotation in Hz.
Output: target rotation in Hz. The runtime clamps it to the face-rate rule
(FACES_PER_REVOLUTION * hz <= camera fps), so the bound holds whatever the network says.

Target. The policy is distilled from a model-based optimiser rather than learned by
reinforcement learning, which is the IDEA.txt "safer alternative" for a physical
motor. For each state the teacher picks the rotation that maximises

    utility(hz) = faces * hz * p_decode(hz) - slew_penalty * |hz - current|

over the feasible range, where the decode probability falls as motion blur grows
with rotation speed, and the blur tolerance depends on the observed decode rate.

Artifacts (under --out):
    m10_motor_policy.bin   PZM1 weights
    m10_report.json        agreement with the teacher and safety statistics
    m10_vectors.json       reference inputs and raw outputs for the Rust tests
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np

FACES = 12.0  # FACES_PER_REVOLUTION in core/src/ml/motor.rs
MIN_HZ = 0.05  # MIN_HZ in core/src/ml/motor.rs
MAX_HZ = 1.5  # MAX_HZ in core/src/ml/motor.rs
BLUR_PER_HZ = 4.0  # px of extra motion blur per Hz of rotation
SLEW_PENALTY = 0.15
GRID = np.linspace(MIN_HZ, MAX_HZ, 146)


def decode_probability(blur_px: np.ndarray, decode_rate: np.ndarray) -> np.ndarray:
    """Probability a face decodes, given blur and the recent decode rate."""
    threshold = 1.0 + 2.0 * decode_rate
    return 1.0 / (1.0 + np.exp((blur_px - threshold) / 0.5))


def teacher(camera_fps, decode_rate, blur_px, current_hz) -> np.ndarray:
    """Optimal rotation for each state, by grid search over the feasible range."""
    camera_fps = np.asarray(camera_fps, dtype=np.float64)
    limit = np.minimum(MAX_HZ, camera_fps / FACES)
    hz = GRID[None, :]  # (1, G)
    blur = blur_px[:, None] + BLUR_PER_HZ * hz
    p = decode_probability(blur, decode_rate[:, None])
    utility = FACES * hz * p - SLEW_PENALTY * np.abs(hz - current_hz[:, None])
    feasible = hz <= limit[:, None] + 1e-9
    utility = np.where(feasible, utility, -np.inf)
    best = np.argmax(utility, axis=1)
    chosen = GRID[best]
    # With no feasible grid point (very slow cameras), the minimum is the best we can do.
    return np.where(np.isfinite(utility).any(axis=1), chosen, MIN_HZ)


def sample_states(n: int, rng: np.random.Generator):
    camera_fps = rng.uniform(6.0, 60.0, size=n)
    decode_rate = rng.uniform(0.0, 1.0, size=n)
    blur_px = rng.uniform(0.0, 6.0, size=n)
    current_hz = rng.uniform(MIN_HZ, MAX_HZ, size=n)
    x = np.stack([camera_fps, decode_rate, blur_px, current_hz], axis=1).astype(np.float32)
    y = teacher(camera_fps, decode_rate, blur_px, current_hz).astype(np.float32)
    return x, y


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--vectors", type=Path, required=True)
    parser.add_argument("--train", type=int, default=300_000)
    parser.add_argument("--val", type=int, default=30_000)
    parser.add_argument("--epochs", type=int, default=60)
    parser.add_argument("--seed", type=int, default=20261129)
    args = parser.parse_args()

    import tensorflow as tf

    from protonp_ml import pzm

    tf.keras.utils.set_random_seed(args.seed)
    x_train, y_train = sample_states(args.train, np.random.default_rng(args.seed))
    x_val, y_val = sample_states(args.val, np.random.default_rng(args.seed + 1))

    x_mean = x_train.mean(axis=0)
    x_std = x_train.std(axis=0) + 1e-6
    y_mean = float(y_train.mean())
    y_std = float(y_train.std() + 1e-6)

    inputs = tf.keras.Input(shape=(4,))
    h = tf.keras.layers.Dense(32, activation="relu")(inputs)
    h = tf.keras.layers.Dense(32, activation="relu")(h)
    outputs = tf.keras.layers.Dense(1)(h)
    model = tf.keras.Model(inputs, outputs)
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3), loss="mse")
    model.fit(
        (x_train - x_mean) / x_std, (y_train - y_mean) / y_std,
        validation_data=((x_val - x_mean) / x_std, (y_val - y_mean) / y_std),
        epochs=args.epochs, batch_size=512, shuffle=True,
        callbacks=[
            tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", patience=4, factor=0.5),
            tf.keras.callbacks.EarlyStopping(monitor="val_loss", patience=10,
                                             restore_best_weights=True),
        ],
        verbose=0,
    )

    dense = [layer for layer in model.layers if isinstance(layer, tf.keras.layers.Dense)]
    layers = [
        pzm.fold_input_affine(pzm.from_keras_dense(*dense[0].get_weights(), "relu"),
                              x_mean, x_std),
        pzm.from_keras_dense(*dense[1].get_weights(), "relu"),
        pzm.fold_output_affine(pzm.from_keras_dense(*dense[2].get_weights(), "linear"),
                               np.array([y_std]), np.array([y_mean])),
    ]
    args.out.mkdir(parents=True, exist_ok=True)
    size = pzm.write_pzm(args.out / "m10_motor_policy.bin", 4, layers)
    data = (args.out / "m10_motor_policy.bin").read_bytes()

    raw = np.array([pzm.forward(data, x)[0] for x in x_val[:2000]])
    keras_raw = model.predict((x_val[:2000] - x_mean) / x_std, verbose=0)[:, 0] * y_std + y_mean
    max_export_error = float(np.abs(raw - keras_raw).max())
    if max_export_error > 1e-3:
        raise RuntimeError(f"exported weights disagree with Keras (max error {max_export_error})")

    # Safety and accuracy on validation states, after the runtime clamp.
    limit = np.clip(x_val[:, 0] / FACES, MIN_HZ, MAX_HZ)
    raw_all = np.array([pzm.forward(data, x)[0] for x in x_val])
    clamped = np.clip(raw_all, MIN_HZ, np.maximum(limit, MIN_HZ))
    report = {
        "train_states": args.train,
        "val_states": args.val,
        "weights_bytes": size,
        "val_mae_hz_vs_teacher_raw": float(np.abs(raw_all - y_val).mean()),
        "val_mae_hz_vs_teacher_clamped": float(np.abs(clamped - y_val).mean()),
        "raw_outputs_above_face_rate_limit": float((raw_all > limit + 1e-6).mean()),
        "teacher_mean_hz": float(y_val.mean()),
        "export_max_error": max_export_error,
    }
    (args.out / "m10_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    rng = np.random.default_rng(args.seed + 2)
    picks = rng.choice(len(x_val), size=6, replace=False)
    vectors = {
        "model": "m10_motor_policy.bin",
        "cases": [
            {
                "input": [round(float(v), 6) for v in x_val[i]],
                "output": round(float(pzm.forward(data, x_val[i])[0]), 6),
            }
            for i in picks
        ],
    }
    args.vectors.parent.mkdir(parents=True, exist_ok=True)
    args.vectors.write_text(json.dumps(vectors))


if __name__ == "__main__":
    main()
