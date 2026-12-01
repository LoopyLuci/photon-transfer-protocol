"""Trains M7, the fountain degree selector, and exports it for the Rust runtime.

Input (raw, in this order): erasure rate in [0, 0.6], mean erasure burst length in
[1, 8] packets, log2 of the source symbol count k.
Output: one predicted reception overhead per distribution in BANK (received packets
needed divided by k, so 1.0 is perfect). The runtime picks the distribution with the
lowest predicted overhead.

Labels come from simulation with the codec's own neighbour generator (a Python
port of core/src/codec/lt.rs). Each state is run through every distribution on the
same loss realisation, so the comparison is paired. A distribution that fails to
decode within the transmission budget is scored MAX_OVERHEAD.

This is supervised distillation from simulated outcomes, not the reinforcement
learning loop in IDEA.txt. It is the first step that the RL agent would refine on
real completion times.

The bank is a wire-format change: the packet header must carry the distribution id.
Until the codec does that, only BANK[0] (the current codec distribution) is usable.

Artifacts (under --out):
    m07_fountain_policy.bin   PZM1 weights, one output per distribution
    m07_report.json           regret of the learned selector against the oracle and the fixed codec distribution
"""

from __future__ import annotations

import argparse
import json
import math
from bisect import bisect_right
from pathlib import Path

import numpy as np

MASK = (1 << 64) - 1
DOMAIN = 0x5054_4C54_0000_0001  # DOMAIN in core/src/codec/lt.rs

# (C, DELTA) pairs for the robust soliton. BANK[0] is the codec's current distribution.
BANK = [(0.1, 0.5), (0.03, 0.1), (0.3, 0.9), (0.1, 0.1)]
MAX_OVERHEAD = 6.0  # scored for a failed decode, and the transmission budget in symbols per k
FEATURES = 3
K_CHOICES = (16, 32, 64, 128)


class SplitMix64:
    """Port of SplitMix64 in core/src/codec/lt.rs. Its output is part of the wire contract."""

    def __init__(self, seed: int):
        self.state = seed & MASK

    def next_u64(self) -> int:
        self.state = (self.state + 0x9E37_79B9_7F4A_7C15) & MASK
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58_476D_1CE4_E5B9) & MASK
        z = ((z ^ (z >> 27)) * 0x94D0_49BB_1331_11EB) & MASK
        return z ^ (z >> 31)

    def next_unit(self) -> float:
        return (self.next_u64() >> 11) / float(1 << 53)


def degree_cdf(k: int, c: float, delta: float) -> list[float]:
    """Cumulative robust soliton for k symbols, mirroring degree_cdf in lt.rs."""
    if k <= 1:
        return [1.0]
    kf = float(k)
    r = c * math.log(kf / delta) * math.sqrt(kf)
    spike = math.floor(kf / r) if r > 0 else float("inf")
    mass = [0.0] * k
    mass[0] = 1.0 / kf
    for d in range(2, k + 1):
        mass[d - 1] = 1.0 / (d * (d - 1.0))
    for d in range(1, k + 1):
        if d < spike:
            mass[d - 1] += r / (kf * d)
        elif d == spike:
            mass[d - 1] += r * max(math.log(r / delta), 0.0) / kf
    total = sum(mass)
    acc = 0.0
    cdf = []
    for m in mass:
        acc += m / total
        cdf.append(acc)
    return cdf


def neighbours(seq: int, k: int, cdf: list[float]) -> list[int]:
    """Sorted, distinct source indices for packet seq, mirroring neighbours in lt.rs."""
    rng = SplitMix64(DOMAIN ^ seq)
    u = rng.next_unit()
    degree = min(bisect_right(cdf, u) + 1, len(cdf))
    taken = [False] * k
    chosen: list[int] = []
    while len(chosen) < degree:
        index = rng.next_u64() % k
        if not taken[index]:
            taken[index] = True
            chosen.append(index)
    chosen.sort()
    return chosen


def decode_count(k: int, cdf: list[float], received: list[int]) -> int | None:
    """Peeling decode. Returns how many received packets it took to finish, or None."""
    solved = [False] * k
    n_solved = 0
    eqs: list[set[int] | None] = []
    by_symbol: list[list[int]] = [[] for _ in range(k)]
    for count, seq in enumerate(received, start=1):
        unknown = {i for i in neighbours(seq, k, cdf) if not solved[i]}
        if not unknown:
            continue
        queue: list[int] = []
        if len(unknown) == 1:
            queue.append(next(iter(unknown)))
        else:
            eid = len(eqs)
            eqs.append(unknown)
            for i in unknown:
                by_symbol[i].append(eid)
        while queue:
            s = queue.pop()
            if solved[s]:
                continue
            solved[s] = True
            n_solved += 1
            for eid in by_symbol[s]:
                eq = eqs[eid]
                if eq is None:
                    continue
                eq.discard(s)
                if len(eq) == 1:
                    queue.append(next(iter(eq)))
                    eqs[eid] = None
                elif not eq:
                    eqs[eid] = None
            by_symbol[s] = []
        if n_solved == k:
            return count
    return None


