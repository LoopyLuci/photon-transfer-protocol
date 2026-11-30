"""Retrains M5, the cell classifier, on cells cut from simulated camera captures.

The glyph-only M5 was trained on clean glyph views. On simulated captures it reads
only some body symbols correctly, and the classical Rust decoder succeeds on far fewer
tiles than the simulator's capture count would suggest. The encoder knows every symbol
it drew, so each captured cell has an exact label. This script trains on glyph views
plus captured cells. The architecture is unchanged (16 x 16 x 3 in, 64 logits out), so
the Kotlin runtime does not change, except for the temperature if it is refitted.

Artifacts (under --out):
    m05_classifier_f32.bin     PZM1 weights, the retrained model (same shape as before)
    m05_glyph_only_f32.bin     the previous glyph-only weights, kept for comparison
    m05_channel_report.json    accuracy on held-out captures and glyph views, before and after
"""

from __future__ import annotations

import argparse
import io
import json
import shutil
import time
from pathlib import Path

import numpy as np
from PIL import Image

import train_m05 as m5
import train_m06 as m6
from protonp_ml import channel, codec, glyphs, pzm


def cell_bytes(rectified: np.ndarray) -> np.ndarray:
    """Header and body cells of a rectified tile, as uint8 (cells, 768), RGB interleaved."""
    grid = rectified.reshape(m6.ROWS, m6.CELL_PX, m6.COLS, m6.CELL_PX, 3).transpose(0, 2, 1, 3, 4)
    grid = grid.reshape(m6.CELLS, m6.CELL_PX * m6.CELL_PX * 3)
    return grid[m6.DATA_CELLS[: m6.HEADER_CELLS + m6.BODY_SYMBOLS]]


def capture_cells(count: int, rng: np.random.Generator, label: str):
    xs, ys = [], []
    started = time.time()
    for n in range(count):
        payload = rng.integers(0, 256, size=m6.CAPACITY, dtype=np.uint8).tobytes()
        tile = Image.open(io.BytesIO(codec.encode_tile(payload))).convert("RGB")
        capture = channel.render_capture(tile, rng)
        symbols, _ = m6.truth(payload)
        xs.append(cell_bytes(np.asarray(capture.rectified, dtype=np.uint8)))
        ys.append(symbols.astype(np.int64))
        if (n + 1) % 60 == 0:
            print(f"{label}: {n + 1}/{count} captures ({time.time() - started:.0f} s)", flush=True)
    return np.concatenate(xs), np.concatenate(ys)


