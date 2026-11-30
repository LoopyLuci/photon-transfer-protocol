"""Screen-camera channel simulator used to make training captures.

A canonical 1024 px tile is placed in a camera frame with rotation and
perspective, then degraded with blur, colour response, glare, occlusion, sensor
noise and JPEG. Each capture is also rectified back to the 1024 px canonical grid
so the real decoder can label it. The rectification uses the known placement, so
the label measures the decoder's failure on the optical channel itself, not on
localisation error.
"""

from __future__ import annotations

import io
import math
from dataclasses import dataclass, field

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

CANVAS = 1024  # camera frame side in pixels
TILE = 1024  # canonical rectified tile side
# The decoder needs cells of roughly 12 px or more in the camera image, so a
# tile of 64 cells needs about 768 px. The range covers near-full-frame tiles
# down to marginal distances.
SIDE_RANGE = (360.0, 960.0)


def _homography(src: np.ndarray, dst: np.ndarray) -> np.ndarray:
    """3x3 matrix H with dst ~ H @ src for four point pairs."""
    rows = []
    rhs = []
    for (x, y), (u, v) in zip(src, dst):
        rows.append([x, y, 1, 0, 0, 0, -u * x, -u * y])
        rhs.append(u)
        rows.append([0, 0, 0, x, y, 1, -v * x, -v * y])
        rhs.append(v)
    h = np.linalg.solve(np.array(rows, dtype=np.float64), np.array(rhs, dtype=np.float64))
    return np.append(h, 1.0).reshape(3, 3)


def _pil_coeffs(matrix: np.ndarray) -> tuple[float, ...]:
    """PIL PERSPECTIVE coefficients for a matrix mapping output to input pixels."""
    m = matrix / matrix[2, 2]
    return (m[0, 0], m[0, 1], m[0, 2], m[1, 0], m[1, 1], m[1, 2], m[2, 0], m[2, 1])


def _apply(matrix: np.ndarray, points: np.ndarray) -> np.ndarray:
    ones = np.ones((points.shape[0], 1))
    proj = (matrix @ np.hstack([points, ones]).T).T
    return proj[:, :2] / proj[:, 2:3]


@dataclass
class Capture:
    frame: Image.Image  # camera frame, CANVAS x CANVAS RGB
    rectified: Image.Image  # TILE x TILE RGB, input to the decoder
    params: dict = field(default_factory=dict)


def render_background(rng: np.random.Generator) -> Image.Image:
    """A camera frame with no tile: paper or a surround, with clutter that is not code-like.

    Used as the negative class for the tile localiser (M2). The clutter is smooth
    shapes, strokes and text-like bars, which look structured but do not decode.
    """
    base = rng.uniform(20, 245, size=3)
    canvas = Image.new("RGB", (CANVAS, CANVAS), tuple(int(v) for v in base))
    draw = ImageDraw.Draw(canvas)
    for _ in range(int(rng.integers(3, 18))):
        colour = tuple(int(v) for v in rng.integers(0, 256, size=3))
        kind = int(rng.integers(0, 3))
        x0, y0 = rng.uniform(0, CANVAS, size=2)
        size = float(rng.uniform(20, 400))
        if kind == 0:
            draw.ellipse([x0, y0, x0 + size, y0 + size * rng.uniform(0.3, 1.0)], fill=colour)
        elif kind == 1:
            draw.rectangle([x0, y0, x0 + size, y0 + size * rng.uniform(0.05, 0.4)], fill=colour)
        else:
            draw.line([x0, y0, x0 + size, y0 + float(rng.uniform(-200, 200))],
                      fill=colour, width=int(rng.integers(2, 14)))
    arr = np.asarray(canvas, dtype=np.float32)
    gradient = np.linspace(0.85, 1.15, CANVAS, dtype=np.float32)[None, :, None]
    arr = np.clip(arr * gradient + rng.normal(0.0, float(rng.uniform(0, 10)), size=arr.shape),
                  0, 255)
    canvas = Image.fromarray(arr.astype(np.uint8))
    if rng.random() < 0.5:
        canvas = canvas.filter(ImageFilter.GaussianBlur(radius=float(rng.uniform(0.3, 2.0))))
    buf = io.BytesIO()
    canvas.save(buf, format="JPEG", quality=int(rng.integers(25, 96)))
    buf.seek(0)
    return Image.open(buf).convert("RGB")


