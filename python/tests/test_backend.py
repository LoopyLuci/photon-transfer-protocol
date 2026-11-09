"""Tests for the Qt-free backend. The round-trip tests use the real `protonp` binary
and are skipped when it has not been built."""

from __future__ import annotations

from pathlib import Path

import pytest

from ptp_gui import backend

from ptp_gui.backend import (
    ALPHABETS,
    BackendError,
    CommandResult,
    EncodeSettings,
    PacketInfo,
    ProtonpBackend,
    decoded_bytes,
    encoded_bytes,
    find_protonp,
)


def _binary_or_skip() -> ProtonpBackend:
    try:
        return ProtonpBackend()
    except BackendError:
        pytest.skip("protonp binary not built; run `cargo build --release --bin protonp` in core/")


def test_settings_reject_non_positive_symbol_size() -> None:
    with pytest.raises(BackendError):
        EncodeSettings(symbol_bytes=0).validate()


def test_settings_reject_overhead_below_one() -> None:
    with pytest.raises(BackendError):
        EncodeSettings(overhead=0.9).validate()


def test_settings_reject_unknown_alphabet() -> None:
    with pytest.raises(BackendError):
        EncodeSettings(alphabet="emoji").validate()


def test_every_supported_alphabet_validates() -> None:
    for alphabet in ALPHABETS:
        EncodeSettings(alphabet=alphabet).validate()


def test_find_protonp_fails_cleanly_when_nothing_is_installed(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv("PROTONP_BIN", raising=False)
    monkeypatch.setenv("PATH", str(tmp_path))
    monkeypatch.setattr(backend, "_REPO_ROOT", tmp_path)
    with pytest.raises(BackendError, match="protonp codec binary was not found"):
        find_protonp(tmp_path / "missing" / "protonp")


def test_find_protonp_honours_the_environment_variable(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = tmp_path / "protonp"
    fake.write_text("")
    monkeypatch.setenv("PROTONP_BIN", str(fake))
    assert find_protonp() == fake.resolve()


def test_packet_info_parses_inspect_output() -> None:
    text = "seq: 3\nk: 1\nsymbol_bytes: 512\ncompressed: true\n"
    info = PacketInfo.parse(text)
    assert info.fields["k"] == "1"
    assert info.fields["symbol_bytes"] == "512"
    assert info.fields["compressed"] == "true"


def test_byte_counts_are_parsed_from_cli_output() -> None:
    encoded = CommandResult(("protonp",), 0, "Encoded 4096 bytes into 9 packets\n", "")
    decoded = CommandResult(("protonp",), 0, "Decoded 20000 bytes\n", "")
    assert encoded_bytes(encoded) == 4096
    assert decoded_bytes(decoded) == 20000
    assert encoded_bytes(decoded) is None


def test_failed_result_reports_stderr_last_line() -> None:
    result = CommandResult(("protonp",), 1, "", "error: bad key\nerror: transfer incomplete\n")
    assert not result.ok
    assert result.message == "error: transfer incomplete"


def test_round_trip_through_the_real_cli(tmp_path: Path) -> None:
    backend = _binary_or_skip()
    source = tmp_path / "payload.bin"
    payload = bytes(range(256)) * 40
    source.write_bytes(payload)
    packets = tmp_path / "packets"
    restored = tmp_path / "restored.bin"

    encoded = backend.encode_static(source, packets, EncodeSettings(symbol_bytes=512, overhead=2.0))
    assert encoded.ok, encoded.stderr
    assert encoded_bytes(encoded) == len(payload)

    decoded = backend.decode(packets, restored)
    assert decoded.ok, decoded.stderr
    assert restored.read_bytes() == payload


def test_encrypted_round_trip_needs_the_key(tmp_path: Path) -> None:
    backend = _binary_or_skip()
    source = tmp_path / "secret.bin"
    source.write_bytes(b"attack at dawn " * 300)
    key = tmp_path / "key.hex"
    key.write_text("42" * 32)
    wrong = tmp_path / "wrong.hex"
    wrong.write_text("43" * 32)
    packets = tmp_path / "packets"

    settings = EncodeSettings(symbol_bytes=512, overhead=2.0, key_file=key)
    assert backend.encode_static(source, packets, settings).ok

    assert not backend.decode(packets, tmp_path / "bad.bin", wrong).ok
    assert backend.decode(packets, tmp_path / "good.bin", key).ok
    assert (tmp_path / "good.bin").read_bytes() == source.read_bytes()


def test_kinetic_encode_writes_faces(tmp_path: Path) -> None:
    backend = _binary_or_skip()
    source = tmp_path / "payload.bin"
    source.write_bytes(b"\x5a" * 2048)
    out = tmp_path / "faces"

    result = backend.encode_kinetic(source, out, EncodeSettings(symbol_bytes=256), faces=3)
    assert result.ok, result.stderr
    for face in ("face-00", "face-01", "face-02"):
        assert (out / face / "packet-00000.bin").is_file()


def test_inspect_reads_a_real_packet(tmp_path: Path) -> None:
    backend = _binary_or_skip()
    source = tmp_path / "payload.bin"
    source.write_bytes(b"\xab" * 4096)
    out = tmp_path / "out"
    assert backend.encode_static(source, out, EncodeSettings(symbol_bytes=512)).ok

    info = backend.inspect(out / "packet-00000.bin")
    assert info.fields["symbol_bytes"] == "512"
    assert info.fields["encrypted"] == "false"
