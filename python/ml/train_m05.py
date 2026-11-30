"""Trains M5, the shape-colour classifier, and exports it for the Rust ZOI runtime.

Input: one 16 x 16 RGB cell in [0, 1] (flattened, row-major, RGB interleaved).
Output: 64 logits, one per Dense64 symbol (symbol = (colour << 4) | shape).
The runtime applies softmax(logits / temperature) to get soft symbol probabilities.

Artifacts (under --out):
    m05_classifier_f32.bin   PZM1 weights
    m05_report.json          held-out accuracy and the fitted temperature
    m05_vectors.json         reference inputs and logits for the Rust tests
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np

from protonp_ml import codec, glyphs, pzm


def build_views(sheet, per_symbol: int, seed: int) -> tuple[np.ndarray, np.ndarray]:
    rng = np.random.default_rng(seed)
    xs = []
    ys = []
    for symbol in glyphs.dense64_symbols():
        views = glyphs.glyph_views(sheet, symbol, per_symbol, rng)
        xs.append(views)
        ys.append(np.full(per_symbol, symbol, dtype=np.int64))
    x = np.concatenate(xs).reshape(-1, glyphs.INPUT_SIDE * glyphs.INPUT_SIDE * 3)
    y = np.concatenate(ys)
    return x, y


def softmax(logits: np.ndarray, temperature: float = 1.0) -> np.ndarray:
    z = logits / temperature
    z = z - z.max(axis=1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(axis=1, keepdims=True)


def fit_temperature(logits: np.ndarray, labels: np.ndarray) -> tuple[float, float]:
    """Grid search for the temperature that minimises validation NLL."""
    best_t, best_nll = 1.0, float("inf")
    for t in np.linspace(0.5, 3.0, 101):
        p = softmax(logits, float(t))
        nll = -np.log(p[np.arange(len(labels)), labels] + 1e-12).mean()
        if nll < best_nll:
            best_t, best_nll = float(t), float(nll)
    return best_t, best_nll


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--vectors", type=Path, required=True,
                        help="path of the committed Rust test fixture")
    parser.add_argument("--train-per-symbol", type=int, default=2500)
    parser.add_argument("--val-per-symbol", type=int, default=250)
    parser.add_argument("--hidden", type=int, default=128)
    parser.add_argument("--epochs", type=int, default=20)
    parser.add_argument("--seed", type=int, default=20261129)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    args.out.mkdir(parents=True, exist_ok=True)

    started = time.time()
    sheet = codec.glyph_sheet()
    x_train, y_train = build_views(sheet, args.train_per_symbol, args.seed)
    x_val, y_val = build_views(sheet, args.val_per_symbol, args.seed + 1)
    x_train = x_train.astype(np.float32) / 255.0
    x_val = x_val.astype(np.float32) / 255.0
    print(f"views: train {len(y_train)}, val {len(y_val)} "
          f"({time.time() - started:.1f} s)", flush=True)

    model = tf.keras.Sequential([
        tf.keras.Input(shape=(x_train.shape[1],)),
        tf.keras.layers.Dense(args.hidden, activation="relu", name="hidden"),
        tf.keras.layers.Dense(glyphs.SYMBOL_COUNT, name="logits"),
    ])
    model.compile(
        optimizer=tf.keras.optimizers.Adam(1e-3),
        loss=tf.keras.losses.SparseCategoricalCrossentropy(from_logits=True),
        metrics=["accuracy"],
    )
    history = model.fit(
        x_train, y_train,
        validation_data=(x_val, y_val),
        epochs=args.epochs,
        batch_size=256,
        shuffle=True,
        callbacks=[tf.keras.callbacks.EarlyStopping(
            monitor="val_accuracy", patience=4, restore_best_weights=True)],
        verbose=2,
    )

    val_logits = model.predict(x_val, batch_size=1024, verbose=0)
    accuracy = float((val_logits.argmax(axis=1) == y_val).mean())
    temperature, nll = fit_temperature(val_logits, y_val)

    kernel_hidden, bias_hidden = model.get_layer("hidden").get_weights()
    kernel_out, bias_out = model.get_layer("logits").get_weights()
    layers = [
        pzm.from_keras_dense(kernel_hidden, bias_hidden, "relu"),
        pzm.from_keras_dense(kernel_out, bias_out, "linear"),
    ]
    size = pzm.write_pzm(args.out / "m05_classifier_f32.bin", x_train.shape[1], layers)

    # The NumPy forward pass must reproduce the trained model before we trust the file.
    data = (args.out / "m05_classifier_f32.bin").read_bytes()
    check = np.stack([pzm.forward(data, v) for v in x_val[:64]])
    max_err = float(np.abs(check - val_logits[:64]).max())
    if max_err > 1e-3:
        raise RuntimeError(f"exported weights disagree with the model (max error {max_err})")

    per_symbol_acc = {}
    for symbol in glyphs.dense64_symbols():
        mask = y_val == symbol
        per_symbol_acc[symbol] = float((val_logits[mask].argmax(axis=1) == symbol).mean())
    worst = sorted(per_symbol_acc.items(), key=lambda kv: kv[1])[:5]

    report = {
        "input": [glyphs.INPUT_SIDE, glyphs.INPUT_SIDE, 3],
        "outputs": glyphs.SYMBOL_COUNT,
        "hidden": args.hidden,
        "weights_bytes": size,
        "val_accuracy": accuracy,
        "fitted_temperature": temperature,
        "val_nll_at_fitted_temperature": nll,
        "epochs_run": len(history.history["loss"]),
        "worst_symbols": [{"symbol": s, "accuracy": a} for s, a in worst],
        "export_max_error": max_err,
        "seconds": round(time.time() - started, 1),
    }
    (args.out / "m05_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)

    # Fixture for the Rust test: a few validation cells and the NumPy logits.
    picks = [0, 17, 33, 50, 63, 129 % len(y_val)]
    vectors = {
        "model": "m05_classifier_f32.bin",
        "cases": [
            {
                "symbol": int(y_val[i]),
                "input": [round(float(v), 6) for v in x_val[i]],
                "logits": [round(float(v), 5) for v in pzm.forward(data, x_val[i])],
            }
            for i in picks
        ],
    }
    args.vectors.parent.mkdir(parents=True, exist_ok=True)
    args.vectors.write_text(json.dumps(vectors))


if __name__ == "__main__":
    main()
