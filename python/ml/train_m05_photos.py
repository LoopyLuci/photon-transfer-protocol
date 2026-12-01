"""Fine-tunes M5, the cell classifier, on real photographs of tiles.

capture_m05_photos.py photographs tiles on a real screen with a real phone and labels
every rectified cell from the known payload. This script starts from the shipped M5
weights and fine-tunes them on:

  * real captures, with whole tiles held out for validation (no tile is in both sets),
  * simulated captures from protonp_ml.channel, so the model keeps what it learned there,
  * glyph views, so clean cells still read.

The architecture is unchanged (16 x 16 x 3 in, 64 logits out), so the Kotlin runtime and
the Rust reader do not change, except for the temperature if it is refitted.

Artifacts (under --out):
    m05_classifier_f32.bin   PZM1 weights, the fine-tuned model
    m05_photos_report.json   accuracy before and after, on held-out real tiles, simulated
                             captures and glyph views
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np

import train_m05 as m5
import train_m05_channel as channel_trainer
from protonp_ml import codec, glyphs, pzm
import tensorflow as tf


def keras_model(input_dim: int, hidden: int) -> tf.keras.Model:
    return tf.keras.Sequential([
        tf.keras.Input(shape=(input_dim,)),
        tf.keras.layers.Dense(hidden, activation="relu", name="hidden"),
        tf.keras.layers.Dense(glyphs.SYMBOL_COUNT, name="logits"),
    ])


def load_into_keras(model: tf.keras.Model, weights: bytes) -> None:
    """Copies PZM1 weights into a model built with the same two Dense layers."""
    hidden, out = pzm.read_pzm(weights)
    model.get_layer("hidden").set_weights(
        [hidden.weights.T.astype(np.float32), hidden.bias.astype(np.float32)])
    model.get_layer("logits").set_weights(
        [out.weights.T.astype(np.float32), out.bias.astype(np.float32)])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--cells", type=Path, required=True,
                        help="cells.npz from capture_m05_photos.py")
    parser.add_argument("--m5-init", type=Path, required=True,
                        help="the shipped m05_classifier_f32.bin to start from")
    parser.add_argument("--val-tiles", type=int, default=40,
                        help="real tiles held out for validation")
    parser.add_argument("--min-tile-accuracy", type=float, default=0.2,
                        help="real tiles the shipped model reads less well than this are dropped")
    parser.add_argument("--sim-tiles", type=int, default=80)
    parser.add_argument("--sim-val-tiles", type=int, default=30)
    parser.add_argument("--glyph-per-symbol", type=int, default=1000)
    parser.add_argument("--glyph-val-per-symbol", type=int, default=100)
    parser.add_argument("--hidden", type=int, default=128)
    parser.add_argument("--epochs", type=int, default=8)
    parser.add_argument("--batch", type=int, default=256)
    parser.add_argument("--learning-rate", type=float, default=3e-4)
    parser.add_argument("--seed", type=int, default=20261130)
    parser.add_argument("--vectors", type=Path, default=None,
                        help="optional path for the Rust test fixture (core/tests/fixtures/ml/m05_vectors.json)")
    args = parser.parse_args()

    tf.keras.utils.set_random_seed(args.seed)
    args.out.mkdir(parents=True, exist_ok=True)
    started = time.time()

    # Real captures. A tile whose rectification failed scores near zero with the shipped
    # model, so such tiles are dropped; the rest are split by tile below.
    real = np.load(args.cells)
    cells, labels, tile = real["cells"], real["labels"].astype(np.int64), real["tile"]
    screen = keras_model(cells.shape[1], args.hidden)
    load_into_keras(screen, args.m5_init.read_bytes())
    guessed = screen.predict(cells.astype(np.float32) / 255.0, batch_size=8192,
                             verbose=0).argmax(axis=1)
    right = (guessed == labels).astype(np.float64)
    unique_tiles, inverse = np.unique(tile, return_inverse=True)
    tile_accuracy = np.bincount(inverse, weights=right) / np.bincount(inverse)
    dropped = {int(t): round(float(a), 4)
               for t, a in zip(unique_tiles, tile_accuracy) if a < args.min_tile_accuracy}
    keep = ~np.isin(tile, list(dropped))
    cells, labels, tile = cells[keep], labels[keep], tile[keep]
    tiles = np.unique(tile)
    print(f"real tiles kept {len(tiles)}, dropped {len(dropped)} below "
          f"{args.min_tile_accuracy} shipped-M5 accuracy: {dropped}", flush=True)
    rng = np.random.default_rng(args.seed)
    held_out = set(rng.choice(tiles, size=args.val_tiles, replace=False).tolist())
    is_val = np.array([t in held_out for t in tile])
    rx_train, ry_train = cells[~is_val], labels[~is_val]
    rx_val, ry_val = cells[is_val], labels[is_val]
    print(f"real: {len(tiles)} tiles, train {len(ry_train)} cells, "
          f"held-out {len(ry_val)} cells from {len(held_out)} tiles", flush=True)

    # Simulated captures and glyph views, as the channel trainer makes them.
    sx_train, sy_train = channel_trainer.capture_cells(
        args.sim_tiles, np.random.default_rng(args.seed + 2), "sim train")
    sx_val, sy_val = channel_trainer.capture_cells(
        args.sim_val_tiles, np.random.default_rng(args.seed + 3), "sim val")
    sheet = codec.glyph_sheet()
    gx_train, gy_train = m5.build_views(sheet, args.glyph_per_symbol, args.seed)
    gx_val, gy_val = m5.build_views(sheet, args.glyph_val_per_symbol, args.seed + 1)
    gx_train = np.clip(np.round(gx_train), 0, 255).astype(np.uint8)
    gx_val = np.clip(np.round(gx_val), 0, 255).astype(np.uint8)

    x_train = np.concatenate([rx_train, sx_train, gx_train])
    y_train = np.concatenate([ry_train, sy_train, gy_train]).astype(np.int64)
    print(f"train {len(y_train)} cells (real {len(ry_train)}, simulated {len(sy_train)}, "
          f"glyph {len(gy_train)}) ({time.time() - started:.0f} s)", flush=True)

    model = keras_model(x_train.shape[1], args.hidden)
    shipped = args.m5_init.read_bytes()
    load_into_keras(model, shipped)

    def predict(x: np.ndarray) -> np.ndarray:
        return model.predict(x, batch_size=8192, verbose=0)

    def scores() -> dict:
        return {
            "real_held_out": channel_trainer.accuracy(predict, rx_val, ry_val),
            "simulated_held_out": channel_trainer.accuracy(predict, sx_val, sy_val),
            "glyph_held_out": channel_trainer.accuracy(predict, gx_val, gy_val),
        }

    before = scores()
    print(f"before fine-tuning: {before}", flush=True)

    optimiser = tf.keras.optimizers.Adam(args.learning_rate)
    loss_fn = tf.keras.losses.SparseCategoricalCrossentropy(from_logits=True)

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            loss = loss_fn(yb, model(xb, training=True))
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    order_rng = np.random.default_rng(args.seed + 4)
    best_real, best_weights, best_epoch = -1.0, None, 0
    for epoch in range(args.epochs):
        order = order_rng.permutation(len(y_train))
        losses = []
        for start in range(0, len(order), args.batch):
            idx = order[start:start + args.batch]
            xb = x_train[idx].astype(np.float32) / 255.0
            losses.append(float(train_step(xb, y_train[idx])))
        real_acc = channel_trainer.accuracy(predict, rx_val, ry_val)
        if real_acc > best_real:
            best_real, best_weights, best_epoch = real_acc, model.get_weights(), epoch + 1
        print(f"epoch {epoch + 1}/{args.epochs} loss {np.mean(losses):.4f} "
              f"real held-out {real_acc:.4f} ({time.time() - started:.0f} s)", flush=True)
    model.set_weights(best_weights)

    after = scores()
    print(f"after fine-tuning (epoch {best_epoch}): {after}", flush=True)

    val_logits = predict(rx_val.astype(np.float32) / 255.0)
    temperature, nll = m5.fit_temperature(val_logits, ry_val)

    kernel_hidden, bias_hidden = model.get_layer("hidden").get_weights()
    kernel_out, bias_out = model.get_layer("logits").get_weights()
    layers = [
        pzm.from_keras_dense(kernel_hidden, bias_hidden, "relu"),
        pzm.from_keras_dense(kernel_out, bias_out, "linear"),
    ]
    path = args.out / "m05_classifier_f32.bin"
    size = pzm.write_pzm(path, x_train.shape[1], layers)
    data = path.read_bytes()
    check_x = rx_val[:64].astype(np.float32) / 255.0
    check = np.stack([pzm.forward(data, v) for v in check_x])
    max_err = float(np.abs(check - val_logits[:64]).max())
    if max_err > 1e-3:
        raise RuntimeError(f"exported weights disagree with the model (max error {max_err})")

    report = {
        "real_tiles": int(len(tiles)),
        "real_tiles_dropped": dropped,
        "real_held_out_tiles": int(len(held_out)),
        "train_cells": int(len(y_train)),
        "before": before,
        "after": after,
        "best_epoch": best_epoch,
        "fitted_temperature": temperature,
        "val_nll_at_fitted_temperature": nll,
        "weights_bytes": size,
        "export_max_error": max_err,
        "seconds": round(time.time() - started, 1),
    }
    (args.out / "m05_photos_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    if args.vectors is not None:
        channel_trainer.write_vectors(args.vectors, path.name, data, rx_val, ry_val)


if __name__ == "__main__":
    main()
