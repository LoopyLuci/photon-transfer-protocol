"""Trains M12, the print defect inspector, and exports an INT8 LiteRT model.

Input: a 128 x 128 RGB crop of a printed mosaic, scaled to [-1, 1].
Output: float32[1, 12] = six presence logits then six severities (sigmoid applied
by the runtime, in [0, 1]), in the order of the app's PrintDefectType enum:
    INK_BLEED, COLOR_MISREGISTRATION, MISSING_TILE, SMUDGE, FOLD_CREASE, SPECULAR_HOTSPOT.
The page is printable when no defect is present at severity >= 0.5.

Data. Crops of real codec tiles (rendered by the Rust encoder) with defects applied at
random. The defects are synthetic renderings of the print faults named in the
enum, not measurements from a printer. The model has no batch norm, so the custom
training loop cannot hit the inference-mode fault seen in M1.

Artifacts (under --out):
    m12_defect_inspector_int8.tflite   INT8 weights and activations, float32 I/O
    m12_report.json                    per-defect AUC, printability accuracy, INT8 agreement
"""

from __future__ import annotations

import argparse
import io
import json
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

from protonp_ml import codec, lite
from protonp_ml.bn import binary_auc

SIDE = 128
CROP = 512  # tile crop before downscaling; a 512 px crop is 32 cells
DEFECTS = ["INK_BLEED", "COLOR_MISREGISTRATION", "MISSING_TILE", "SMUDGE", "FOLD_CREASE",
           "SPECULAR_HOTSPOT"]
PRESENT_RATE = 0.35


def base_tiles(count: int, rng: np.random.Generator) -> list[Image.Image]:
    tiles = []
    while len(tiles) < count:
        payload = bytes(rng.integers(0, 256, size=int(rng.integers(64, 600)), dtype=np.uint8))
        try:
            tiles.append(Image.open(io.BytesIO(codec.encode_tile(payload))).convert("RGB"))
        except RuntimeError:
            continue
    return tiles


def crop_base(tiles: list[Image.Image], rng: np.random.Generator) -> Image.Image:
    tile = tiles[int(rng.integers(len(tiles)))]
    cell = 16
    ox = int(rng.integers(0, (tile.width - CROP) // cell + 1)) * cell
    oy = int(rng.integers(0, (tile.height - CROP) // cell + 1)) * cell
    return tile.crop((ox, oy, ox + CROP, oy + CROP)).resize((SIDE, SIDE), Image.Resampling.BOX)


def apply_defects(img: Image.Image, rng: np.random.Generator):
    presence = rng.random(len(DEFECTS)) < PRESENT_RATE
    severity = np.where(presence, rng.uniform(0.2, 1.0, size=len(DEFECTS)), 0.0)
    sev = [float(v) for v in severity]  # plain floats: PIL compares radii against tuples
    # Blur-like faults first, so the others sit on top of them.
    if presence[0]:
        s = sev[0]
        img = img.filter(ImageFilter.GaussianBlur(0.5 + 1.5 * s))
        if s > 0.6:
            img = img.filter(ImageFilter.MinFilter(3))
    if presence[1]:
        s = sev[1]
        arr = np.asarray(img).copy()
        dx, dy = int(round(s * 3)) * rng.choice([-1, 1]), int(round(s * 3)) * rng.choice([-1, 1])
        arr[..., 0] = np.roll(np.roll(arr[..., 0], dy, axis=0), dx, axis=1)
        img = Image.fromarray(arr)
    if presence[2]:
        s = sev[2]
        w = int((0.15 + 0.25 * s) * SIDE)
        h = int((0.15 + 0.25 * s) * SIDE)
        x0 = int(rng.integers(0, SIDE - w))
        y0 = int(rng.integers(0, SIDE - h))
        ImageDraw.Draw(img).rectangle([x0, y0, x0 + w, y0 + h], fill=(255, 255, 255))
    if presence[3]:
        s = sev[3]
        arr = np.asarray(img).astype(np.float32)
        yy, xx = np.mgrid[0:SIDE, 0:SIDE]
        cx, cy = rng.uniform(0, SIDE, size=2)
        radius = (0.1 + 0.3 * s) * SIDE
        mask = np.exp(-((xx - cx) ** 2 + (yy - cy) ** 2) / (2 * radius * radius))[..., None]
        colour = np.array([150.0, 120.0, 90.0], dtype=np.float32)
        arr = arr * (1 - 0.5 * s * mask) + colour * (0.5 * s * mask)
        img = Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8))
    if presence[4]:
        s = sev[4]
        arr = np.asarray(img).astype(np.float32)
        x0 = rng.uniform(0, SIDE)
        angle = rng.uniform(0, np.pi)
        yy, xx = np.mgrid[0:SIDE, 0:SIDE]
        distance = np.abs((xx - x0) * np.sin(angle) - (yy - SIDE / 2) * np.cos(angle))
        # 2 px wide and up to 80% dark. The first run used 1 px and 60%, and was not learned (AUC 0.51).
        dark = np.exp(-(distance / 2.0) ** 2)[..., None]
        band = np.exp(-(distance / 6.0) ** 2)[..., None]
        arr = arr * (1 - 0.8 * s * dark) * (1 + 0.08 * s * band)
        img = Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8))
    if presence[5]:
        s = sev[5]
        arr = np.asarray(img).astype(np.float32)
        yy, xx = np.mgrid[0:SIDE, 0:SIDE]
        cx, cy = rng.uniform(0, SIDE, size=2)
        radius = 0.15 * SIDE
        blob = 150.0 * s * np.exp(-((xx - cx) ** 2 + (yy - cy) ** 2) / (2 * radius * radius))
        img = Image.fromarray(np.clip(arr + blob[..., None], 0, 255).astype(np.uint8))
    return img, presence.astype(np.float32), severity.astype(np.float32)