def gilbert_elliott_losses(p: float, burst: float, n: int, rng: np.random.Generator) -> np.ndarray:
    """Boolean loss mask with stationary loss p and mean loss-burst length burst."""
    if p <= 0.0:
        return np.zeros(n, dtype=bool)
    p_bad_to_good = 1.0 / max(burst, 1.0)
    p_good_to_bad = p * p_bad_to_good / (1.0 - p)
    losses = np.zeros(n, dtype=bool)
    bad = rng.random() < p
    draws = rng.random(n)
    for i in range(n):
        if bad:
            losses[i] = True
            bad = draws[i] >= p_bad_to_good
        else:
            bad = draws[i] < p_good_to_bad
    return losses


def simulate_state(p: float, burst: float, k: int, rng: np.random.Generator) -> np.ndarray:
    """Overhead for each BANK entry on one shared loss realisation."""
    budget = int(MAX_OVERHEAD * k)
    lost = gilbert_elliott_losses(p, burst, budget, rng)
    received = [seq for seq in range(budget) if not lost[seq]]
    overheads = np.empty(len(BANK), dtype=np.float32)
    for j, (c, delta) in enumerate(BANK):
        cdf = degree_cdf(k, c, delta)
        used = decode_count(k, cdf, received)
        overheads[j] = MAX_OVERHEAD if used is None else used / k
    return overheads


def sample_states(n: int, rng: np.random.Generator):
    x = np.zeros((n, FEATURES), dtype=np.float32)
    y = np.zeros((n, len(BANK)), dtype=np.float32)
    for i in range(n):
        p = float(rng.uniform(0.0, 0.6))
        burst = float(rng.uniform(1.0, 8.0))
        k = int(rng.choice(K_CHOICES))
        x[i] = (p, math.log2(burst), math.log2(k))
        y[i] = simulate_state(p, burst, k, rng)
    return x, y


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--train", type=int, default=3000)
    parser.add_argument("--val", type=int, default=600)
    parser.add_argument("--epochs", type=int, default=200)
    parser.add_argument("--seed", type=int, default=20261130)
    args = parser.parse_args()

    import tensorflow as tf

    from protonp_ml import pzm

    tf.keras.utils.set_random_seed(args.seed)
    x_train, y_train = sample_states(args.train, np.random.default_rng(args.seed))
    x_val, y_val = sample_states(args.val, np.random.default_rng(args.seed + 1))

    x_mean = x_train.mean(axis=0)
    x_std = x_train.std(axis=0) + 1e-6

    inputs = tf.keras.Input(shape=(FEATURES,))
    h = tf.keras.layers.Dense(32, activation="relu")(inputs)
    h = tf.keras.layers.Dense(32, activation="relu")(h)
    outputs = tf.keras.layers.Dense(len(BANK))(h)
    model = tf.keras.Model(inputs, outputs)
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3), loss="mse")
    model.fit(
        (x_train - x_mean) / x_std, y_train,
        validation_data=((x_val - x_mean) / x_std, y_val),
        epochs=args.epochs, batch_size=128, shuffle=True,
        callbacks=[
            tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", patience=10, factor=0.5),
            tf.keras.callbacks.EarlyStopping(monitor="val_loss", patience=25,
                                             restore_best_weights=True),
        ],
        verbose=0,
    )

    dense = [layer for layer in model.layers if isinstance(layer, tf.keras.layers.Dense)]
    layers = [
        pzm.fold_input_affine(pzm.from_keras_dense(*dense[0].get_weights(), "relu"),
                              x_mean, x_std),
        pzm.from_keras_dense(*dense[1].get_weights(), "relu"),
        pzm.from_keras_dense(*dense[2].get_weights(), "linear"),
    ]
    args.out.mkdir(parents=True, exist_ok=True)
    path = args.out / "m07_fountain_policy.bin"
    size = pzm.write_pzm(path, FEATURES, layers)
    data = path.read_bytes()

    raw = np.array([pzm.forward(data, x) for x in x_val])
    keras_raw = model.predict((x_val - x_mean) / x_std, verbose=0)
    max_export_error = float(np.abs(raw - keras_raw).max())
    if max_export_error > 1e-3:
        raise RuntimeError(f"exported weights disagree with Keras (max error {max_export_error})")

    chosen = raw.argmin(axis=1)
    oracle = y_val.argmin(axis=1)
    rows = np.arange(len(y_val))
    report = {
        "train_states": args.train,
        "val_states": args.val,
        "bank": [list(entry) for entry in BANK],
        "weights_bytes": size,
        "val_mean_overhead_oracle": float(y_val.min(axis=1).mean()),
        "val_mean_overhead_chosen": float(y_val[rows, chosen].mean()),
        "val_mean_overhead_fixed_codec_distribution": float(y_val[:, 0].mean()),
        "val_choice_matches_oracle": float((chosen == oracle).mean()),
        "val_choice_fraction_per_distribution": [float((chosen == j).mean()) for j in range(len(BANK))],
        "val_decode_failures_chosen": float((y_val[rows, chosen] >= MAX_OVERHEAD).mean()),
        "export_max_error": max_export_error,
    }
    (args.out / "m07_report.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)


if __name__ == "__main__":
    main()