def render_capture(tile: Image.Image, rng: np.random.Generator, clean: bool = False) -> Capture:
    """Degrades one canonical tile into a camera capture with known parameters.

    With clean=True only placement and JPEG-free resampling are applied. That
    mode checks the geometry and the decoder on an undegraded capture.
    """
    side = float(rng.uniform(*SIDE_RANGE))
    s_int = int(round(side))
    perspective = 0.0 if clean else float(rng.uniform(0.0, 0.12))
    theta = 0.0 if clean else math.radians(float(rng.uniform(-30, 30)))
    centre_span = (CANVAS - side) / 2.0
    spill = 0.25 if (not clean and rng.random() < 0.1) else 0.9
    cx = CANVAS / 2.0 + float(rng.uniform(-spill, spill)) * centre_span
    cy = CANVAS / 2.0 + float(rng.uniform(-spill, spill)) * centre_span

    half = s_int / 2.0
    local = np.array([[-half, -half], [half, -half], [half, half], [-half, half]])
    rot = np.array([[math.cos(theta), -math.sin(theta)], [math.sin(theta), math.cos(theta)]])
    jitter = rng.normal(0.0, perspective * s_int, size=(4, 2))
    quad = (local @ rot.T) + jitter + np.array([cx, cy])

    tile_corners = np.array([[0, 0], [s_int, 0], [s_int, s_int], [0, s_int]], dtype=np.float64)
    h_tile_to_canvas = _homography(tile_corners, quad)

    # Background: paper or a dim surround.
    if clean:
        base = 255.0
    elif rng.random() < 0.8:
        base = float(rng.uniform(170, 245))
    else:
        base = float(rng.uniform(20, 70))
    canvas = Image.new("RGB", (CANVAS, CANVAS), (int(base), int(base), int(base)))

    scaled = tile.resize((s_int, s_int), Image.Resampling.LANCZOS)
    inv = np.linalg.inv(h_tile_to_canvas)
    warped = scaled.transform(
        (CANVAS, CANVAS), Image.Transform.PERSPECTIVE, _pil_coeffs(inv), Image.Resampling.BILINEAR
    )
    mask = Image.new("L", scaled.size, 255).transform(
        (CANVAS, CANVAS), Image.Transform.PERSPECTIVE, _pil_coeffs(inv), Image.Resampling.BILINEAR
    )
    canvas.paste(warped, (0, 0), mask)

    params: dict = {
        "side": side,
        "perspective": perspective,
        "theta": float(theta),
        "clean": clean,
        # Tile corners on the canvas, clockwise from top left: TL, TR, BR, BL.
        "quad": quad.tolist(),
    }

    # Occlusion: paint a random sub-rectangle of the tile.
    occl_frac = 0.0
    if not clean and rng.random() < 0.25:
        occl_frac = float(rng.uniform(0.02, 0.35))
        fill = tuple(int(v) for v in rng.integers(0, 256, size=3))
        ratio = float(rng.uniform(0.5, 2.0))
        area = occl_frac * s_int * s_int
        w = min(s_int, math.sqrt(area * ratio))
        hgt = min(s_int, area / max(w, 1e-6))
        ox = float(rng.uniform(0, max(s_int - w, 0)))
        oy = float(rng.uniform(0, max(s_int - hgt, 0)))
        patch = np.array([[ox, oy], [ox + w, oy], [ox + w, oy + hgt], [ox, oy + hgt]])
        patch_canvas = _apply(h_tile_to_canvas, patch)
        ImageDraw.Draw(canvas).polygon([tuple(p) for p in patch_canvas], fill=fill)
        occl_frac = float((w * hgt) / (s_int * s_int))
    params["occlusion"] = occl_frac

    # Glare: a soft bright blob that can wash out cells.
    amp = 0.0
    if not clean and rng.random() < 0.25:
        arr = np.asarray(canvas, dtype=np.float32)
        gx, gy = rng.uniform(0, CANVAS, size=2)
        radius = float(rng.uniform(0.2, 0.6)) * side
        amp = float(rng.uniform(60, 150))
        yy, xx = np.mgrid[0:CANVAS, 0:CANVAS]
        blob = amp * np.exp(-((xx - gx) ** 2 + (yy - gy) ** 2) / (2 * radius * radius))
        arr += blob[..., None]
        canvas = Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8))
    params["glare"] = amp

    # Optical blur in canvas pixels (PIL radius ~ Gaussian sigma).
    blur_canvas = 0.0
    if not clean and rng.random() < 0.6:
        blur_canvas = float(rng.uniform(0.0, 2.5))
    if blur_canvas > 0.05:
        canvas = canvas.filter(ImageFilter.GaussianBlur(radius=blur_canvas))
    params["blur_canvas"] = blur_canvas

    # Colour response: per-channel gain, gamma, bias, and light cross-talk.
    if clean:
        gain, gamma, bias = 1.0, 1.0, 0.0
        crosstalk = np.eye(3)
    else:
        gain = float(rng.uniform(0.55, 1.15))
        gamma = float(rng.uniform(0.8, 1.25))
        bias = float(rng.uniform(-25, 25))
        crosstalk = np.eye(3) + rng.normal(0, 0.03, size=(3, 3))
    arr = np.asarray(canvas, dtype=np.float32) / 255.0
    arr = arr @ crosstalk.T
    arr = np.clip(arr, 0.0, 1.0) ** gamma * 255.0 * gain + bias
    params.update({"gain": gain, "gamma": gamma, "bias": bias})

    # Sensor noise, then JPEG compression of the camera output.
    noise = 0.0
    if not clean and rng.random() < 0.6:
        noise = float(rng.uniform(0, 14))
    arr = arr + rng.normal(0.0, noise, size=arr.shape)
    canvas = Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8))
    params["noise"] = noise

    quality = 95 if clean else int(rng.integers(25, 96))
    buf = io.BytesIO()
    canvas.save(buf, format="JPEG", quality=quality)
    buf.seek(0)
    canvas = Image.open(buf).convert("RGB")
    params["jpeg_quality"] = quality

    # Rectify with the known placement onto the canonical 1024 px grid. The
    # rectifier maps each canonical output pixel to its canvas position.
    rect_corners = np.array([[0, 0], [TILE, 0], [TILE, TILE], [0, TILE]], dtype=np.float64)
    h_rect_to_canvas = _homography(rect_corners, quad)
    rectified = canvas.transform(
        (TILE, TILE),
        Image.Transform.PERSPECTIVE,
        _pil_coeffs(h_rect_to_canvas),
        Image.Resampling.BILINEAR,
    )
    # Blur in canonical pixels: canvas px scale to the 1024 grid by TILE / side.
    params["blur_sigma"] = blur_canvas * TILE / side
    params["contrast"] = gain
    return Capture(frame=canvas, rectified=rectified, params=params)