def make_samples(count: int, tiles, rng: np.random.Generator):
    images = np.empty((count, SIDE, SIDE, 3), dtype=np.uint8)
    presence = np.empty((count, len(DEFECTS)), dtype=np.float32)
    severity = np.empty((count, len(DEFECTS)), dtype=np.float32)
    for i in range(count):
        img, p, s = apply_defects(crop_base(tiles, rng), rng)
        images[i] = np.asarray(img, dtype=np.uint8)
        presence[i], severity[i] = p, s
    return images, presence, severity


def build_model(tf):
    inp = tf.keras.Input(shape=(SIDE, SIDE, 3))
    x = inp
    for filters in (32, 48, 64, 96, 128):
        x = tf.keras.layers.Conv2D(filters, 3, strides=2, padding="same", activation="relu")(x)
        x = tf.keras.layers.Conv2D(filters, 3, padding="same", activation="relu")(x)
    x = tf.keras.layers.GlobalAveragePooling2D()(x)
    x = tf.keras.layers.Dense(128, activation="relu")(x)
    out = tf.keras.layers.Dense(2 * len(DEFECTS), name="heads")(x)
    return tf.keras.Model(inp, out, name="m12_defect_inspector")


def loss_terms(tf, pred, presence, severity):
    bce = tf.nn.sigmoid_cross_entropy_with_logits(labels=presence, logits=pred[:, :6])
    sev = tf.sigmoid(pred[:, 6:])
    sev_err = tf.square(sev - severity) * presence
    return tf.reduce_mean(bce) + 2.0 * tf.reduce_sum(sev_err) / tf.maximum(tf.reduce_sum(presence), 1.0)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--train", type=int, default=6000)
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
    tiles = base_tiles(args.tiles, rng)
    x_train, p_train, s_train = make_samples(args.train, tiles, rng)
    x_val, p_val, s_val = make_samples(args.val, tiles, np.random.default_rng(args.seed + 1))
    print(f"samples: train {args.train}, val {args.val} ({time.time() - started:.0f} s)", flush=True)

    def normalise(x):
        return x.astype(np.float32) / 127.5 - 1.0

    model = build_model(tf)
    steps = args.train // args.batch
    schedule = tf.keras.optimizers.schedules.CosineDecay(2e-3, max(1, args.epochs * steps))
    optimiser = tf.keras.optimizers.Adam(learning_rate=schedule)

    @tf.function
    def train_step(xb, pb, sb):
        with tf.GradientTape() as tape:
            loss = loss_terms(tf, model(xb, training=True), pb, sb)
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    x_val_n = normalise(x_val)
    rng = np.random.default_rng(args.seed + 2)
    for epoch in range(args.epochs):
        order = rng.permutation(args.train)
        losses = []
        for step in range(steps):
            idx = order[step * args.batch:(step + 1) * args.batch]
            losses.append(float(train_step(normalise(x_train[idx]), p_train[idx], s_train[idx])))
        val_logits = model.predict(x_val_n, batch_size=128, verbose=0)
        val_loss = float(loss_terms(tf, val_logits, p_val, s_val))
        print(f"epoch {epoch + 1}/{args.epochs} train {np.mean(losses):.4f} val {val_loss:.4f} "
              f"({time.time() - started:.0f} s)", flush=True)

    val_logits = model.predict(x_val_n, batch_size=128, verbose=0)
    prob = 1.0 / (1.0 + np.exp(-val_logits[:, :6]))
    sev = 1.0 / (1.0 + np.exp(-val_logits[:, 6:]))
    report = {"val_samples": args.val, "defects": {}}
    for j, name in enumerate(DEFECTS):
        present = p_val[:, j] > 0.5
        report["defects"][name] = {
            "auc": binary_auc(prob[:, j], present),
            "fraction_present": float(present.mean()),
            "severity_mae_when_present": float(np.abs(sev[present, j] - s_val[present, j]).mean())
            if present.any() else None,
        }
    printable_pred = ~((prob >= 0.5) & (sev >= 0.5)).any(axis=1)
    printable_true = ~((p_val > 0.5) & (s_val >= 0.5)).any(axis=1)
    report["printable_accuracy"] = float((printable_pred == printable_true).mean())

    args.out.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m12_float.keras")
    calibration = normalise(x_train[:256])
    data = lite.export_int8(tf, model, args.out / "m12_defect_inspector_int8.tflite",
                            args.out / "_m12_work", calibration)
    quant = lite.run_tflite(tf, data, x_val_n[:200])
    int8_prob = 1.0 / (1.0 + np.exp(-quant[:, :6]))
    report["int8_presence_agreement"] = float(
        ((int8_prob >= 0.5) == (prob[:200] >= 0.5)).mean())
    report["int8_tensors"] = list(lite.int8_tensor_count(tf, data))
    report["model_bytes"] = len(data)
    report["seconds"] = round(time.time() - started, 1)
    (args.out / "m12_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