def accuracy(predict, x_u8: np.ndarray, y: np.ndarray) -> float:
    correct = 0
    for start in range(0, len(y), 8192):
        batch = x_u8[start:start + 8192].astype(np.float32) / 255.0
        correct += int((predict(batch).argmax(axis=1) == y[start:start + 8192]).sum())
    return correct / len(y)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--m5-old", type=Path, required=True, help="the current glyph-only m05_classifier_f32.bin")
    parser.add_argument("--train-tiles", type=int, default=240)
    parser.add_argument("--val-tiles", type=int, default=60)
    parser.add_argument("--train-per-symbol", type=int, default=2500)
    parser.add_argument("--val-per-symbol", type=int, default=250)
    parser.add_argument("--hidden", type=int, default=128)
    parser.add_argument("--epochs", type=int, default=12)
    parser.add_argument("--batch", type=int, default=256)
    parser.add_argument("--seed", type=int, default=20261202)
    parser.add_argument("--vectors", type=Path, default=None,
                        help="optional path for the Rust test fixture (core/tests/fixtures/ml/m05_vectors.json)")
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    args.out.mkdir(parents=True, exist_ok=True)
    started = time.time()
    shutil.copyfile(args.m5_old, args.out / "m05_glyph_only_f32.bin")
    old = m6.Classifier(args.m5_old.read_bytes())

    sheet = codec.glyph_sheet()
    gx_train, gy_train = m5.build_views(sheet, args.train_per_symbol, args.seed)
    gx_val, gy_val = m5.build_views(sheet, args.val_per_symbol, args.seed + 1)
    gx_train = np.clip(np.round(gx_train), 0, 255).astype(np.uint8)
    gx_val = np.clip(np.round(gx_val), 0, 255).astype(np.uint8)
    cx_train, cy_train = capture_cells(args.train_tiles, np.random.default_rng(args.seed + 2), "train")
    cx_val, cy_val = capture_cells(args.val_tiles, np.random.default_rng(args.seed + 3), "val")

    x_train = np.concatenate([gx_train, cx_train])
    y_train = np.concatenate([gy_train, cy_train]).astype(np.int64)
    print(f"cells: train {len(y_train)} ({len(cy_train)} from captures), "
          f"captured val {len(cy_val)} ({time.time() - started:.0f} s)", flush=True)

    old_channel = accuracy(old.probs, cx_val, cy_val)
    old_glyph = accuracy(old.probs, gx_val, gy_val)
    print(f"glyph-only M5 before retraining: captured val {old_channel:.4f}, glyph val {old_glyph:.4f}",
          flush=True)

    model = tf.keras.Sequential([
        tf.keras.Input(shape=(x_train.shape[1],)),
        tf.keras.layers.Dense(args.hidden, activation="relu", name="hidden"),
        tf.keras.layers.Dense(glyphs.SYMBOL_COUNT, name="logits"),
    ])
    optimiser = tf.keras.optimizers.Adam(1e-3)
    loss_fn = tf.keras.losses.SparseCategoricalCrossentropy(from_logits=True)

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            loss = loss_fn(yb, model(xb, training=True))
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    def predict(x: np.ndarray) -> np.ndarray:
        return model.predict(x, batch_size=8192, verbose=0)

    rng = np.random.default_rng(args.seed + 4)
    best_acc, best_weights = -1.0, None
    for epoch in range(args.epochs):
        order = rng.permutation(len(y_train))
        losses = []
        for start in range(0, len(order), args.batch):
            idx = order[start:start + args.batch]
            xb = x_train[idx].astype(np.float32) / 255.0
            losses.append(float(train_step(xb, y_train[idx])))
        acc = accuracy(predict, cx_val, cy_val)
        if acc > best_acc:
            best_acc, best_weights = acc, model.get_weights()
        print(f"epoch {epoch + 1}/{args.epochs} loss {np.mean(losses):.4f} captured val {acc:.4f} "
              f"({time.time() - started:.0f} s)", flush=True)
    model.set_weights(best_weights)

    new_channel = accuracy(predict, cx_val, cy_val)
    new_glyph = accuracy(predict, gx_val, gy_val)
    val_logits = predict(cx_val.astype(np.float32) / 255.0)
    temperature, nll = m5.fit_temperature(val_logits, cy_val)

    kernel_hidden, bias_hidden = model.get_layer("hidden").get_weights()
    kernel_out, bias_out = model.get_layer("logits").get_weights()
    layers = [
        pzm.from_keras_dense(kernel_hidden, bias_hidden, "relu"),
        pzm.from_keras_dense(kernel_out, bias_out, "linear"),
    ]
    path = args.out / "m05_classifier_f32.bin"
    size = pzm.write_pzm(path, x_train.shape[1], layers)
    data = path.read_bytes()
    check_x = cx_val[:64].astype(np.float32) / 255.0
    check = np.stack([pzm.forward(data, v) for v in check_x])
    max_err = float(np.abs(check - val_logits[:64]).max())
    if max_err > 1e-3:
        raise RuntimeError(f"exported weights disagree with the model (max error {max_err})")

    report = {
        "train_cells": int(len(y_train)),
        "captured_train_cells": int(len(cy_train)),
        "captured_val_cells": int(len(cy_val)),
        "before": {"captured_val_accuracy": old_channel, "glyph_val_accuracy": old_glyph},
        "after": {"captured_val_accuracy": new_channel, "glyph_val_accuracy": new_glyph},
        "fitted_temperature": temperature,
        "val_nll_at_fitted_temperature": nll,
        "weights_bytes": size,
        "export_max_error": max_err,
        "seconds": round(time.time() - started, 1),
    }
    (args.out / "m05_channel_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    if args.vectors is not None:
        write_vectors(args.vectors, path.name, data, cx_val, cy_val)


def write_vectors(vectors_path: Path, model_name: str, data: bytes,
                  cells_u8: np.ndarray, symbols: np.ndarray) -> None:
    """Fixture for the Rust test: a few captured validation cells and the NumPy logits."""
    picks = [0, 17, 33, 50, 63, 129 % len(symbols)]
    cases = []
    for i in picks:
        x = cells_u8[i].astype(np.float32) / 255.0
        cases.append({
            "symbol": int(symbols[i]),
            "input": [round(float(v), 6) for v in x],
            "logits": [round(float(v), 5) for v in pzm.forward(data, x)],
        })
    vectors_path.parent.mkdir(parents=True, exist_ok=True)
    vectors_path.write_text(json.dumps({"model": model_name, "cases": cases}))


if __name__ == "__main__":
    main()
