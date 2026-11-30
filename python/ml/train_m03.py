"""Trains M3, the super-resolution restorer, and exports an INT8 LiteRT model.

Input: a 64 x 64 RGB low-resolution patch, scaled to [-1, 1].
Output: float32[1, 128, 128, 3] in [-1, 1], a 2x restoration of the patch.

Training pairs. High-resolution patches are 128 x 128 crops of rectified codec tiles,
at cell-aligned offsets, so the ground truth has the real glyph structure. The
low-resolution input is the same crop blurred, downsampled by two, then given colour
gain, sensor noise and JPEG. The model is a residual CNN with a depth-to-space head and
a bilinear skip, so it starts from ordinary upsampling and learns the correction.

Not yet included: the decode-in-the-loop loss the design calls for. It needs the
per-cell classifier (M5) to run through the restored patch, which is a later step.
The validation report therefore measures pixel fidelity against bilinear upsampling
only.

Artifacts (under --out):
    m03_sr_int8.tflite   INT8 weights and activations, float32 I/O
    m03_report.json      validation PSNR against bilinear upsampling
"""

from __future__ import annotations

import argparse
import io
import json
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageFilter

from protonp_ml import codec, lite

LR_SIDE = 64
HR_SIDE = 128
CELL = 16  # codec cell size in pixels, so crops start on cell boundaries


def make_pairs(count: int, rng: np.random.Generator, tile_count: int):
    tiles = []
    while len(tiles) < tile_count:
        payload = bytes(rng.integers(0, 256, size=int(rng.integers(64, 600)), dtype=np.uint8))
        try:
            tiles.append(Image.open(io.BytesIO(codec.encode_tile(payload))).convert("RGB"))
        except RuntimeError:
            continue
    lr_out = np.empty((count, LR_SIDE, LR_SIDE, 3), dtype=np.uint8)
    hr_out = np.empty((count, HR_SIDE, HR_SIDE, 3), dtype=np.uint8)
    for i in range(count):
        tile = tiles[int(rng.integers(len(tiles)))]
        ox = int(rng.integers(0, (1024 - HR_SIDE) // CELL + 1)) * CELL
        oy = int(rng.integers(0, (1024 - HR_SIDE) // CELL + 1)) * CELL
        hr = tile.crop((ox, oy, ox + HR_SIDE, oy + HR_SIDE))
        hr_out[i] = np.asarray(hr, dtype=np.uint8)
        lr_out[i] = np.asarray(degrade(hr, rng), dtype=np.uint8)
    return lr_out, hr_out


def degrade(hr: Image.Image, rng: np.random.Generator) -> Image.Image:
    sigma = float(rng.uniform(0.0, 2.0))
    img = hr.filter(ImageFilter.GaussianBlur(radius=sigma)) if sigma > 0.05 else hr
    img = img.resize((LR_SIDE, LR_SIDE), Image.Resampling.BOX)
    arr = np.asarray(img, dtype=np.float32) / 255.0
    arr = np.clip(arr, 0, 1) ** float(rng.uniform(0.8, 1.25))
    arr = arr * rng.uniform(0.7, 1.15, size=3).astype(np.float32) + float(rng.uniform(-0.1, 0.1))
    arr = arr + rng.normal(0.0, float(rng.uniform(0, 0.03)), size=arr.shape)
    img = Image.fromarray((np.clip(arr, 0, 1) * 255).astype(np.uint8))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=int(rng.integers(30, 91)))
    buf.seek(0)
    return Image.open(buf).convert("RGB")


def build_model(tf, channels: int, blocks: int):
    inp = tf.keras.Input(shape=(LR_SIDE, LR_SIDE, 3))
    x = tf.keras.layers.Conv2D(channels, 3, padding="same", activation="relu")(inp)
    for _ in range(blocks):
        y = tf.keras.layers.Conv2D(channels, 3, padding="same", activation="relu")(x)
        y = tf.keras.layers.Conv2D(channels, 3, padding="same")(y)
        x = tf.keras.layers.Add()([x, y])
    x = tf.keras.layers.Conv2D(12, 3, padding="same")(x)
    up = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, 2), name="pixel_shuffle")(x)
    skip = tf.keras.layers.Lambda(
        lambda t: tf.image.resize(t, (HR_SIDE, HR_SIDE), method="bilinear"),
        name="bilinear_skip")(inp)
    out = tf.keras.layers.Add()([up, skip])
    return tf.keras.Model(inp, out, name="m03_sr")


def psnr(a: np.ndarray, b: np.ndarray) -> float:
    mse = np.mean((a - b) ** 2)
    return float(10.0 * np.log10(4.0 / max(mse, 1e-10)))  # inputs in [-1, 1]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--train", type=int, default=12000)
    parser.add_argument("--val", type=int, default=1000)
    parser.add_argument("--tiles", type=int, default=24)
    parser.add_argument("--epochs", type=int, default=30)
    parser.add_argument("--batch", type=int, default=32)
    parser.add_argument("--channels", type=int, default=32)
    parser.add_argument("--blocks", type=int, default=4)
    parser.add_argument("--seed", type=int, default=20261130)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    rng = np.random.default_rng(args.seed)
    lr_train, hr_train = make_pairs(args.train, rng, args.tiles)
    lr_val, hr_val = make_pairs(args.val, np.random.default_rng(args.seed + 1), args.tiles)
    print(f"pairs: train {args.train}, val {args.val} ({time.time() - started:.0f} s)", flush=True)

    def to_signed(x):
        return x.astype(np.float32) / 127.5 - 1.0

    model = build_model(tf, args.channels, args.blocks)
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

    x_val = to_signed(lr_val)
    y_val = to_signed(hr_val)
    rng = np.random.default_rng(args.seed + 2)
    for epoch in range(args.epochs):
        order = rng.permutation(args.train)
        losses = []
        for step in range(steps):
            idx = order[step * args.batch:(step + 1) * args.batch]
            losses.append(float(train_step(to_signed(lr_train[idx]), to_signed(hr_train[idx]))))
        if (epoch + 1) % 5 == 0 or epoch == args.epochs - 1:
            pred = model.predict(x_val, batch_size=64, verbose=0)
            print(f"epoch {epoch + 1}/{args.epochs} train L1 {np.mean(losses):.4f} "
                  f"val PSNR {psnr(pred, y_val):.2f} dB ({time.time() - started:.0f} s)",
                  flush=True)

    pred = model.predict(x_val, batch_size=64, verbose=0)
    bilinear = np.stack([
        (np.asarray(Image.fromarray(lr).resize((HR_SIDE, HR_SIDE), Image.Resampling.BILINEAR),
                    dtype=np.float32) / 127.5 - 1.0) for lr in lr_val
    ])
    work = args.out / "_m03_work"
    work.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m03_float.keras")
    data = lite.export_int8(tf, model, args.out / "m03_sr_int8.tflite", work, x_val[:256])
    quant = lite.run_tflite(tf, data, x_val[:100])
    report = {
        "val_samples": args.val,
        "psnr_bilinear_db": psnr(bilinear, y_val),
        "psnr_model_float_db": psnr(pred, y_val),
        "psnr_model_int8_db": psnr(quant, y_val[:100]),
        "int8_tensors": list(lite.int8_tensor_count(tf, data)),
        "model_bytes": len(data),
        "seconds": round(time.time() - started, 1),
    }
    (args.out / "m03_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
