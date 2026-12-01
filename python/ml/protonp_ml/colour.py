"""Colour science for the chromatic calibrator (M4): sRGB to CIELAB and CIEDE2000.

The palette comes from the codec itself (`PALETTE` in core/src/cgg.rs), so the
calibrator learns the colours that are really printed or displayed.
"""

from __future__ import annotations

import re

import numpy as np

# Reference white, D65.
_WHITE = np.array([0.95047, 1.0, 1.08883])
_M_RGB_XYZ = np.array([
    [0.4124564, 0.3575761, 0.1804375],
    [0.2126729, 0.7151522, 0.0721750],
    [0.0193339, 0.1191920, 0.9503041],
])


def srgb_to_lab(rgb: np.ndarray) -> np.ndarray:
    """Converts sRGB values in [0, 1] (shape (..., 3)) to CIELAB (D65)."""
    rgb = np.asarray(rgb, dtype=np.float64)
    linear = np.where(rgb <= 0.04045, rgb / 12.92, ((rgb + 0.055) / 1.055) ** 2.4)
    xyz = linear @ _M_RGB_XYZ.T / _WHITE
    f = np.where(xyz > 0.008856, np.cbrt(xyz), 7.787 * xyz + 16.0 / 116.0)
    lab = np.stack([
        116.0 * f[..., 1] - 16.0,
        500.0 * (f[..., 0] - f[..., 1]),
        200.0 * (f[..., 1] - f[..., 2]),
    ], axis=-1)
    return lab


def delta_e00(lab1: np.ndarray, lab2: np.ndarray) -> np.ndarray:
    """CIEDE2000 colour difference (Sharma, Wu and Dalal, 2005), kL = kC = kH = 1."""
    lab1 = np.asarray(lab1, dtype=np.float64)
    lab2 = np.asarray(lab2, dtype=np.float64)
    l1, a1, b1 = lab1[..., 0], lab1[..., 1], lab1[..., 2]
    l2, a2, b2 = lab2[..., 0], lab2[..., 1], lab2[..., 2]

    c1 = np.hypot(a1, b1)
    c2 = np.hypot(a2, b2)
    c_bar = (c1 + c2) / 2.0
    c_bar7 = c_bar ** 7
    g = 0.5 * (1.0 - np.sqrt(c_bar7 / (c_bar7 + 25.0 ** 7)))
    a1p = (1.0 + g) * a1
    a2p = (1.0 + g) * a2
    c1p = np.hypot(a1p, b1)
    c2p = np.hypot(a2p, b2)

    h1p = np.degrees(np.arctan2(b1, a1p)) % 360.0
    h2p = np.degrees(np.arctan2(b2, a2p)) % 360.0
    h1p = np.where(c1p == 0, 0.0, h1p)
    h2p = np.where(c2p == 0, 0.0, h2p)

    dl = l2 - l1
    dc = c2p - c1p
    dh_deg = h2p - h1p
    dh_deg = np.where(dh_deg > 180.0, dh_deg - 360.0, dh_deg)
    dh_deg = np.where(dh_deg < -180.0, dh_deg + 360.0, dh_deg)
    dh_deg = np.where(c1p * c2p == 0, 0.0, dh_deg)
    dH = 2.0 * np.sqrt(c1p * c2p) * np.sin(np.radians(dh_deg) / 2.0)

    l_bar = (l1 + l2) / 2.0
    c_bar_p = (c1p + c2p) / 2.0
    h_sum = h1p + h2p
    h_bar = np.where(
        c1p * c2p == 0,
        h_sum,
        np.where(
            np.abs(h1p - h2p) <= 180.0,
            h_sum / 2.0,
            np.where(h_sum < 360.0, (h_sum + 360.0) / 2.0, (h_sum - 360.0) / 2.0),
        ),
    )

    t = (
        1.0
        - 0.17 * np.cos(np.radians(h_bar - 30.0))
        + 0.24 * np.cos(np.radians(2.0 * h_bar))
        + 0.32 * np.cos(np.radians(3.0 * h_bar + 6.0))
        - 0.20 * np.cos(np.radians(4.0 * h_bar - 63.0))
    )
    d_theta = 30.0 * np.exp(-(((h_bar - 275.0) / 25.0) ** 2))
    cbp7 = c_bar_p ** 7
    r_c = 2.0 * np.sqrt(cbp7 / (cbp7 + 25.0 ** 7))
    s_l = 1.0 + 0.015 * (l_bar - 50.0) ** 2 / np.sqrt(20.0 + (l_bar - 50.0) ** 2)
    s_c = 1.0 + 0.045 * c_bar_p
    s_h = 1.0 + 0.015 * c_bar_p * t
    r_t = -np.sin(np.radians(2.0 * d_theta)) * r_c

    term_l = dl / s_l
    term_c = dc / s_c
    term_h = dH / s_h
    return np.sqrt(term_l ** 2 + term_c ** 2 + term_h ** 2 + r_t * term_c * term_h)


def codec_palette_srgb() -> np.ndarray:
    """The codec's colour table as sRGB in [0, 1], read from core/src/cgg.rs.

    Reading the constant from source keeps training tied to the codec. A change
    to PALETTE that is not mirrored here fails the check in this function.
    """
    from protonp_ml.codec import REPO_ROOT
    from protonp_ml.glyphs import DENSE_COLOURS

    source = (REPO_ROOT / "core" / "src" / "cgg.rs").read_text(encoding="utf-8")
    block = re.search(r"pub const PALETTE: \[\[u8; 3\]; (\d+)\] = \[(.*?)\];", source, re.S)
    if block is None:
        raise RuntimeError("PALETTE not found in core/src/cgg.rs")
    declared = int(block.group(1))
    triples = re.findall(r"\[(\d+),\s*(\d+),\s*(\d+)\]", block.group(2))
    palette = np.array([[int(r), int(g), int(b)] for r, g, b in triples], dtype=np.float64)
    if declared != DENSE_COLOURS or palette.shape != (DENSE_COLOURS, 3):
        raise RuntimeError(
            f"expected {DENSE_COLOURS} palette inks, cgg.rs declares {declared} "
            f"with {palette.shape[0]} entries"
        )
    return palette / 255.0
