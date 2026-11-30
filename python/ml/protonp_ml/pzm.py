"""PZM1 and PZS1: weight formats read by the Rust zero-overhead (ZOI) runtime.

Little-endian throughout.

PZM1, a dense network
    header (16 bytes)
        magic        4 bytes  b"PZM1"
        version      u32      1
        layer_count  u32
        input_dim    u32
    per layer
        in_dim       u32
        out_dim      u32
        activation   u32      0 = linear, 1 = relu
        weights      f32 x (out_dim * in_dim), row-major [out][in]
        bias         f32 x out_dim

PZS1, a set encoder (DeepSets): a shared per-element network phi, mean pooling
over the set, then a network rho on the pooled vector.
    header (12 bytes)
        magic        4 bytes  b"PZS1"
        version      u32      1
        phi_len      u32      byte length of the phi PZM1 block that follows
    phi block        PZM1     applied to each element
    rho block        PZM1     applied to the mean of the phi outputs

Input and output standardisation is folded into the first and last layers when
exporting, so the runtime takes raw values and returns raw outputs. The last
layer's output is returned as-is. Any softmax or temperature is applied by the caller.
"""

from __future__ import annotations

import struct
from dataclasses import dataclass
from pathlib import Path

import numpy as np

MAGIC = b"PZM1"
SET_MAGIC = b"PZS1"
VERSION = 1
LINEAR = 0
RELU = 1


@dataclass
class Layer:
    weights: np.ndarray  # shape (out_dim, in_dim), float32
    bias: np.ndarray  # shape (out_dim,), float32
    activation: int = LINEAR


def from_keras_dense(kernel: np.ndarray, bias: np.ndarray, activation: str) -> Layer:
    """Converts a Keras Dense kernel (in, out) into a PZM layer (out, in)."""
    act = RELU if activation == "relu" else LINEAR
    return Layer(
        weights=np.asarray(kernel, dtype=np.float64).T.copy(),
        bias=np.asarray(bias, dtype=np.float64).copy(),
        activation=act,
    )


def fold_input_scale(layer: Layer, scale: np.ndarray) -> Layer:
    """Absorbs an elementwise input scale into the first layer.

    The network then takes raw inputs x where it used to take x * scale.
    """
    scale = np.asarray(scale, dtype=np.float64)
    return Layer(weights=layer.weights * scale[None, :], bias=layer.bias.copy(),
                 activation=layer.activation)


def fold_input_affine(layer: Layer, mean: np.ndarray, std: np.ndarray) -> Layer:
    """Absorbs an input standardisation (x - mean) / std into the first layer.

    The network then takes raw inputs x where it used to take (x - mean) / std.
    """
    mean = np.asarray(mean, dtype=np.float64)
    std = np.asarray(std, dtype=np.float64)
    weights = layer.weights / std[None, :]
    bias = layer.bias - layer.weights @ (mean / std)
    return Layer(weights=weights, bias=bias, activation=layer.activation)


def fold_output_affine(layer: Layer, scale: np.ndarray, shift: np.ndarray) -> Layer:
    """Absorbs an output affine map into the last layer.

    The network then returns scale * y + shift, where it used to return y.
    """
    scale = np.asarray(scale, dtype=np.float64)
    shift = np.asarray(shift, dtype=np.float64)
    return Layer(weights=layer.weights * scale[:, None],
                 bias=layer.bias * scale + shift, activation=layer.activation)


def write_pzm(path: Path, input_dim: int, layers: list[Layer]) -> int:
    """Writes a PZM1 file and returns its size in bytes."""
    path.parent.mkdir(parents=True, exist_ok=True)
    data = encode_pzm(input_dim, layers)
    path.write_bytes(data)
    return len(data)


def encode_pzm(input_dim: int, layers: list[Layer]) -> bytes:
    _check_chain(input_dim, layers)
    buf = bytearray()
    buf += struct.pack("<4sIII", MAGIC, VERSION, len(layers), input_dim)
    for layer in layers:
        out_dim, in_dim = layer.weights.shape
        buf += struct.pack("<III", in_dim, out_dim, layer.activation)
        buf += layer.weights.astype("<f4").tobytes()
        buf += layer.bias.astype("<f4").tobytes()
    return bytes(buf)


def write_pzs(path: Path, phi: bytes, rho: bytes) -> int:
    """Writes a PZS1 file from two PZM1 blocks."""
    path.parent.mkdir(parents=True, exist_ok=True)
    data = SET_MAGIC + struct.pack("<II", VERSION, len(phi)) + phi + rho
    path.write_bytes(data)
    return len(data)


def forward(data: bytes, x: np.ndarray) -> np.ndarray:
    """Reference forward pass for a PZM1 network, mirroring the Rust runtime."""
    h = np.asarray(x, dtype=np.float64)
    for layer in read_pzm(data):
        h = layer.weights @ h + layer.bias
        if layer.activation == RELU:
            h = np.maximum(h, 0.0)
    return h


def forward_set(data: bytes, elements: np.ndarray) -> np.ndarray:
    """Reference forward pass for a PZS1 set encoder, mirroring the Rust runtime.

    `elements` has shape (count, element_dim). Returns the rho output.
    """
    phi_block, rho_block = split_pzs(data)
    phi = read_pzm(phi_block)
    pooled = np.zeros(phi[-1].weights.shape[0])
    for element in np.asarray(elements, dtype=np.float64):
        h = element
        for layer in phi:
            h = layer.weights @ h + layer.bias
            if layer.activation == RELU:
                h = np.maximum(h, 0.0)
        pooled += h
    pooled /= len(elements)
    h = pooled
    for layer in read_pzm(rho_block):
        h = layer.weights @ h + layer.bias
        if layer.activation == RELU:
            h = np.maximum(h, 0.0)
    return h


def split_pzs(data: bytes) -> tuple[bytes, bytes]:
    magic, version, phi_len = struct.unpack_from("<4sII", data, 0)
    if magic != SET_MAGIC or version != VERSION:
        raise ValueError("not a PZS1 file")
    start = 12
    return data[start:start + phi_len], data[start + phi_len:]


def read_pzm(data: bytes) -> list[Layer]:
    magic, version, count, input_dim = struct.unpack_from("<4sIII", data, 0)
    if magic != MAGIC or version != VERSION:
        raise ValueError("not a PZM1 file")
    offset = 16
    layers: list[Layer] = []
    prev = input_dim
    for _ in range(count):
        in_dim, out_dim, activation = struct.unpack_from("<III", data, offset)
        offset += 12
        if in_dim != prev:
            raise ValueError("layer input does not match previous output")
        n = out_dim * in_dim
        weights = np.frombuffer(data, dtype="<f4", count=n, offset=offset).reshape(out_dim, in_dim)
        offset += 4 * n
        bias = np.frombuffer(data, dtype="<f4", count=out_dim, offset=offset)
        offset += 4 * out_dim
        layers.append(Layer(weights=weights.astype(np.float64), bias=bias.astype(np.float64),
                            activation=activation))
        prev = out_dim
    if offset != len(data):
        raise ValueError("trailing bytes after the last layer")
    return layers


def _check_chain(input_dim: int, layers: list[Layer]) -> None:
    prev = input_dim
    for layer in layers:
        out_dim, in_dim = layer.weights.shape
        if in_dim != prev:
            raise ValueError("layer input does not match previous output")
        if layer.bias.shape != (out_dim,):
            raise ValueError("bias shape does not match weights")
        prev = out_dim
