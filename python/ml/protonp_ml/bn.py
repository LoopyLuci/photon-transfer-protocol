"""Batch-norm statistics for models trained with a custom training loop.

With MobileNetV3 trained through a tf.function loop, the batch-norm moving
statistics did not match the activations seen at inference. The network then
produced the same output for every frame in inference mode (M1 validation AUC
0.62), while the training-mode predictions on the same frames reached AUC 0.9999.
Re-estimating the statistics from training inputs fixed it (M1 validation AUC
0.92). The root cause is not yet identified; this is the workaround.

`recalibrate_batchnorm` runs the training inputs through the model in training
mode with a cumulative average, so each batch-norm layer's moving mean and
variance become the average over all the batches. The weights do not change.
"""

from __future__ import annotations


def recalibrate_batchnorm(tf, model, batches) -> int:
    """Re-estimates every BatchNormalization layer from `batches` (an iterable of input arrays).

    Returns the number of batch-norm layers updated.
    """
    layers = [layer for layer in model.layers if isinstance(layer, tf.keras.layers.BatchNormalization)]
    saved = [layer.momentum for layer in layers]
    try:
        for i, batch in enumerate(batches):
            # momentum 0 for the first batch makes the moving statistics that batch's
            # statistics; each later batch then averages in with weight 1 / (i + 1).
            for layer in layers:
                layer.momentum = i / (i + 1.0)
            model(batch, training=True)
    finally:
        for layer, momentum in zip(layers, saved):
            layer.momentum = momentum
    return len(layers)


def binary_auc(scores, labels) -> float:
    """Area under the ROC curve by rank statistic. labels are truthy for positives."""
    import numpy as np

    scores = np.asarray(scores, dtype=np.float64)
    positive = np.asarray(labels) > 0.5
    n_pos = int(positive.sum())
    n_neg = int((~positive).sum())
    if n_pos == 0 or n_neg == 0:
        return float("nan")
    order = np.argsort(scores, kind="stable")
    ranks = np.empty(len(scores), dtype=np.float64)
    ranks[order] = np.arange(1, len(scores) + 1)
    return float((ranks[positive].sum() - n_pos * (n_pos + 1) / 2.0) / (n_pos * n_neg))
