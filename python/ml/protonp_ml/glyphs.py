"""Cell-level augmentation for the shape-colour classifier (M5).

Each training view starts from a ground-truth glyph rendering taken from the
codec's own glyph sheet. It is then put through what a camera does to one cell:
a small rotation, scale and shift, resampling to the camera's cell size, optical
blur, colour response, and sensor noise. The output is a 16 x 16 RGB crop in
[0, 1], which is the M5 input.
"""

from __future__ import annotations

import math

import numpy as np
from PIL import Image, ImageFilter

from protonp_ml import codec

INPUT_SIDE = 16  # M5 cell input side, in pixels
SYMBOL_COUNT = 64  # Dense64: 16 shapes x 4 colours; symbol = (colour << 4) | shape
DENSE_COLOURS = 4


def dense64_symbols() -> range:
    return range(SYMBOL_COUNT)


def glyph_views(sheet: Image.Image, symbol: int, count: int, rng: np.random.Generator) -> np.ndarray:
    """Returns `count` augmented views of one symbol as uint8 (count, 16, 16, 3)."""
    base = codec.glyph_cell(sheet, symbol)
    out = np.empty((count, INPUT_SIDE, INPUT_SIDE, 3), dtype=np.uint8)
    for i in range(count):
        out[i] = _view(base, rng)
    return out


def _view(cell: Image.Image, rng: np.random.Generator) -> np.ndarray:
    size = cell.size[0]

    # Small pose error: rotation, scale and shift of the cell within its window.
    theta = math.radians(float(rng.uniform(-10, 10)))
    scale = float(rng.uniform(0.8, 1.1))
    dx, dy = rng.uniform(-3, 3, size=2)
    cos, sin = math.cos(theta) / scale, math.sin(theta) / scale
    cx = size / 2.0
    # Inverse affine map, as PIL expects: output pixel -> input pixel.
    coeffs = (
        cos, -sin, cx - cos * (cx + dx) + sin * (cx + dy),
        sin, cos, cx - sin * (cx + dx) - cos * (cx + dy),
    )
    posed = cell.transform((size, size), Image.Transform.AFFINE, coeffs,
                           resample=Image.Resampling.BILINEAR, fillcolor=(255, 255, 255))

    # Camera cell size: the cell is resampled down to a few pixels and back up.
    cam = int(rng.integers(8, 25))
    small = posed.resize((cam, cam), Image.Resampling.BILINEAR)
    view = small.resize((INPUT_SIDE, INPUT_SIDE), Image.Resampling.BILINEAR)

    arr = np.asarray(view, dtype=np.float32) / 255.0

    # Optical blur, applied at input resolution.
    if rng.random() < 0.5:
        sigma = float(rng.uniform(0.2, 1.0))
        blurred = Image.fromarray((arr * 255).astype(np.uint8)).filter(
            ImageFilter.GaussianBlur(radius=sigma))
        arr = np.asarray(blurred, dtype=np.float32) / 255.0

    # Colour response: per-channel gain and bias, a gamma curve, and a background level.
    gain = rng.uniform(0.8, 1.2, size=3).astype(np.float32)
    bias = float(rng.uniform(-0.08, 0.08))
    gamma = float(rng.uniform(0.8, 1.25))
    arr = np.clip(arr, 0.0, 1.0) ** gamma
    arr = arr * gain + bias

    # Sensor noise.
    if rng.random() < 0.6:
        arr = arr + rng.normal(0.0, float(rng.uniform(0.0, 0.06)), size=arr.shape)

    return (np.clip(arr, 0.0, 1.0) * 255.0).astype(np.uint8)
