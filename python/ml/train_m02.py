"""Trains M2, the tile localiser, and exports an INT8 LiteRT model.

Input: a 224 x 224 RGB camera frame in [-1, 1].
Output: float32[1, 6] = [present logit, cx, cy, cos, sin, scale].
    cx, cy: tile centre as fractions of the frame, in [0, 1].
    cos, sin: orientation of the tile's top edge, from the top-left to the top-right corner.
    scale: tile side as a fraction of the frame side.
The app applies a sigmoid to the presence logit and reads the geometry only where
the tile is present.

Labels come from the channel simulator's placement, so they are exact. The corner
geometry is the tile's own quad, not a bounding box, which gives orientation.

Artifacts (under --out):
    m02_localiser_int8.tflite   INT8 weights and activations, float32 I/O
    m02_report.json             validation metrics
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np

from protonp_ml import lite
from protonp_ml.bn import recalibrate_batchnorm


def load(data_dir: Path, val_fraction: float, seed: int):
    frames = np.load(data_dir / "m02_frames.npy", mmap_mode="r")
    y = np.load(data_dir / "m02_targets.npz")["y"][:, :6].astype(np.float32)
    rng = np.random.default_rng(seed)
    order = rng.permutation(len(y))
    cut = int(len(y) * (1.0 - val_fraction))
    train_idx, val_idx = np.sort(order[:cut]), np.sort(order[cut:])
    return np.asarray(frames[train_idx]), y[train_idx], np.asarray(frames[val_idx]), y[val_idx]


def build_model(tf):
    backbone = tf.keras.applications.MobileNetV3Small(
        input_shape=(224, 224, 3), include_top=False, weights=None, pooling="avg",
        include_preprocessing=False, dropout_rate=0.1)
    x = tf.keras.layers.Dense(128, activation="relu")(backbone.output)
    heads = tf.keras.layers.Dense(6, name="heads")(x)
    return tf.keras.Model(backbone.input, heads, name="m02_localiser")


def loss_terms(tf, pred, y):
    present = y[:, 0]
    bce = tf.nn.sigmoid_cross_entropy_with_logits(labels=present, logits=pred[:, 0])
    geom = tf.abs(pred[:, 1:3] - y[:, 1:3]) + tf.square(pred[:, 3:5] - y[:, 3:5]) \
        + tf.abs(pred[:, 5:6] - y[:, 5:6])
    geom = tf.reduce_sum(geom, axis=1) * present
    return tf.reduce_mean(bce) + 2.0 * tf.reduce_sum(geom) / tf.maximum(tf.reduce_sum(present), 1.0)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--epochs", type=int, default=8)
    parser.add_argument("--batch", type=int, default=64)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--seed", type=int, default=20261130)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    x_train, y_train, x_val, y_val = load(args.data, 0.1, args.seed)
    print(f"train {len(y_train)}, val {len(y_val)}, present {y_train[:, 0].mean():.3f}",
          flush=True)

    def normalise(x):
        return x.astype(np.float32) / 127.5 - 1.0

    model = build_model(tf)
    steps = len(y_train) // args.batch
    schedule = tf.keras.optimizers.schedules.CosineDecay(args.lr, max(1, args.epochs * steps))
    optimiser = tf.keras.optimizers.Adam(learning_rate=schedule)

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            loss = loss_terms(tf, model(xb, training=True), yb)
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    rng = np.random.default_rng(args.seed + 1)
    for epoch in range(args.epochs):
        order = rng.permutation(len(y_train))
        losses = []
        for step in range(steps):
            idx = np.sort(order[step * args.batch:(step + 1) * args.batch])
            losses.append(float(train_step(normalise(x_train[idx]), y_train[idx])))
        # The custom loop leaves batch-norm statistics wrong for inference; see protonp_ml/bn.py.
        rng_bn = np.random.default_rng(args.seed + 4)
        bn_idx = rng_bn.choice(len(x_train), size=min(1024, len(x_train)), replace=False)
        recalibrate_batchnorm(tf, model, [normalise(x_train[bn_idx[i:i + 128]])
                                          for i in range(0, len(bn_idx), 128)])
        val_pred = model.predict(normalise(x_val), batch_size=128, verbose=0)
        val_loss = float(loss_terms(tf, val_pred, y_val))
        print(f"epoch {epoch + 1}/{args.epochs} train {np.mean(losses):.4f} val {val_loss:.4f} "
              f"({time.time() - started:.0f} s)", flush=True)

    val_pred = model.predict(normalise(x_val), batch_size=128, verbose=0)
    present = y_val[:, 0] > 0.5
    prob = 1.0 / (1.0 + np.exp(-val_pred[:, 0]))
    kept = prob >= 0.55
    geom_err = np.abs(val_pred[present, 1:3] - y_val[present, 1:3]).mean(axis=0)
    angle_pred = np.arctan2(val_pred[present, 4], val_pred[present, 3])
    angle_true = np.arctan2(y_val[present, 4], y_val[present, 3])
    angle_err = np.degrees(np.abs(np.angle(np.exp(1j * (angle_pred - angle_true)))))
    report = {
        "val_samples": int(len(y_val)),
        "presence_accuracy": float((kept == present).mean()),
        "presence_recall": float(kept[present].mean()),
        "presence_false_positive_rate": float(kept[~present].mean()) if (~present).any() else 0.0,
        "centre_mae_frame_fraction": [float(v) for v in geom_err],
        "orientation_median_error_deg": float(np.median(angle_err)),
        "scale_mae": float(np.abs(val_pred[present, 5] - y_val[present, 5]).mean()),
    }

    report["batchnorm_recalibrated_each_epoch"] = True
    work = args.out / "_m02_work"
    work.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m02_float.keras")
    calibration = normalise(x_train[:256])
    data = lite.export_int8(tf, model, args.out / "m02_localiser_int8.tflite", work, calibration)
    int8_count, total = lite.int8_tensor_count(tf, data)
    quant = lite.run_tflite(tf, data, normalise(x_val[:200]))
    report["int8_tensors"] = [int8_count, total]
    report["int8_max_error"] = float(np.abs(quant - val_pred[:200]).max())
    report["int8_presence_agreement"] = float(
        ((quant[:, 0] >= 0) == (val_pred[:200, 0] >= 0)).mean())
    report["model_bytes"] = len(data)
    report["seconds"] = round(time.time() - started, 1)
    (args.out / "m02_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
