"""Trains M9, the motion deblurrer for rotating faces, and exports an INT8 LiteRT model.

Input: float32[1, 64, 64, 4]. Channels 0 to 2 are the blurred RGB patch in [-1, 1].
Channel 3 is a constant plane holding the total rotation during the exposure,
blur_angle / MAX_BLUR_ANGLE in [0, 1], where blur_angle = angular velocity * shutter.
Output: float32[1, 64, 64, 3], the deblurred patch in [-1, 1].

Data. Sharp 64 px patches from real codec tiles. The blur is a rotation about the
patch centre, averaged over the exposure in BLUR_STEPS steps, which is the
rotational motion blur of a spinning face. Each training patch gets a random
exposure angle, so the network is given the blur extent rather than inferring it.

The network predicts a residual over the blurred input, and the conditioning plane
lets it scale the correction with the blur extent. The model has no batch norm,
so the custom training loop cannot hit the inference-mode fault seen in M1.

Artifacts (under --out):
    m09_deblurrer_int8.tflite   INT8 weights and activations, float32 I/O
    m09_report.json             PSNR of blurred against sharp and of deblurred against sharp
"""

from __future__ import annotations

import argparse
import io
import json
import time
from pathlib import Path

import numpy as np
from PIL import Image

from protonp_ml import codec, lite

SIDE = 64
CELL = 16
MAX_BLUR_ANGLE = 0.08  # radians of rotation during one exposure, the top of the range
BLUR_STEPS = 9


def base_tiles(count: int, rng: np.random.Generator) -> list[Image.Image]:
    tiles = []
    while len(tiles) < count:
        payload = bytes(rng.integers(0, 256, size=int(rng.integers(64, 600)), dtype=np.uint8))
        try:
            tiles.append(Image.open(io.BytesIO(codec.encode_tile(payload))).convert("RGB"))
        except RuntimeError:
            continue
    return tiles


