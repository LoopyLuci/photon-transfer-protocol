"""Captures real photographs of CGG tiles, with exact labels, for retraining M5.

The simulator (protonp_ml.channel) is close to a camera but not the real thing, and the
shipped M5 reads only about four in ten cells of a photograph of a real tile. This script
collects real captures:

1. Encodes a random payload into a tile and shows it full screen on this PC
   (tile_cycler.ps1).
2. Takes a screenshot of the Android scanner through adb. The scanner shows the live
   camera preview, so the screenshot is a photograph of the tile on the PC screen.
3. Rectifies the tile in each screenshot with the Rust decoder (`protonp decode-photo
   --resampled`), the same registration the app uses.
4. Labels each rectified cell with the symbol the encoder drew there. The payload is
   known, so the label is exact, up to the registration error that the decoder carries.

Artifacts (under --out):
    captures/            the screenshots, one per tile
    rectified/           the rectified 1024 px tiles
    tiles/               the encoded tiles, and their payloads
    cells.npz            cells (uint8, N x 768, RGB interleaved), labels (int64), tile (int64)
    capture_report.json  how many tiles were shown, photographed and rectified
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import time
from pathlib import Path

import numpy as np
from PIL import Image

import train_m05_channel as channel_trainer
import train_m06 as m6
from protonp_ml import codec

HERE = Path(__file__).resolve().parent
DEFAULT_ADB = Path("C:/Users/Server/AppData/Local/Android/Sdk/platform-tools/adb.exe")


def write_control(path: Path, tile_png: Path) -> None:
    """Points the tile viewer at `tile_png`, replacing the control file atomically."""
    temp = path.with_suffix(".tmp")
    temp.write_text(str(tile_png))
    os.replace(temp, path)


def screencap(adb: Path, serial: str) -> bytes:
    result = subprocess.run([str(adb), "-s", serial, "exec-out", "screencap", "-p"],
                            capture_output=True, check=False, timeout=60)
    if result.returncode != 0 or not result.stdout.startswith(b"\x89PNG"):
        raise RuntimeError(f"screencap failed: {result.stderr.decode(errors='replace')}")
    return result.stdout


def rectify(protonp: Path, capture: Path, rectified: Path) -> bool:
    """Writes the rectified tile for `capture`. False when no tile was registered."""
    subprocess.run([str(protonp), "decode-photo", "--input", str(capture),
                    "--resampled", str(rectified)],
                   capture_output=True, check=False, timeout=120)
    return rectified.exists()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--serial", required=True, help="adb serial of the Kindle")
    parser.add_argument("--count", type=int, default=150)
    parser.add_argument("--settle", type=float, default=1.5,
                        help="seconds a tile is shown before it is photographed")
    parser.add_argument("--seed", type=int, default=20261129)
    parser.add_argument("--adb", type=Path, default=DEFAULT_ADB)
    parser.add_argument("--protonp", type=Path,
                        default=HERE.parents[1] / "core" / "target" / "release" / "protonp.exe")
    args = parser.parse_args()

    out = args.out
    for sub in ("captures", "rectified", "tiles"):
        (out / sub).mkdir(parents=True, exist_ok=True)
    control = out / "control.txt"
    control.write_text("")

    viewer = subprocess.Popen(
        ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
         str(HERE / "tile_cycler.ps1"), "-ControlFile", str(control)])
    time.sleep(3.0)

    rng = np.random.default_rng(args.seed)
    payloads: list[bytes] = []
    captures: list[Path] = []
    failed_capture = 0
    started = time.time()
    try:
        for index in range(args.count):
            payload = rng.integers(0, 256, size=m6.CAPACITY, dtype=np.uint8).tobytes()
            tile_png = out / "tiles" / f"t{index:04d}.png"
            tile_png.write_bytes(codec.encode_tile(payload))
            (out / "tiles" / f"t{index:04d}.bin").write_bytes(payload)
            write_control(control, tile_png.resolve())
            time.sleep(args.settle)
            try:
                capture = out / "captures" / f"c{index:04d}.png"
                capture.write_bytes(screencap(args.adb, args.serial))
            except RuntimeError as error:
                failed_capture += 1
                print(f"tile {index}: {error}", flush=True)
                continue
            payloads.append(payload)
            captures.append(capture)
            if (index + 1) % 25 == 0:
                print(f"shown and photographed {index + 1}/{args.count} "
                      f"({time.time() - started:.0f} s)", flush=True)
    finally:
        viewer.terminate()

    cells, labels, tiles = [], [], []
    rectified_count = 0
    for number, (payload, capture) in enumerate(zip(payloads, captures)):
        rectified = out / "rectified" / f"r{number:04d}.png"
        if not rectify(args.protonp, capture, rectified):
            continue
        rectified_count += 1
        image = np.asarray(Image.open(rectified).convert("RGB"), dtype=np.uint8)
        symbols, _ = m6.truth(payload)
        cells.append(channel_trainer.cell_bytes(image))
        labels.append(symbols.astype(np.int64))
        tiles.append(np.full(len(symbols), number, dtype=np.int64))

    np.savez_compressed(out / "cells.npz",
                        cells=np.concatenate(cells) if cells else np.zeros((0, 768), np.uint8),
                        labels=np.concatenate(labels) if labels else np.zeros(0, np.int64),
                        tile=np.concatenate(tiles) if tiles else np.zeros(0, np.int64))
    report = {
        "tiles_shown": len(payloads) + failed_capture,
        "photographed": len(payloads),
        "capture_failures": failed_capture,
        "rectified": rectified_count,
        "cells": int(sum(len(c) for c in cells)),
        "seconds": round(time.time() - started, 1),
    }
    (out / "capture_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
