"""Qt-free core of the PTP desktop app.

Everything here drives the `protonp` CLI as a subprocess, so the GUI never
re-implements the codec and behaves exactly like the command line. Nothing in
this module imports Qt, which keeps it unit-testable on machines without a
display.
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
from dataclasses import dataclass, field
from pathlib import Path
from typing import Sequence

ALPHABETS: tuple[str, ...] = ("dense64", "dense-plus128", "readable52")
DEFAULT_SYMBOL_BYTES = 7500
DEFAULT_OVERHEAD = 1.3
DEFAULT_FACES = 4

_REPO_ROOT = Path(__file__).resolve().parent.parent.parent
_EXE_NAME = "protonp.exe" if os.name == "nt" else "protonp"

_ENCODED_RE = re.compile(r"Encoded (\d+) bytes")
_DECODED_RE = re.compile(r"Decoded (\d+) bytes")
_INSPECT_RE = re.compile(r"^\s*([a-z_0-9]+):\s*(.+?)\s*$", re.MULTILINE)


class BackendError(RuntimeError):
    """Raised for invalid input or a missing codec binary."""


@dataclass(frozen=True)
class CommandResult:
    argv: tuple[str, ...]
    returncode: int
    stdout: str
    stderr: str

    @property
    def ok(self) -> bool:
        return self.returncode == 0

    @property
    def message(self) -> str:
        """The most useful single line: stderr on failure, stdout otherwise."""
        text = self.stderr.strip() if not self.ok else self.stdout.strip()
        return text.splitlines()[-1] if text else ""


@dataclass(frozen=True)
class EncodeSettings:
    symbol_bytes: int = DEFAULT_SYMBOL_BYTES
    overhead: float = DEFAULT_OVERHEAD
    alphabet: str = "dense64"
    compress: bool = True
    key_file: Path | None = None

    def validate(self) -> None:
        if self.symbol_bytes <= 0:
            raise BackendError("Symbol size must be a positive number of bytes.")
        if self.overhead < 1.0:
            raise BackendError("Overhead must be at least 1.0.")
        if self.alphabet not in ALPHABETS:
            raise BackendError(f"Unknown alphabet: {self.alphabet}")


@dataclass
class PacketInfo:
    fields: dict[str, str] = field(default_factory=dict)

    @classmethod
    def parse(cls, text: str) -> "PacketInfo":
        return cls({m.group(1): m.group(2) for m in _INSPECT_RE.finditer(text)})


def find_protonp(explicit: str | Path | None = None) -> Path:
    """Locate the `protonp` binary.

    Search order: an explicit path, the `PROTONP_BIN` environment variable, the
    release build in this repository, then `PATH`.
    """
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    env = os.environ.get("PROTONP_BIN")
    if env:
        candidates.append(Path(env))
    candidates.append(_REPO_ROOT / "core" / "target" / "release" / _EXE_NAME)
    for candidate in candidates:
        if candidate.is_file():
            return candidate.resolve()
    on_path = shutil.which("protonp")
    if on_path:
        return Path(on_path).resolve()
    raise BackendError(
        "The protonp codec binary was not found. Build it with "
        "`cargo build --release --bin protonp` in core/, or set PROTONP_BIN."
    )


class ProtonpBackend:
    """Builds `protonp` command lines and runs them."""

    def __init__(self, binary: str | Path | None = None, timeout_s: float = 3600.0) -> None:
        self._binary = find_protonp(binary)
        self._timeout_s = timeout_s

    @property
    def binary(self) -> Path:
        return self._binary

    def version(self) -> str:
        return self.run(["--version"]).stdout.strip()

    def self_test(self) -> CommandResult:
        return self.run(["self-test"])

    def encode_static(self, source: Path, out_dir: Path, settings: EncodeSettings) -> CommandResult:
        settings.validate()
        args = ["encode-static", *self._common_encode_args(source, out_dir, settings)]
        return self.run(args)

    def encode_kinetic(
        self,
        source: Path,
        out_dir: Path,
        settings: EncodeSettings,
        faces: int = DEFAULT_FACES,
    ) -> CommandResult:
        settings.validate()
        if faces < 1:
            raise BackendError("Face count must be at least 1.")
        args = [
            "encode-kinetic",
            *self._common_encode_args(source, out_dir, settings),
            "--faces",
            str(faces),
        ]
        return self.run(args)

    def decode(self, packet_dir: Path, out_file: Path, key_file: Path | None = None) -> CommandResult:
        _require_dir(packet_dir)
        args = ["decode", "--input", str(packet_dir), "--output", str(out_file)]
        if key_file is not None:
            args += ["--key-file", str(key_file)]
        return self.run(args)

    def inspect(self, packet_file: Path) -> PacketInfo:
        if not packet_file.is_file():
            raise BackendError(f"Not a packet file: {packet_file}")
        result = self.run(["inspect", str(packet_file)])
        if not result.ok:
            raise BackendError(result.message or "inspect failed")
        return PacketInfo.parse(result.stdout)

    def run(self, args: Sequence[str]) -> CommandResult:
        argv = (str(self._binary), *args)
        try:
            completed = subprocess.run(
                argv,
                capture_output=True,
                text=True,
                timeout=self._timeout_s,
                check=False,
            )
        except subprocess.TimeoutExpired as exc:
            raise BackendError(f"protonp timed out after {self._timeout_s:.0f} s") from exc
        return CommandResult(argv, completed.returncode, completed.stdout, completed.stderr)

    @staticmethod
    def _common_encode_args(source: Path, out_dir: Path, settings: EncodeSettings) -> list[str]:
        _require_file(source)
        args = [
            "--input",
            str(source),
            "--output",
            str(out_dir),
            "--symbol-bytes",
            str(settings.symbol_bytes),
            "--overhead",
            f"{settings.overhead:g}",
            "--alphabet",
            settings.alphabet,
        ]
        if not settings.compress:
            args.append("--no-compress")
        if settings.key_file is not None:
            args += ["--key-file", str(settings.key_file)]
        return args


def encoded_bytes(result: CommandResult) -> int | None:
    match = _ENCODED_RE.search(result.stdout)
    return int(match.group(1)) if match else None


def decoded_bytes(result: CommandResult) -> int | None:
    match = _DECODED_RE.search(result.stdout)
    return int(match.group(1)) if match else None


def _require_file(path: Path) -> None:
    if not path.is_file():
        raise BackendError(f"Input file does not exist: {path}")


def _require_dir(path: Path) -> None:
    if not path.is_dir():
        raise BackendError(f"Packet folder does not exist: {path}")