def sharp_patch(tiles, rng: np.random.Generator) -> Image.Image:
    tile = tiles[int(rng.integers(len(tiles)))]
    ox = int(rng.integers(0, (tile.width - SIDE) // CELL + 1)) * CELL
    oy = int(rng.integers(0, (tile.height - SIDE) // CELL + 1)) * CELL
    return tile.crop((ox, oy, ox + SIDE, oy + SIDE))


def rotational_blur(img: Image.Image, angle: float) -> Image.Image:
    """Average of the patch rotated by evenly spaced angles over [-angle/2, angle/2]."""
    acc = np.zeros((SIDE, SIDE, 3), dtype=np.float32)
    for k in range(BLUR_STEPS):
        t = -angle / 2 + angle * k / (BLUR_STEPS - 1)
        rotated = img.rotate(np.degrees(t), resample=Image.Resampling.BILINEAR, center=(SIDE / 2, SIDE / 2))
        acc += np.asarray(rotated, dtype=np.float32)
    return Image.fromarray(np.clip(acc / BLUR_STEPS, 0, 255).astype(np.uint8))


def make_pairs(count: int, tiles, rng: np.random.Generator):
    sharp = np.empty((count, SIDE, SIDE, 3), dtype=np.uint8)
    blurred = np.empty((count, SIDE, SIDE, 3), dtype=np.uint8)
    angle = np.empty(count, dtype=np.float32)
    for i in range(count):
        img = sharp_patch(tiles, rng)
        theta = float(rng.uniform(0.0, MAX_BLUR_ANGLE))
        out = rotational_blur(img, theta)
        out_arr = np.asarray(out, dtype=np.float32) + rng.normal(0.0, rng.uniform(0.0, 3.0), size=(SIDE, SIDE, 3))
        sharp[i] = np.asarray(img, dtype=np.uint8)
        blurred[i] = np.clip(out_arr, 0, 255).astype(np.uint8)
        angle[i] = theta
    return sharp, blurred, angle


def with_condition(blurred_signed: np.ndarray, angle: np.ndarray) -> np.ndarray:
    plane = np.broadcast_to((angle / MAX_BLUR_ANGLE).astype(np.float32)[:, None, None, None],
                            (len(angle), SIDE, SIDE, 1))
    return np.concatenate([blurred_signed, plane], axis=-1)


def build_model(tf):
    inp = tf.keras.Input(shape=(SIDE, SIDE, 4))
    x = tf.keras.layers.Conv2D(24, 3, padding="same", activation="relu")(inp)
    for _ in range(4):
        y = tf.keras.layers.Conv2D(24, 3, padding="same", activation="relu")(x)
        y = tf.keras.layers.Conv2D(24, 3, padding="same")(y)
        x = tf.keras.layers.Add()([x, y])
    residual = tf.keras.layers.Conv2D(3, 3, padding="same")(x)
    out = tf.keras.layers.Add()([residual, tf.keras.layers.Lambda(lambda t: t[..., :3])(inp)])
    return tf.keras.Model(inp, out, name="m09_deblurrer")


def psnr(a: np.ndarray, b: np.ndarray) -> float:
    mse = float(np.mean((a - b) ** 2))
    return float(10.0 * np.log10(4.0 / max(mse, 1e-10)))  # inputs in [-1, 1]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--train", type=int, default=8000)
    parser.add_argument("--val", type=int, default=800)
    parser.add_argument("--tiles", type=int, default=24)
    parser.add_argument("--epochs", type=int, default=10)
    parser.add_argument("--batch", type=int, default=64)
    parser.add_argument("--seed", type=int, default=20261130)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    rng = np.random.default_rng(args.seed)
    tiles = base_tiles(args.tiles, rng)
    s_train, b_train, a_train = make_pairs(args.train, tiles, rng)
    s_val, b_val, a_val = make_pairs(args.val, tiles, np.random.default_rng(args.seed + 1))
    print(f"pairs: train {args.train}, val {args.val} ({time.time() - started:.0f} s)", flush=True)

    def to_signed(x):
        return x.astype(np.float32) / 127.5 - 1.0

    x_train = with_condition(to_signed(b_train), a_train)
    y_train = to_signed(s_train)
    x_val = with_condition(to_signed(b_val), a_val)
    y_val = to_signed(s_val)

    model = build_model(tf)
    steps = args.train // args.batch
    schedule = tf.keras.optimizers.schedules.CosineDecay(2e-3, max(1, args.epochs * steps))
    optimiser = tf.keras.optimizers.Adam(learning_rate=schedule)

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            loss = tf.reduce_mean(tf.abs(model(xb, training=True) - yb))
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    rng = np.random.default_rng(args.seed + 2)
    for epoch in range(args.epochs):
        order = rng.permutation(args.train)
        losses = []
        for step in range(steps):
            idx = order[step * args.batch:(step + 1) * args.batch]
            losses.append(float(train_step(x_train[idx], y_train[idx])))
        val_pred = model.predict(x_val, batch_size=64, verbose=0)
        print(f"epoch {epoch + 1}/{args.epochs} train L1 {np.mean(losses):.4f} "
              f"val PSNR {psnr(val_pred, y_val):.2f} dB ({time.time() - started:.0f} s)", flush=True)

    val_pred = model.predict(x_val, batch_size=64, verbose=0)
    report = {
        "val_samples": args.val,
        "psnr_blurred_db": psnr(x_val[..., :3], y_val),
        "psnr_model_float_db": psnr(val_pred, y_val),
        "max_blur_angle_rad": MAX_BLUR_ANGLE,
    }
    args.out.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m09_float.keras")
    work = args.out / "_m09_work"
    data = lite.export_int8(tf, model, args.out / "m09_deblurrer_int8.tflite", work, x_val[:256])
    quant = lite.run_tflite(tf, data, x_val[:100])
    report["psnr_model_int8_db"] = psnr(quant, y_val[:100])
    report["int8_tensors"] = list(lite.int8_tensor_count(tf, data))
    report["model_bytes"] = len(data)
    report["seconds"] = round(time.time() - started, 1)
    (args.out / "m09_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
