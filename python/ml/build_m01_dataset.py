"""Builds the M1 decodability dataset with labels from the real decoder.

Each sample is a degraded camera capture of a known payload. Its label is
whether `protonp decode-tile` recovers the payload from the rectified capture.
Auxiliary targets (blur, contrast, occlusion) come from the channel parameters.

Output: <out>/m01_frames.npy (N, 224, 224, 3) uint8 and <out>/m01_targets.npz.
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

FRAME_SIDE = 224  # M1 input side (IDEA.txt, M1)

_TILES: list[tuple[bytes, bytes]] = []  # (payload, tile PNG) pairs, set per worker


def _init_worker(tiles: list[tuple[bytes, bytes]]) -> None:
    global _TILES
    _TILES = tiles


def _make_sample(task: tuple[int, int]) -> tuple[np.ndarray, np.ndarray]:
    index, seed = task
    rng = np.random.default_rng(seed)
    payload, png = _TILES[index % len(_TILES)]
    tile = Image.open(io.BytesIO(png)).convert("RGB")
    capture = channel.render_capture(tile, rng)
    buf = io.BytesIO()
    capture.rectified.save(buf, format="PNG")
    decoded = codec.decode_tile(buf.getvalue())
    label = 1.0 if decoded == payload else 0.0
    frame = capture.frame.resize((FRAME_SIDE, FRAME_SIDE), Image.Resampling.BILINEAR)
    p = capture.params
    targets = np.array(
        [label, p["blur_sigma"], p["contrast"], p["occlusion"], p["side"]],
        dtype=np.float32,
    )
    return np.asarray(frame, dtype=np.uint8), targets


def _build_tiles(count: int, rng: np.random.Generator) -> list[tuple[bytes, bytes]]:
    tiles: list[tuple[bytes, bytes]] = []
    while len(tiles) < count:
        size = int(rng.integers(64, 600))
        payload = bytes(rng.integers(0, 256, size=size, dtype=np.uint8))
        try:
            png = codec.encode_tile(payload)
        except RuntimeError:
            continue  # did not fit one tile; draw another size
        tiles.append((payload, png))
    return tiles


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--samples", type=int, default=12000)
    parser.add_argument("--tiles", type=int, default=48, help="distinct base payloads")
    parser.add_argument("--seed", type=int, default=20261129)
    parser.add_argument("--workers", type=int, default=max(1, (mp.cpu_count() or 2) - 2))
    args = parser.parse_args()

    args.out.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(args.seed)
    tiles = _build_tiles(args.tiles, rng)
    seeds = rng.integers(0, 2**31 - 1, size=args.samples)
    tasks = [(i, int(seeds[i])) for i in range(args.samples)]

    frames = np.lib.format.open_memmap(
        args.out / "m01_frames.npy", mode="w+", dtype=np.uint8,
        shape=(args.samples, FRAME_SIDE, FRAME_SIDE, 3),
    )
    targets = np.zeros((args.samples, 5), dtype=np.float32)

    started = time.time()
    with mp.get_context("spawn").Pool(
        args.workers, initializer=_init_worker, initargs=(tiles,)
    ) as pool:
        for i, (frame, row) in enumerate(pool.imap(_make_sample, tasks, chunksize=8)):
            frames[i] = frame
            targets[i] = row
            if (i + 1) % 500 == 0:
                rate = (i + 1) / (time.time() - started)
                print(f"{i + 1}/{args.samples} samples, {rate:.1f}/s", flush=True)
    frames.flush()

    np.savez(
        args.out / "m01_targets.npz",
        decodable=targets[:, 0],
        blur_sigma=targets[:, 1],
        contrast=targets[:, 2],
        occlusion=targets[:, 3],
        side=targets[:, 4],
    )
    summary = {
        "samples": args.samples,
        "decodable_fraction": float(targets[:, 0].mean()),
        "tiles": args.tiles,
        "seed": args.seed,
        "frame_side": FRAME_SIDE,
    }
    (args.out / "m01_summary.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
