"""Trains M11, the channel state estimator, and exports PZM1 weights for the runtime.

Input: a window of WINDOW consecutive frames. Each frame gives FEATURES measurements in
this order: blur sigma (px), colour residual (dE00), SNR (dB), erasure indicator (0 or 1),
decode indicator (1 - erasure), perspective (deg).
Output: the channel state at the last frame, in the order of the app's ChannelState
fields: blur sigma (px), colour shift (dE00), perspective (deg), SNR (dB),
erasure rate, recent decode rate.

Data. A latent channel state drifts as a bounded random walk. Each frame's
measurements are that state plus Gaussian noise, and each frame's erasure is a
Bernoulli draw whose probability rises with blur and colour shift, which is how
blur causes decode failures on the real channel. The erasure indicator and decode
indicator are the only per-frame decode outcomes the estimator sees.

This is a window MLP rather than the transformer or GRU in IDEA.txt. The window is
short and fixed, so a dense network over the flattened window captures the same
information at a fraction of the cost. A recurrent model can replace it later.

Artifacts (under --out):
    m11_channel_state.bin   PZM1 weights
    m11_report.json         per-output error against the window-mean baseline
    m11_vectors.json        reference inputs and outputs for the Kotlin/Rust tests
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np

WINDOW = 8
FEATURES = 6
TARGETS = 6  # blur, colour, perspective, snr, erasure, decode rate
BLUR_RANGE = (0.0, 3.0)
COLOUR_RANGE = (0.0, 15.0)
SNR_RANGE = (10.0, 40.0)
PERSP_RANGE = (0.0, 30.0)


def erasure_probability(blur: np.ndarray, colour: np.ndarray) -> np.ndarray:
    """Per-frame erasure probability as a function of the latent channel."""
    return 0.5 / (1.0 + np.exp(-(1.4 * blur + 0.08 * colour - 2.6)))


def sample_sequences(n: int, rng: np.random.Generator):
    blur = rng.uniform(*BLUR_RANGE, size=n)
    colour = rng.uniform(*COLOUR_RANGE, size=n)
    snr = rng.uniform(*SNR_RANGE, size=n)
    persp = rng.uniform(*PERSP_RANGE, size=n)
    x = np.zeros((n, WINDOW, FEATURES), dtype=np.float32)
    for t in range(WINDOW):
        if t > 0:
            blur = np.clip(blur + rng.normal(0.0, 0.05, size=n), *BLUR_RANGE)
            colour = np.clip(colour + rng.normal(0.0, 0.3, size=n), *COLOUR_RANGE)
            snr = np.clip(snr + rng.normal(0.0, 0.5, size=n), *SNR_RANGE)
            persp = np.clip(persp + rng.normal(0.0, 0.3, size=n), *PERSP_RANGE)
        erasure_p = erasure_probability(blur, colour)
        erased = (rng.random(n) < erasure_p).astype(np.float32)
        x[:, t, 0] = blur + rng.normal(0.0, 0.15, size=n)
        x[:, t, 1] = colour + rng.normal(0.0, 0.8, size=n)
        x[:, t, 2] = snr + rng.normal(0.0, 1.5, size=n)
        x[:, t, 3] = erased
        x[:, t, 4] = 1.0 - erased
        x[:, t, 5] = persp + rng.normal(0.0, 1.5, size=n)
    # Latent state at the last frame is the target.
    y = np.stack([blur, colour, persp, snr, erasure_probability(blur, colour),
                  1.0 - erasure_probability(blur, colour)], axis=1).astype(np.float32)
    return x.reshape(n, WINDOW * FEATURES), y


def window_mean_baseline(x: np.ndarray) -> np.ndarray:
    """Predicts each target as the mean of the matching observation over the window."""
    frames = x.reshape(len(x), WINDOW, FEATURES)
    blur = frames[:, :, 0].mean(axis=1)
    colour = frames[:, :, 1].mean(axis=1)
    persp = frames[:, :, 5].mean(axis=1)
    snr = frames[:, :, 2].mean(axis=1)
    erasure = frames[:, :, 3].mean(axis=1)
    decode = frames[:, :, 4].mean(axis=1)
    return np.stack([blur, colour, persp, snr, erasure, decode], axis=1)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--vectors", type=Path, required=True)
    parser.add_argument("--train", type=int, default=200_000)
    parser.add_argument("--val", type=int, default=20_000)
    parser.add_argument("--epochs", type=int, default=60)
    parser.add_argument("--seed", type=int, default=20261129)
    args = parser.parse_args()

    import tensorflow as tf

    from protonp_ml import pzm

    tf.keras.utils.set_random_seed(args.seed)
    x_train, y_train = sample_sequences(args.train, np.random.default_rng(args.seed))
    x_val, y_val = sample_sequences(args.val, np.random.default_rng(args.seed + 1))
    x_mean = x_train.mean(axis=0)
    x_std = x_train.std(axis=0) + 1e-6
    y_mean = y_train.mean(axis=0)
    y_std = y_train.std(axis=0) + 1e-6

    inputs = tf.keras.Input(shape=(WINDOW * FEATURES,))
    h = tf.keras.layers.Dense(64, activation="relu")(inputs)
    h = tf.keras.layers.Dense(64, activation="relu")(h)
    outputs = tf.keras.layers.Dense(TARGETS)(h)
    model = tf.keras.Model(inputs, outputs)
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3), loss="mse")
    model.fit(
        (x_train - x_mean) / x_std, (y_train - y_mean) / y_std,
        validation_data=((x_val - x_mean) / x_std, (y_val - y_mean) / y_std),
        epochs=args.epochs, batch_size=512, shuffle=True,
        callbacks=[
            tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", patience=5, factor=0.5),
            tf.keras.callbacks.EarlyStopping(monitor="val_loss", patience=12,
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
                               y_std, y_mean),
    ]
    args.out.mkdir(parents=True, exist_ok=True)
    path = args.out / "m11_channel_state.bin"
    size = pzm.write_pzm(path, WINDOW * FEATURES, layers)
    data = path.read_bytes()

    raw = np.array([pzm.forward(data, x) for x in x_val])
    keras_raw = model.predict((x_val - x_mean) / x_std, verbose=0) * y_std + y_mean
    export_error = float(np.abs(raw - keras_raw).max())
    if export_error > 1e-3:
        raise RuntimeError(f"exported weights disagree with Keras (max error {export_error})")

    baseline = window_mean_baseline(x_val)
    names = ["blur_sigma_px", "colour_de00", "perspective_deg", "snr_db", "erasure_rate",
             "decode_rate"]
    report = {
        "train_sequences": args.train,
        "val_sequences": args.val,
        "window": WINDOW,
        "weights_bytes": size,
        "export_max_error": export_error,
        "mae_model": {n: float(v) for n, v in zip(names, np.abs(raw - y_val).mean(axis=0))},
        "mae_window_mean": {n: float(v) for n, v in zip(names, np.abs(baseline - y_val).mean(axis=0))},
    }
    (args.out / "m11_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    rng = np.random.default_rng(args.seed + 2)
    picks = rng.choice(len(x_val), size=6, replace=False)
    vectors = {
        "model": "m11_channel_state.bin",
        "cases": [
            {
                "input": [float(v) for v in x_val[i]],
                "output": [float(v) for v in pzm.forward(data, x_val[i])],
            }
            for i in picks
        ],
    }
    args.vectors.parent.mkdir(parents=True, exist_ok=True)
    args.vectors.write_text(json.dumps(vectors, indent=1))


if __name__ == "__main__":
    main()
