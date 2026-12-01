"""Trains M1, the decodability oracle, and exports an INT8 LiteRT model.

Input: a 224 x 224 RGB camera frame, normalised to [-1, 1] (MobileNetV3 backbone).
Output: float32[1, 4] = [logit, blur_sigma_px, contrast, occlusion], in that order.
    The logit is the decodability score; the app applies a sigmoid and compares it
    with MODEL_DECISION_THRESHOLD.
    blur_sigma_px is in the canonical 1024 px tile grid, contrast is the channel gain
    and occlusion is the occluded fraction of the tile.

Labels: decodable means the codec's own decoder recovered the payload from the
rectified capture (build_m01_dataset.py). Auxiliary targets come from the channel
parameters.

Artifacts (under --out):
    m01_decodability_int8.tflite   INT8 weights and activations, float32 I/O
    m01_report.json                validation metrics and the threshold trade-off
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np

from protonp_ml.bn import binary_auc, recalibrate_batchnorm

DECISION_THRESHOLD = 0.55  # ProtonpConstants.MODEL_DECISION_THRESHOLD


def load_split(data_dir: Path, val_fraction: float, seed: int):
    frames = np.load(data_dir / "m01_frames.npy", mmap_mode="r")
    targets = np.load(data_dir / "m01_targets.npz")
    y = np.stack([targets["decodable"], targets["blur_sigma"], targets["contrast"],
                  targets["occlusion"]], axis=1).astype(np.float32)
    rng = np.random.default_rng(seed)
    order = rng.permutation(len(y))
    cut = int(len(y) * (1.0 - val_fraction))
    train_idx, val_idx = np.sort(order[:cut]), np.sort(order[cut:])
    x_train = np.asarray(frames[train_idx])
    x_val = np.asarray(frames[val_idx])
    return x_train, y[train_idx], x_val, y[val_idx]


def build_model(tf):
    backbone = tf.keras.applications.MobileNetV3Small(
        input_shape=(224, 224, 3),
        include_top=False,
        weights=None,
        pooling="avg",
        include_preprocessing=False,
        dropout_rate=0.1,
    )
    x = backbone.output
    x = tf.keras.layers.Dense(64, activation="relu")(x)
    heads = tf.keras.layers.Dense(4, name="heads")(x)  # [logit, blur, contrast, occlusion]
    return tf.keras.Model(backbone.input, heads, name="m01_decodability")


def loss_terms(tf, pred, y, positive_weight, regression_scale):
    logit = pred[:, 0]
    bce = tf.nn.weighted_cross_entropy_with_logits(
        labels=y[:, 0], logits=logit, pos_weight=positive_weight)
    reg = tf.square((pred[:, 1:] - y[:, 1:]) / regression_scale)
    return tf.reduce_mean(bce) + 0.5 * tf.reduce_mean(reg)


def bn_batches(x_train: np.ndarray, normalise, seed: int):
    """Training inputs for batch-norm recalibration: 1024 random frames in batches of 128."""
    rng = np.random.default_rng(seed)
    idx = rng.choice(len(x_train), size=min(1024, len(x_train)), replace=False)
    return [normalise(x_train[idx[i:i + 128]]) for i in range(0, len(idx), 128)]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--epochs", type=int, default=8)
    parser.add_argument("--batch", type=int, default=64)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--seed", type=int, default=20261129)
    parser.add_argument("--init", type=Path, default=None,
                        help="start from trained float weights (.keras) and skip training")
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    x_train, y_train, x_val, y_val = load_split(args.data, 0.1, args.seed)
    positive_rate = float(y_train[:, 0].mean())
    positive_weight = float((1.0 - positive_rate) / positive_rate)
    regression_scale = np.maximum(y_train[:, 1:].std(axis=0), 1e-3).astype(np.float32)
    print(f"train {len(y_train)}, val {len(y_val)}, decodable {positive_rate:.3f}, "
          f"positive weight {positive_weight:.2f} ({time.time() - started:.0f} s to load)",
          flush=True)

    model = tf.keras.models.load_model(args.init, compile=False) if args.init else build_model(tf)
    steps_per_epoch = len(y_train) // args.batch
    decay_steps = max(1, args.epochs * steps_per_epoch)
    schedule = tf.keras.optimizers.schedules.CosineDecay(args.lr, decay_steps)
    optimiser = tf.keras.optimizers.Adam(learning_rate=schedule)

    @tf.function
    def train_step(xb, yb):
        with tf.GradientTape() as tape:
            pred = model(xb, training=True)
            loss = loss_terms(tf, pred, yb, positive_weight, regression_scale)
        grads = tape.gradient(loss, model.trainable_variables)
        optimiser.apply_gradients(zip(grads, model.trainable_variables))
        return loss

    def normalise(x: np.ndarray) -> np.ndarray:
        return x.astype(np.float32) / 127.5 - 1.0

    rng = np.random.default_rng(args.seed + 2)
    for epoch in range(0 if args.init else args.epochs):
        order = rng.permutation(len(y_train))
        losses = []
        for step in range(steps_per_epoch):
            idx = np.sort(order[step * args.batch:(step + 1) * args.batch])
            losses.append(float(train_step(normalise(x_train[idx]), y_train[idx])))
        # The custom loop leaves batch-norm statistics wrong for inference; see protonp_ml/bn.py.
        recalibrate_batchnorm(tf, model, bn_batches(x_train, normalise, args.seed + 4))
        val_pred = model.predict(normalise(x_val), batch_size=128, verbose=0)
        val_loss = float(loss_terms(tf, val_pred, y_val, positive_weight, regression_scale))
        print(f"epoch {epoch + 1}/{args.epochs} train {np.mean(losses):.4f} "
              f"val {val_loss:.4f} ({time.time() - started:.0f} s)", flush=True)

    recalibrate_batchnorm(tf, model, bn_batches(x_train, normalise, args.seed + 4))
    val_pred = model.predict(normalise(x_val), batch_size=128, verbose=0)
    prob = 1.0 / (1.0 + np.exp(-val_pred[:, 0]))
    truth = y_val[:, 0] > 0.5
    report = {
        "val_samples": int(len(y_val)),
        "decodable_fraction": positive_rate,
        "batchnorm_recalibrated": True,
        "init_weights": str(args.init) if args.init else None,
    }
    thresholds = {}
    for t in (0.30, 0.40, DECISION_THRESHOLD, 0.70):
        kept = prob >= t
        tp = float((kept & truth).sum())
        fp = float((kept & ~truth).sum())
        fn = float((~kept & truth).sum())
        thresholds[f"{t:.2f}"] = {
            "precision": tp / max(tp + fp, 1.0),
            "recall": tp / max(tp + fn, 1.0),
            "frames_passed": float(kept.mean()),
        }
    report["thresholds"] = thresholds
    report["accuracy_at_decision_threshold"] = float(((prob >= DECISION_THRESHOLD) == truth).mean())
    report["blur_mae_px"] = float(np.abs(val_pred[:, 1] - y_val[:, 1]).mean())
    report["contrast_mae"] = float(np.abs(val_pred[:, 2] - y_val[:, 2]).mean())
    report["occlusion_mae"] = float(np.abs(val_pred[:, 3] - y_val[:, 3]).mean())
    report["val_auc"] = binary_auc(prob, truth)

    args.out.mkdir(parents=True, exist_ok=True)
    model.save(args.out / "m01_float.keras")

    # INT8 export with float32 input and output, so the app's float I/O is unchanged.
    # Convert from a SavedModel: from_keras_model crashes in TF 2.16 on Keras 3 models.
    def representative():
        for i in range(0, min(256, len(x_train)), 1):
            yield [normalise(x_train[i:i + 1])]

    saved_dir = args.out / "_m01_saved_model"
    model.export(saved_dir)
    converter = tf.lite.TFLiteConverter.from_saved_model(str(saved_dir))
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.representative_dataset = representative
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
    converter.inference_input_type = tf.float32
    converter.inference_output_type = tf.float32
    tflite_bytes = converter.convert()
    args.out.mkdir(parents=True, exist_ok=True)
    out_path = args.out / "m01_decodability_int8.tflite"
    out_path.write_bytes(tflite_bytes)

    # Check the INT8 model against the float model on validation frames.
    interpreter = tf.lite.Interpreter(model_content=tflite_bytes)
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]
    out = interpreter.get_output_details()[0]
    n_check = min(200, len(x_val))
    quant_out = np.zeros((n_check, 4), dtype=np.float32)
    for i in range(n_check):
        interpreter.set_tensor(inp["index"], normalise(x_val[i:i + 1]))
        interpreter.invoke()
        quant_out[i] = interpreter.get_tensor(out["index"])[0]
    float_prob = prob[:n_check]
    quant_prob = 1.0 / (1.0 + np.exp(-quant_out[:, 0]))
    report["int8_max_logit_error"] = float(np.abs(quant_out[:, 0] - val_pred[:n_check, 0]).max())
    report["int8_decision_agreement"] = float(
        ((float_prob >= DECISION_THRESHOLD) == (quant_prob >= DECISION_THRESHOLD)).mean())
    report["model_bytes"] = len(tflite_bytes)
    report["seconds"] = round(time.time() - started, 1)

    (args.out / "m01_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
