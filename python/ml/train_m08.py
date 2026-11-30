"""Trains M8, the face phase and blur estimator, and exports an INT8 LiteRT model.

Input: float32[1, 64, 64, 3], a 64 px patch of a rotating face in [-1, 1].
Output: float32[1, 3] = [cos 4*phase, sin 4*phase, blur extent in px].
    phase is the counterclockwise rotation of the face at mid-exposure, in the
    convention of PIL.Image.rotate. blur extent is the blur at the face's rim.
    The head regresses the phase modulo a quarter turn. A codec tile's cell
    lattice is 4-fold symmetric, so a single patch cannot tell the four quarter-turns
    apart; the decoder resolves that by trying each quarter-turn and keeping the one
    whose header checks. Regressing the full phase instead averages the four candidates
    to zero, which gives chance-level output (see the m08 report of the first run).

Data. Real codec tiles, rotated to a random phase and blurred by the same rotational
blur that M9 is trained on. The rim is taken at FACE_RADIUS px from the centre.
The single-frame model gives the phase and blur extent. The temporal tracking,
face identity and visibility of the full FaceTrackState are not modelled here.

No batch norm, so the custom training loop cannot hit the inference-mode fault
seen in M1.

Artifacts (under --out):
    m08_face_tracker_int8.tflite   INT8 weights and activations, float32 I/O
    m08_report.json                phase error in degrees, blur error in px, INT8 agreement
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import numpy as np
from PIL import Image

import train_m09 as m9
from protonp_ml import lite

SIDE = 64
FACE_RADIUS = 28.0  # px from the centre to the rim of the face
PATCH = 96  # sharp patch before rotation, centre-cropped to SIDE


def make_samples(count: int, tiles, rng: np.random.Generator):
    images = np.empty((count, SIDE, SIDE, 3), dtype=np.uint8)
    labels = np.empty((count, 3), dtype=np.float32)
    for i in range(count):
        tile = tiles[int(rng.integers(len(tiles)))]
        ox = int(rng.integers(0, (tile.width - PATCH) // m9.CELL + 1)) * m9.CELL
        oy = int(rng.integers(0, (tile.height - PATCH) // m9.CELL + 1)) * m9.CELL
        patch = tile.crop((ox, oy, ox + PATCH, oy + PATCH))
        phase = float(rng.uniform(0.0, 2 * math.pi))
        theta = float(rng.uniform(0.0, m9.MAX_BLUR_ANGLE))
        rotated = patch.rotate(math.degrees(phase), resample=Image.Resampling.BILINEAR)
        blurred = m9.rotational_blur(rotated.resize((SIDE, SIDE)), theta)
        centre = np.asarray(blurred, dtype=np.float32)
        centre = centre + rng.normal(0.0, float(rng.uniform(0.0, 3.0)), size=centre.shape)
        images[i] = np.clip(centre, 0, 255).astype(np.uint8)
        labels[i] = (math.cos(4 * phase), math.sin(4 * phase), theta * FACE_RADIUS)
    return images, labels


def build_model(tf):
    inp = tf.keras.Input(shape=(SIDE, SIDE, 3))
    x = inp
    for filters in (32, 48, 64, 96):
        x = tf.keras.layers.Conv2D(filters, 3, strides=2, padding="same", activation="relu")(x)
        x = tf.keras.layers.Conv2D(filters, 3, padding="same", activation="relu")(x)
    x = tf.keras.layers.GlobalAveragePooling2D()(x)
    x = tf.keras.layers.Dense(96, activation="relu")(x)
    out = tf.keras.layers.Dense(3, name="heads")(x)
    return tf.keras.Model(inp, out, name="m08_face_tracker")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--train", type=int, default=10000)
    parser.add_argument("--val", type=int, default=1000)
    parser.add_argument("--tiles", type=int, default=24)
    parser.add_argument("--epochs", type=int, default=12)
    parser.add_argument("--batch", type=int, default=64)
    parser.add_argument("--seed", type=int, default=20261130)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    rng = np.random.default_rng(args.seed)
    tiles = m9.base_tiles(args.tiles, rng)
    x_train, y_train = make_samples(args.train, tiles, rng)
    x_val, y_val = make_samples(args.val, tiles, np.random.default_rng(args.seed + 1))
    print(f"samples: train {args.train}, val {args.val} ({time.time() - started:.0f} s)", flush=True)

    def normalise(x):
        return x.astype(np.float32) / 127.5 - 1.0

    x_train_n, x_val_n = normalise(x_train), normalise(x_val)
    model = build_model(tf)
    steps = args.train // args.batch
    schedule = tf.keras.optimizers.schedules.CosineDecay(2e-3, max(1, args.epochs * steps))
    optimiser = tf.keras.optimizers.Adam(learning_rate=schedule)
    weights = tf.constant([1.0, 1.0, 1.0])  # all three outputs are unit-scale or in px

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            loss = tf.reduce_mean(tf.square((model(xb, training=True) - yb) * weights))
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    def report_errors(pred, truth):
        # Phase error modulo a quarter turn, in degrees, in [0, 45]. Chance level is 22.5 (uniform).
        # Angles are divided by 4 to get the phase modulo 90 deg; the wrap uses period 360 on 4x.
        pred_q = np.arctan2(pred[:, 1], pred[:, 0]) / 4.0
        true_q = np.arctan2(truth[:, 1], truth[:, 0]) / 4.0
        phase_err = np.degrees(np.abs(np.angle(np.exp(4j * (pred_q - true_q))) / 4.0))
        return float(np.median(phase_err)), float(np.abs(pred[:, 2] - truth[:, 2]).mean())

    rng = np.random.default_rng(args.seed + 2)
    for epoch in range(args.epochs):
        order = rng.permutation(args.train)
        losses = []
        for step in range(steps):
            idx = order[step * args.batch:(step + 1) * args.batch]
            losses.append(float(train_step(x_train_n[idx], y_train[idx])))
        val_pred = model.predict(x_val_n, batch_size=128, verbose=0)
        med_phase, blur_mae = report_errors(val_pred, y_val)
        print(f"epoch {epoch + 1}/{args.epochs} train {np.mean(losses):.4f} "
              f"val median phase {med_phase:.2f} deg blur MAE {blur_mae:.3f} px "
              f"({time.time() - started:.0f} s)", flush=True)

    val_pred = model.predict(x_val_n, batch_size=128, verbose=0)
    med_phase, blur_mae = report_errors(val_pred, y_val)
    report = {
        "val_samples": args.val,
        "phase_period_deg": 90,
        "chance_phase_error_deg": 22.5,
        "median_phase_error_mod90_deg": med_phase,
        "blur_mae_px": blur_mae,
        "blur_mae_px_zero_baseline": float(np.abs(y_val[:, 2]).mean()),
        "face_radius_px": FACE_RADIUS,
    }
    args.out.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m08_float.keras")
    data = lite.export_int8(tf, model, args.out / "m08_face_tracker_int8.tflite",
                            args.out / "_m08_work", x_train_n[:256])
    quant = lite.run_tflite(tf, data, x_val_n[:200])
    int8_phase, int8_blur = report_errors(quant, y_val[:200])
    report["int8_median_phase_error_mod90_deg"] = int8_phase
    report["int8_blur_mae_px"] = int8_blur
    report["int8_tensors"] = list(lite.int8_tensor_count(tf, data))
    report["model_bytes"] = len(data)
    report["seconds"] = round(time.time() - started, 1)
    (args.out / "m08_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
