"""PySide6 desktop front end for the Photon Transfer Protocol codec.

All codec work runs on a worker thread through `ProtonpBackend`, so the window
stays responsive while a large file is encoded or decoded.
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Callable

from PySide6.QtCore import QObject, Qt, QThread, Signal
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QDoubleSpinBox,
    QFileDialog,
    QFormLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMainWindow,
    QMessageBox,
    QPlainTextEdit,
    QPushButton,
    QSpinBox,
    QTabWidget,
    QVBoxLayout,
    QWidget,
)

from .backend import (
    ALPHABETS,
    DEFAULT_FACES,
    DEFAULT_OVERHEAD,
    DEFAULT_SYMBOL_BYTES,
    BackendError,
    CommandResult,
    EncodeSettings,
    PacketInfo,
    ProtonpBackend,
    decoded_bytes,
    encoded_bytes,
)


class Job(QThread):
    """Runs one backend call off the GUI thread and reports its outcome."""

    succeeded = Signal(object)
    failed = Signal(str)

    def __init__(self, action: Callable[[], object], parent: QObject | None = None) -> None:
        super().__init__(parent)
        self._action = action

    def run(self) -> None:
        try:
            self.succeeded.emit(self._action())
        except BackendError as exc:
            self.failed.emit(str(exc))
        except Exception as exc:  # noqa: BLE001 - surface anything unexpected in the UI
            self.failed.emit(f"Unexpected error: {exc}")


class PathRow(QWidget):
    """A line edit with a browse button. `directory` picks folders, not files."""

    def __init__(self, placeholder: str, directory: bool = False, save: bool = False) -> None:
        super().__init__()
        self.edit = QLineEdit()
        self.edit.setPlaceholderText(placeholder)
        self._directory = directory
        self._save = save
        browse = QPushButton("Browse…")
        browse.clicked.connect(self._choose)
        layout = QHBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(self.edit, 1)
        layout.addWidget(browse)

    def path(self) -> Path | None:
        text = self.edit.text().strip()
        return Path(text) if text else None

    def _choose(self) -> None:
        if self._directory:
            chosen = QFileDialog.getExistingDirectory(self, "Choose folder", self.edit.text())
        elif self._save:
            chosen, _ = QFileDialog.getSaveFileName(self, "Save as", self.edit.text())
        else:
            chosen, _ = QFileDialog.getOpenFileName(self, "Choose file", self.edit.text())
        if chosen:
            self.edit.setText(chosen)


class EncodePage(QWidget):
    def __init__(self, backend: ProtonpBackend, log: Callable[[str], None]) -> None:
        super().__init__()
        self._backend = backend
        self._log = log
        self._job: Job | None = None

        self.source = PathRow("File to send")
        self.out_dir = PathRow("Folder for the packet files", directory=True)
        self.key = PathRow("Optional 64-character hex key file")

        self.mode = QComboBox()
        self.mode.addItem("Static (one folder of packets)", "static")
        self.mode.addItem("Kinetic (packets split across faces)", "kinetic")
        self.faces = QSpinBox()
        self.faces.setRange(1, 64)
        self.faces.setValue(DEFAULT_FACES)
        self.symbol_bytes = QSpinBox()
        self.symbol_bytes.setRange(16, 1_000_000)
        self.symbol_bytes.setValue(DEFAULT_SYMBOL_BYTES)
        self.overhead = QDoubleSpinBox()
        self.overhead.setRange(1.0, 10.0)
        self.overhead.setSingleStep(0.05)
        self.overhead.setDecimals(2)
        self.overhead.setValue(DEFAULT_OVERHEAD)
        self.alphabet = QComboBox()
        self.alphabet.addItems(ALPHABETS)
        self.compress = QCheckBox("Compress with zstd before encoding")
        self.compress.setChecked(True)
        self.faces.setEnabled(False)
        self.mode.currentIndexChanged.connect(
            lambda _: self.faces.setEnabled(self.mode.currentData() == "kinetic")
        )

        options = QFormLayout()
        options.addRow("Mode", self.mode)
        options.addRow("Faces", self.faces)
        options.addRow("Symbol size (bytes)", self.symbol_bytes)
        options.addRow("Overhead", self.overhead)
        options.addRow("Alphabet", self.alphabet)
        options.addRow("", self.compress)

        files = QFormLayout()
        files.addRow("Input file", self.source)
        files.addRow("Output folder", self.out_dir)
        files.addRow("Encryption key", self.key)

        self.run_button = QPushButton("Encode")
        self.run_button.setDefault(True)
        self.run_button.clicked.connect(self._start)

        layout = QVBoxLayout(self)
        layout.addWidget(_group("Files", files))
        layout.addWidget(_group("Encoding", options))
        layout.addWidget(self.run_button, 0, Qt.AlignRight)
        layout.addStretch(1)

    def _start(self) -> None:
        source = self.source.path()
        out_dir = self.out_dir.path()
        if source is None or out_dir is None:
            QMessageBox.warning(self, "Missing paths", "Choose an input file and an output folder.")
            return
        settings = EncodeSettings(
            symbol_bytes=self.symbol_bytes.value(),
            overhead=self.overhead.value(),
            alphabet=self.alphabet.currentText(),
            compress=self.compress.isChecked(),
            key_file=self.key.path(),
        )
        kinetic = self.mode.currentData() == "kinetic"
        faces = self.faces.value()

        def action() -> CommandResult:
            if kinetic:
                return self._backend.encode_kinetic(source, out_dir, settings, faces)
            return self._backend.encode_static(source, out_dir, settings)

        self._run(action, lambda result: self._finished(result, source))

    def _finished(self, result: CommandResult, source: Path) -> None:
        if result.ok:
            size = encoded_bytes(result)
            detail = f"{size:,} bytes" if size is not None else "done"
            self._log(f"Encoded {source.name}: {detail}")
        else:
            self._log(f"Encode failed: {result.message}")

    def _run(self, action: Callable[[], object], on_done: Callable[[object], None]) -> None:
        self.run_button.setEnabled(False)
        self._job = Job(action, self)
        self._job.succeeded.connect(on_done)
        self._job.failed.connect(lambda msg: self._log(f"Error: {msg}"))
        self._job.finished.connect(lambda: self.run_button.setEnabled(True))
        self._job.start()


class DecodePage(QWidget):
    def __init__(self, backend: ProtonpBackend, log: Callable[[str], None]) -> None:
        super().__init__()
        self._backend = backend
        self._log = log
        self._job: Job | None = None

        self.packets = PathRow("Folder that holds the packet files", directory=True)
        self.output = PathRow("File to write the recovered data to", save=True)
        self.key = PathRow("Key file, if the transfer was encrypted")

        files = QFormLayout()
        files.addRow("Packet folder", self.packets)
        files.addRow("Recovered file", self.output)
        files.addRow("Encryption key", self.key)

        self.run_button = QPushButton("Decode")
        self.run_button.setDefault(True)
        self.run_button.clicked.connect(self._start)

        layout = QVBoxLayout(self)
        layout.addWidget(_group("Files", files))
        layout.addWidget(self.run_button, 0, Qt.AlignRight)
        layout.addStretch(1)

    def _start(self) -> None:
        packets = self.packets.path()
        output = self.output.path()
        if packets is None or output is None:
            QMessageBox.warning(self, "Missing paths", "Choose a packet folder and an output file.")
            return
        key = self.key.path()

        self.run_button.setEnabled(False)
        self._job = Job(lambda: self._backend.decode(packets, output, key), self)
        self._job.succeeded.connect(lambda result: self._finished(result, output))
        self._job.failed.connect(lambda msg: self._log(f"Error: {msg}"))
        self._job.finished.connect(lambda: self.run_button.setEnabled(True))
        self._job.start()

    def _finished(self, result: CommandResult, output: Path) -> None:
        if result.ok:
            size = decoded_bytes(result)
            detail = f"{size:,} bytes" if size is not None else "done"
            self._log(f"Recovered {output.name}: {detail}")
        else:
            self._log(f"Decode failed: {result.message}")


class InspectPage(QWidget):
    def __init__(self, backend: ProtonpBackend, log: Callable[[str], None]) -> None:
        super().__init__()
        self._backend = backend
        self._log = log

        self.packet = PathRow("A single packet-NNNNN.bin file")
        self.table = QPlainTextEdit()
        self.table.setReadOnly(True)
        self.table.setPlaceholderText("Packet header fields appear here.")

        inspect_button = QPushButton("Inspect")
        inspect_button.setDefault(True)
        inspect_button.clicked.connect(self._inspect)

        selection = QFormLayout()
        selection.addRow("Packet file", self.packet)

        layout = QVBoxLayout(self)
        layout.addWidget(_group("Packet", selection))
        layout.addWidget(inspect_button, 0, Qt.AlignRight)
        layout.addWidget(self.table, 1)

    def _inspect(self) -> None:
        packet = self.packet.path()
        if packet is None:
            QMessageBox.warning(self, "Missing path", "Choose a packet file.")
            return
        try:
            info: PacketInfo = self._backend.inspect(packet)
        except BackendError as exc:
            self._log(f"Inspect failed: {exc}")
            return
        self.table.setPlainText("\n".join(f"{k}: {v}" for k, v in info.fields.items()))


class MainWindow(QMainWindow):
    def __init__(self, backend: ProtonpBackend) -> None:
        super().__init__()
        self.setWindowTitle("Photon Transfer Protocol")
        self.resize(760, 640)

        self.log_view = QPlainTextEdit()
        self.log_view.setReadOnly(True)
        self.log_view.setMaximumBlockCount(500)

        tabs = QTabWidget()
        tabs.addTab(EncodePage(backend, self.log), "Encode")
        tabs.addTab(DecodePage(backend, self.log), "Decode")
        tabs.addTab(InspectPage(backend, self.log), "Inspect")

        self_test = QPushButton("Run self-test")
        self_test.clicked.connect(lambda: self._self_test(backend))

        central = QWidget()
        layout = QVBoxLayout(central)
        layout.addWidget(tabs, 3)
        layout.addWidget(QLabel("Activity"))
        layout.addWidget(self.log_view, 1)
        footer = QHBoxLayout()
        footer.addWidget(QLabel(f"Codec: {backend.binary}"), 1)
        footer.addWidget(self_test)
        layout.addLayout(footer)
        self.setCentralWidget(central)
        self.statusBar().showMessage("Ready")
        self.log(f"Using codec at {backend.binary}")

    def log(self, message: str) -> None:
        self.log_view.appendPlainText(message)
        self.statusBar().showMessage(message, 8000)

    def _self_test(self, backend: ProtonpBackend) -> None:
        result = backend.self_test()
        self.log("Self-test passed" if result.ok else f"Self-test failed: {result.message}")


def _group(title: str, layout: QFormLayout | QVBoxLayout) -> QGroupBox:
    box = QGroupBox(title)
    box.setLayout(layout)
    return box


def main(argv: list[str] | None = None) -> int:
    app = QApplication(sys.argv if argv is None else argv)
    try:
        backend = ProtonpBackend()
    except BackendError as exc:
        QMessageBox.critical(None, "Codec not found", str(exc))
        return 1
    window = MainWindow(backend)
    window.show()
    return app.exec()
