"""Trains M6, the byte erasure predictor for a tile body, and exports PZM1 weights.

Goal. Reed-Solomon repairs twice as many errors as it can flag, so a decoder that
knows which bytes are unreliable can repair more of them. M6 predicts, for each body
byte, the probability that M5's hard decision for it is wrong. The decoder then flags
the most doubtful bytes as erasures in order, under the schedule that cgg::decode_block
already uses (0, 8, 16, 24, 32 erasures per 64-byte-parity codeword).

Input: FEATURES values per body byte, built from M5's 64-way symbol posteriors for the
two 6-bit cells that carry the byte (every body byte spans exactly two cells). The
features are described in body_features() below; the Kotlin side must compute the same.
Output: one logit, the wrong-byte logit. The runtime applies the sigmoid.

Codec mapping. The tile layout is reproduced in Python (the Rust layout, checked in
core/src/cgg.rs): a 58-byte header codeword (16 check bytes, 78 cells), then BLOCKS
codewords of 255 bytes with 64 check bytes, interleaved byte by byte. The Rust encoder
does the actual rendering; the Python copy of the byte layout is checked before training
by rendering clean captures and requiring M5 to read them back correctly.

Data. Random payloads at full capacity, rendered by the Rust encoder, passed through the
screen-camera simulator (protonp_ml.channel), rectified, and read by M5. The channel is
synthetic, so the error statistics are those of the simulator, not of a camera.

Evaluation. A codeword succeeds with erasure set E when 2 * (wrong bytes not in E) + |E|
<= 64, the errors-and-erasures bound of rs.rs. A tile succeeds when all its codewords do.
Strategies compared: no erasures; M5 margin order (the existing rule, approximated from
M5 posteriors); M6 order; and an oracle that knows which bytes are wrong.

Artifacts (under --out):
    m06_neural_ldpc.bin   PZM1 weights (input FEATURES, output 1 logit)
    m06_report.json       self-check, AUC, codeword and tile success per strategy
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import math
import struct
import time
from functools import lru_cache
from pathlib import Path

import numpy as np
from PIL import Image

from protonp_ml import channel, codec, pzm
from protonp_ml.bn import binary_auc

COLS = 64
ROWS = 64
CELLS = COLS * ROWS
CELL_PX = 16
FIDUCIAL_SIDE = 2
BITS = 6  # Dense64
HEADER_BYTES = 42
HEADER_PARITY = 16
BODY_PARITY = 64
BLOCK = 255
DATA_PER_BLOCK = BLOCK - BODY_PARITY
TEMPERATURE = 1.325  # M5's fitted temperature (train_m05_channel.py, m05_channel_report.json)
SCHEDULE = (0, 8, 16, 24, 32)  # erasure counts tried in order, as in cgg::decode_block
FEATURES = 19


def _is_fiducial(col: int, row: int) -> bool:
    return ((col < FIDUCIAL_SIDE or col >= COLS - FIDUCIAL_SIDE)
            and (row < FIDUCIAL_SIDE or row >= ROWS - FIDUCIAL_SIDE))


def _is_margin(col: int, row: int) -> bool:
    beside_col = lambda c: c == FIDUCIAL_SIDE or c + FIDUCIAL_SIDE + 1 == COLS
    beside_row = lambda r: r == FIDUCIAL_SIDE or r + FIDUCIAL_SIDE + 1 == ROWS
    in_col_span = lambda c: c < FIDUCIAL_SIDE or c >= COLS - FIDUCIAL_SIDE
    in_row_span = lambda r: r < FIDUCIAL_SIDE or r >= ROWS - FIDUCIAL_SIDE
    return ((beside_col(col) and in_row_span(row)) or (beside_row(row) and in_col_span(col)))


DATA_CELLS = np.array([c for c in range(CELLS)
                       if not _is_fiducial(c % COLS, c // COLS) and not _is_margin(c % COLS, c // COLS)])
HEADER_CELLS = math.ceil((HEADER_BYTES + HEADER_PARITY) * 8 / BITS)  # 78
BLOCKS = ((len(DATA_CELLS) - HEADER_CELLS) * BITS // 8) // BLOCK  # 11
BODY_BYTES = BLOCKS * BLOCK  # 2805
BODY_SYMBOLS = BODY_BYTES * 8 // BITS  # 3740
CAPACITY = BLOCKS * DATA_PER_BLOCK  # 2101 payload bytes
assert len(DATA_CELLS) == 4064, len(DATA_CELLS)
assert HEADER_CELLS + BODY_SYMBOLS <= len(DATA_CELLS)

BITMAT = ((np.arange(64)[:, None] >> np.arange(BITS)[None, :]) & 1).astype(np.float64)  # (64, 6)
SYMBOL_ROW = (DATA_CELLS // COLS) / (ROWS - 1)
SYMBOL_COL = (DATA_CELLS % COLS) / (COLS - 1)


def _gf_tables() -> tuple[list[int], list[int]]:
    exp = [0] * 512
    log = [0] * 256
    x = 1
    for i in range(255):
        exp[i] = x
        log[x] = i
        x <<= 1
        if x & 0x100:
            x ^= 0x11D
    for i in range(255, 512):
        exp[i] = exp[i - 255]
    return exp, log


GF_EXP, GF_LOG = _gf_tables()


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return GF_EXP[GF_LOG[a] + GF_LOG[b]]


@lru_cache(maxsize=None)
def _generator(parity: int) -> tuple[int, ...]:
    g = [1]
    for i in range(parity):
        root = GF_EXP[i]
        nxt = [0] * (len(g) + 1)
        for j, c in enumerate(g):
            nxt[j] ^= c
            nxt[j + 1] ^= _gf_mul(c, root)
        g = nxt
    return tuple(g)


def rs_encode(data: bytes, parity: int) -> bytes:
    """Mirrors rs::encode in core/src/rs.rs: data followed by the LFSR remainder."""
    g = _generator(parity)
    rem = [0] * parity
    for byte in data:
        feedback = byte ^ rem[0]
        rem = rem[1:] + [0]
        for k in range(parity):
            rem[k] ^= _gf_mul(g[k + 1], feedback)
    return bytes(data) + bytes(rem)


def bytes_to_symbols(data: np.ndarray) -> np.ndarray:
    bits = np.unpackbits(np.asarray(data, dtype=np.uint8))
    pad = (-len(bits)) % BITS
    bits = np.concatenate([bits, np.zeros(pad, dtype=np.uint8)]).reshape(-1, BITS).astype(np.int64)
    weights = (1 << np.arange(BITS - 1, -1, -1)).astype(np.int64)
    return (bits * weights).sum(axis=1).astype(np.uint8)


def symbols_to_bytes(symbols: np.ndarray) -> np.ndarray:
    shifts = np.arange(BITS - 1, -1, -1)
    bits = ((symbols[:, None].astype(np.int64) >> shifts) & 1).astype(np.uint8).reshape(-1)
    return np.packbits(bits[: len(bits) // 8 * 8])


def truth(payload: bytes) -> tuple[np.ndarray, np.ndarray]:
    """Symbols in data-cell order, and the body bytes, exactly as the Rust encoder lays them out."""
    if len(payload) > CAPACITY:
        raise ValueError(f"payload of {len(payload)} bytes exceeds the {CAPACITY}-byte capacity")
    data = payload + bytes(CAPACITY - len(payload))
    codewords = [rs_encode(data[i * DATA_PER_BLOCK:(i + 1) * DATA_PER_BLOCK], BODY_PARITY)
                 for i in range(BLOCKS)]
    body = bytes(codewords[i][j] for j in range(BLOCK) for i in range(BLOCKS))
    header = b"CGG" + bytes([2, 0, BODY_PARITY]) + struct.pack("<I", len(payload)) \
        + hashlib.sha256(payload).digest()
    header_cw = rs_encode(header, HEADER_PARITY)
    symbols = np.concatenate([bytes_to_symbols(np.frombuffer(header_cw, np.uint8)),
                              bytes_to_symbols(np.frombuffer(body, np.uint8))])
    return symbols, np.frombuffer(body, np.uint8).copy()


class Classifier:
    """M5 in NumPy, float32, mirroring the runtime: softmax(logits / temperature)."""

    def __init__(self, data: bytes):
        self.layers = [(layer.weights.astype(np.float32).T.copy(),
                        layer.bias.astype(np.float32),
                        layer.activation == pzm.RELU) for layer in pzm.read_pzm(data)]

    def probs(self, x: np.ndarray) -> np.ndarray:
        h = x
        for weights, bias, relu in self.layers:
            h = h @ weights + bias
            if relu:
                np.maximum(h, 0.0, out=h)
        h = h / TEMPERATURE
        h = h - h.max(axis=1, keepdims=True)
        e = np.exp(h)
        return e / e.sum(axis=1, keepdims=True)


def cell_inputs(rectified: np.ndarray) -> np.ndarray:
    """The header and body cells of a rectified 1024 px tile, as M5 inputs in [0, 1]."""
    grid = rectified.reshape(ROWS, CELL_PX, COLS, CELL_PX, 3).transpose(0, 2, 1, 3, 4)
    grid = grid.reshape(CELLS, CELL_PX * CELL_PX * 3)
    cells = DATA_CELLS[: HEADER_CELLS + BODY_SYMBOLS]
    return grid[cells].astype(np.float32) / 255.0


def body_features(body_probs: np.ndarray, body_row: np.ndarray, body_col: np.ndarray,
                  pmax_all: np.ndarray):
    """Per-byte features. Returns (features (BODY_BYTES, FEATURES), certainty (BODY_BYTES,)).

    certainty is the baseline: the smaller of the two covering symbols' top-1 minus
    top-2 posterior. It stands in for the margin that the Rust decoder uses.
    """
    srt = np.sort(body_probs, axis=1)
    margin = srt[:, -1] - srt[:, -2]
    marg_bits = body_probs @ BITMAT  # P(bit j = 1), LSB index j
    conf = np.abs(2.0 * marg_bits - 1.0)[:, ::-1]  # MSB-first, matching the stream
    entropy = -(body_probs * np.log(body_probs + 1e-12)).sum(axis=1) / math.log(64)

    p = np.arange(BODY_BYTES)
    t = 8 * p[:, None] + np.arange(8)[None, :]
    bit_conf = conf[t // BITS, t % BITS]  # (BODY_BYTES, 8)
    k0 = (8 * p) // BITS
    k1 = k0 + 1
    padded = np.concatenate([[1.0], pmax_all, [1.0]])
    prev_pmax = padded[k0]  # symbol k0 - 1
    next_pmax = padded[k1 + 2]  # symbol k1 + 1
    features = np.column_stack([
        np.sort(bit_conf, axis=1),  # 8
        bit_conf.mean(axis=1),  # 1
        pmax_all[k0], pmax_all[k1],  # 2
        entropy[k0], entropy[k1],  # 2
        prev_pmax, next_pmax,  # 2
        (p % BLOCKS) / (BLOCKS - 1),  # 1, codeword index
        (p // BLOCKS) / (BLOCK - 1),  # 1, byte index in codeword
        body_row[k0], body_col[k0],  # 2
    ]).astype(np.float32)
    certainty = np.minimum(margin[k0], margin[k1])
    return features, certainty


def tile_examples(classifier: Classifier, payload: bytes, rectified: np.ndarray):
    symbols, body_true = truth(payload)
    probs = classifier.probs(cell_inputs(rectified))
    hard = probs.argmax(axis=1)
    head_acc = float((hard[:HEADER_CELLS] == symbols[:HEADER_CELLS]).mean())
    body_acc = float((hard[HEADER_CELLS:] == symbols[HEADER_CELLS:]).mean())
    wrong = symbols_to_bytes(hard[HEADER_CELLS:]) != body_true
    body_probs = probs[HEADER_CELLS:].astype(np.float64)
    pmax_all = body_probs.max(axis=1)
    features, certainty = body_features(body_probs, SYMBOL_ROW[HEADER_CELLS:HEADER_CELLS + BODY_SYMBOLS],
                                        SYMBOL_COL[HEADER_CELLS:HEADER_CELLS + BODY_SYMBOLS], pmax_all)
    return features, wrong, certainty, head_acc, body_acc


def build_set(classifier: Classifier, count: int, rng: np.random.Generator, clean: bool, label: str):
    feats, wrongs, certs, head_accs, body_accs = [], [], [], [], []
    started = time.time()
    for n in range(count):
        payload = rng.integers(0, 256, size=CAPACITY, dtype=np.uint8).tobytes()
        tile = Image.open(io.BytesIO(codec.encode_tile(payload))).convert("RGB")
        capture = channel.render_capture(tile, rng, clean=clean)
        rect = np.asarray(capture.rectified, dtype=np.uint8)
        f, w, c, head_acc, body_acc = tile_examples(classifier, payload, rect)
        feats.append(f)
        wrongs.append(w)
        certs.append(c)
        head_accs.append(head_acc)
        body_accs.append(body_acc)
        if (n + 1) % 100 == 0:
            print(f"{label}: {n + 1}/{count} tiles ({time.time() - started:.0f} s)", flush=True)
    return (np.stack(feats), np.stack(wrongs), np.stack(certs),
            float(np.mean(head_accs)), float(np.mean(body_accs)))


def per_codeword(values: np.ndarray) -> np.ndarray:
    """(tiles, BODY_BYTES) -> (tiles, BLOCKS, BLOCK): codeword i holds stream bytes j * BLOCKS + i."""
    return values.reshape(values.shape[0], BLOCK, BLOCKS).transpose(0, 2, 1)


def strategy_outcomes(wrong: np.ndarray, key: np.ndarray) -> np.ndarray:
    """For each codeword and schedule entry, whether 2 * unflagged errors + erasures <= parity."""
    order = np.argsort(key, axis=-1, kind="stable")
    wrong_sorted = np.take_along_axis(wrong, order, axis=-1).astype(np.int32)
    zeros = np.zeros(wrong.shape[:-1] + (1,), dtype=np.int32)
    cumulative = np.concatenate([zeros, np.cumsum(wrong_sorted, axis=-1)], axis=-1)
    total = wrong.sum(axis=-1).astype(np.int32)
    ok = []
    for s in SCHEDULE:
        unflagged = total - cumulative[..., s]
        ok.append(2 * unflagged + s <= BODY_PARITY)
    return np.stack(ok, axis=-1)


def summarise(ok: np.ndarray) -> dict:
    any_ok = ok.any(axis=-1)
    used = np.array(SCHEDULE)[ok.argmax(axis=-1)]
    return {
        "codeword_success": float(any_ok.mean()),
        "tile_success": float(any_ok.all(axis=-1).mean()),
        "mean_erasures_when_succeeded": float(used[any_ok].mean()) if any_ok.any() else None,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--m5", type=Path, required=True, help="path of m05_classifier_f32.bin")
    parser.add_argument("--train", type=int, default=1000, help="training tiles")
    parser.add_argument("--val", type=int, default=250, help="validation tiles")
    parser.add_argument("--epochs", type=int, default=6)
    parser.add_argument("--batch", type=int, default=2048)
    parser.add_argument("--seed", type=int, default=20261201)
    args = parser.parse_args()

    import tensorflow as tf

    tf.keras.utils.set_random_seed(args.seed)
    started = time.time()
    classifier = Classifier(args.m5.read_bytes())

    # Self-check: the Python copy of the layout must read clean renderings back.
    _, _, _, head_acc, body_acc = build_set(classifier, 12, np.random.default_rng(args.seed + 9),
                                            clean=True, label="clean")
    print(f"clean self-check: header symbols {head_acc:.4f}, body symbols {body_acc:.4f}", flush=True)
    if body_acc < 0.97:
        raise RuntimeError(f"Python codec layout disagrees with the Rust encoder (body {body_acc:.4f})")

    x_train, wrong_train, _, _, _ = build_set(classifier, args.train, np.random.default_rng(args.seed),
                                              clean=False, label="train")
    x_val, wrong_val, cert_val, _, _ = build_set(classifier, args.val, np.random.default_rng(args.seed + 1),
                                                 clean=False, label="val")
    print(f"data: train {x_train.shape}, val {x_val.shape} ({time.time() - started:.0f} s)", flush=True)

    x_mean = x_train.reshape(-1, FEATURES).mean(axis=0)
    x_std = x_train.reshape(-1, FEATURES).std(axis=0) + 1e-6
    flat_x = ((x_train.reshape(-1, FEATURES) - x_mean) / x_std).astype(np.float32)
    flat_y = wrong_train.reshape(-1).astype(np.float32)
    val_x = ((x_val.reshape(-1, FEATURES) - x_mean) / x_std).astype(np.float32)
    val_y = wrong_val.reshape(-1).astype(np.float32)

    inputs = tf.keras.Input(shape=(FEATURES,))
    h = tf.keras.layers.Dense(48, activation="relu")(inputs)
    h = tf.keras.layers.Dense(48, activation="relu")(h)
    outputs = tf.keras.layers.Dense(1)(h)
    model = tf.keras.Model(inputs, outputs, name="m06_erasure_predictor")
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3),
                  loss=tf.keras.losses.BinaryCrossentropy(from_logits=True))
    model.fit(flat_x, flat_y, validation_data=(val_x, val_y), epochs=args.epochs,
              batch_size=args.batch, shuffle=True, verbose=2)

    dense = [layer for layer in model.layers if isinstance(layer, tf.keras.layers.Dense)]
    layers = [
        pzm.fold_input_affine(pzm.from_keras_dense(*dense[0].get_weights(), "relu"), x_mean, x_std),
        pzm.from_keras_dense(*dense[1].get_weights(), "relu"),
        pzm.from_keras_dense(*dense[2].get_weights(), "linear"),
    ]
    args.out.mkdir(parents=True, exist_ok=True)
    path = args.out / "m06_neural_ldpc.bin"
    size = pzm.write_pzm(path, FEATURES, layers)
    data = path.read_bytes()
    exported = pzm.read_pzm(data)

    sample = x_val.reshape(-1, FEATURES)[:4096]
    h_raw = sample.astype(np.float64)
    for layer in exported:
        h_raw = h_raw @ layer.weights.T + layer.bias
        if layer.activation == pzm.RELU:
            h_raw = np.maximum(h_raw, 0.0)
    keras_logits = model.predict(((sample - x_mean) / x_std).astype(np.float32), verbose=0)[:, 0]
    export_error = float(np.abs(h_raw[:, 0] - keras_logits).max())
    if export_error > 1e-3:
        raise RuntimeError(f"exported weights disagree with Keras (max error {export_error})")

    logits_val = np.empty(len(val_x), dtype=np.float64)
    for start in range(0, len(val_x), 1 << 16):
        logits_val[start:start + (1 << 16)] = model.predict(val_x[start:start + (1 << 16)], verbose=0)[:, 0]
    pred_val = (1.0 / (1.0 + np.exp(-logits_val))).reshape(args.val, BODY_BYTES)

    wrong_cw = per_codeword(wrong_val)
    cert_cw = per_codeword(cert_val)
    pred_cw = per_codeword(pred_val)
    oracle_key = -wrong_cw.astype(np.float64)
    outcomes = {
        "no_erasure": summarise(strategy_outcomes(wrong_cw, np.zeros_like(cert_cw))[..., :1]),
        "margin_baseline": summarise(strategy_outcomes(wrong_cw, cert_cw)),
        "model": summarise(strategy_outcomes(wrong_cw, -pred_cw)),
        "oracle": summarise(strategy_outcomes(wrong_cw, oracle_key)),
    }
    report = {
        "train_tiles": args.train,
        "val_tiles": args.val,
        "body_bytes_per_tile": BODY_BYTES,
        "codewords_per_tile": BLOCKS,
        "features": FEATURES,
        "clean_self_check": {"header_symbol_accuracy": head_acc, "body_symbol_accuracy": body_acc},
        "val_wrong_byte_fraction": float(wrong_val.mean()),
        "auc_model": binary_auc(pred_val.reshape(-1), wrong_val.reshape(-1)),
        "auc_margin_baseline": binary_auc(-cert_val.reshape(-1), wrong_val.reshape(-1)),
        "outcomes": outcomes,
        "weights_bytes": size,
        "export_max_error": export_error,
        "seconds": round(time.time() - started, 1),
    }
    (args.out / "m06_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
