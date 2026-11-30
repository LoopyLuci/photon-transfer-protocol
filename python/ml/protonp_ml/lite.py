"""Shared LiteRT export: INT8 weights and activations with float32 input and output.

The app feeds float32 tensors, so the quantisation stays inside the model and
the Kotlin side does not change its I/O. Conversion goes through a SavedModel,
because TensorFlow 2.16 crashes on from_keras_model for some Keras 3 graphs.
"""

from __future__ import annotations

from pathlib import Path

import numpy as np


def export_int8(tf, model, out_path: Path, work_dir: Path, calibration: np.ndarray) -> bytes:
    """Converts a Keras model to INT8 TFLite and writes it to out_path.

    `calibration` holds representative inputs with a leading batch axis of size 1
    per sample, for the activation ranges.
    """
    saved = work_dir / (out_path.stem + "_saved")
    model.export(saved)
    converter = tf.lite.TFLiteConverter.from_saved_model(str(saved))
    converter.optimizations = [tf.lite.Optimize.DEFAULT]

    def representative():
        for sample in calibration:
            yield [sample[None].astype(np.float32)]

    converter.representative_dataset = representative
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
    converter.inference_input_type = tf.float32
    converter.inference_output_type = tf.float32
    data = converter.convert()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(data)
    return data


def run_tflite(tf, data: bytes, inputs: np.ndarray) -> np.ndarray:
    """Runs a TFLite model on a batch, one sample at a time, as the app does."""
    interpreter = tf.lite.Interpreter(model_content=data)
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]
    out = interpreter.get_output_details()[0]
    results = []
    for sample in inputs:
        interpreter.set_tensor(inp["index"], sample[None].astype(np.float32))
        interpreter.invoke()
        results.append(interpreter.get_tensor(out["index"])[0].copy())
    return np.stack(results)


def int8_tensor_count(tf, data: bytes) -> tuple[int, int]:
    """Returns (INT8 tensors, all tensors), to confirm the model is really quantised."""
    interpreter = tf.lite.Interpreter(model_content=data)
    details = interpreter.get_tensor_details()
    int8 = sum(1 for d in details if d["dtype"] == np.int8)
    return int8, len(details)
