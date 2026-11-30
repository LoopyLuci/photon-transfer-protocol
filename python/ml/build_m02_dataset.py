"""Builds the M2 tile-localiser dataset from known geometry.

Positive frames are camera captures of a tile, labelled with its true position,
orientation and size, taken from the channel simulator's placement. Negative
frames are backgrounds with clutter and no tile. Labels come from geometry, so this
does not call the decoder.

Output: <out>/m02_frames.npy (N, 224, 224, 3) uint8 and <out>/m02_targets.npz.
    targets: present (0/1), cx, cy in [0, 1]; cos and sin of the top edge
    orientation; scale = tile side / frame side.
"""

from __future__ import annotations

import argparse
import io
import json
import multiprocessing as mp
import time
from pathlib import Path

import numpy as np
from PIL import Image

from protonp_ml import channel, codec

FRAME_SIDE = 224
TARGETS = 7  # present, cx, cy, cos, sin, scale, unused-for-alignment

_TILES: list[bytes] = []


def _init_worker(tiles: list[bytes]) -> None:
    global _TILES
    _TILES = tiles


def _make_sample(task: tuple[int, int, bool]) -> tuple[np.ndarray, np.ndarray]:
    index, seed, positive = task
    rng = np.random.default_rng(seed)
    if positive:
        tile = Image.open(io.BytesIO(_TILES[index % len(_TILES)])).convert("RGB")
        capture = channel.render_capture(tile, rng)
        frame = capture.frame
        quad = np.asarray(capture.params["quad"], dtype=np.float64)
        side = capture.params["side"]
        corners = quad / channel.CANVAS
        centre = corners.mean(axis=0)
        top = corners[1] - corners[0]
        angle = float(np.arctan2(top[1], top[0]))
        target = [1.0, centre[0], centre[1], np.cos(angle), np.sin(angle),
                  side / channel.CANVAS, 0.0]
    else:
        frame = channel.render_background(rng)
        target = [0.0, 0.5, 0.5, 1.0, 0.0, 0.0, 0.0]
    frame = frame.resize((FRAME_SIDE, FRAME_SIDE), Image.Resampling.BILINEAR)
    return np.asarray(frame, dtype=np.uint8), np.array(target, dtype=np.float32)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--positives", type=int, default=6000)
    parser.add_argument("--negatives", type=int, default=2000)
    parser.add_argument("--tiles", type=int, default=48)
    parser.add_argument("--seed", type=int, default=20261130)
    parser.add_argument("--workers", type=int, default=10)
    args = parser.parse_args()

    args.out.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(args.seed)
    tiles: list[bytes] = []
    while len(tiles) < args.tiles:
        payload = bytes(rng.integers(0, 256, size=int(rng.integers(64, 600)), dtype=np.uint8))
        try:
            tiles.append(codec.encode_tile(payload))
        except RuntimeError:
            continue

    total = args.positives + args.negatives
    positive = np.array([True] * args.positives + [False] * args.negatives)
    order = rng.permutation(total)
    seeds = rng.integers(0, 2**31 - 1, size=total)
    tasks = [(int(i), int(seeds[k]), bool(positive[order[k]])) for k, i in enumerate(range(total))]

    frames = np.lib.format.open_memmap(
        args.out / "m02_frames.npy", mode="w+", dtype=np.uint8,
        shape=(total, FRAME_SIDE, FRAME_SIDE, 3),
    )
    targets = np.zeros((total, TARGETS), dtype=np.float32)
    started = time.time()
    with mp.get_context("spawn").Pool(args.workers, initializer=_init_worker,
                                      initargs=(tiles,)) as pool:
        for i, (frame, row) in enumerate(pool.imap(_make_sample, tasks, chunksize=8)):
            frames[i] = frame
            targets[i] = row
            if (i + 1) % 1000 == 0:
                print(f"{i + 1}/{total} samples ({time.time() - started:.0f} s)", flush=True)
    frames.flush()

    np.savez(args.out / "m02_targets.npz", y=targets)
    summary = {"samples": total, "positives": args.positives, "negatives": args.negatives,
               "frame_side": FRAME_SIDE, "seed": args.seed}
    (args.out / "m02_summary.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary, indent=2), flush=True)


if __name__ == "__main__":
    main()
