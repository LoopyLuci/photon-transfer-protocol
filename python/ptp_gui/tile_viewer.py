"""Shows encoded tile PNGs full screen, one after another, for a camera to read.

Each tile sits centred on a white screen. The scanner finds a tile by its black
corner fiducials against the paper-white surround, so the surround must stay
white: a dark border would merge with the fiducials.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from PySide6.QtCore import QSize, Qt, QTimer
from PySide6.QtGui import QKeyEvent, QPixmap
from PySide6.QtWidgets import QApplication, QLabel, QMainWindow

# Share of the window the tile fills; the rest is white paper.
DEFAULT_FILL = 0.85


def tile_paths(directory: Path) -> list[Path]:
    """The `tile-*.png` files in `directory`, in transmission order."""
    return sorted(directory.glob("tile-*.png"))


class TileViewer(QMainWindow):
    """Cycles through tile images on a white background."""

    def __init__(
        self, paths: list[Path], interval_ms: int, loop: bool, fill: float = DEFAULT_FILL
    ) -> None:
        super().__init__()
        self._paths = paths
        self._index = 0
        self._loop = loop
        self._fill = fill
        self._pixmap = QPixmap()

        self._label = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        self._label.setStyleSheet("background-color: white;")
        self.setCentralWidget(self._label)
        self.setStyleSheet("background-color: white;")

        self._timer = QTimer(self)
        self._timer.setInterval(interval_ms)
        self._timer.timeout.connect(self.next_tile)
        self._show(0)
        self._timer.start()

    def next_tile(self) -> None:
        """Moves to the next tile, wrapping round or stopping at the end."""
        if self._index + 1 < len(self._paths):
            self._show(self._index + 1)
        elif self._loop:
            self._show(0)
        else:
            self._timer.stop()

    def previous_tile(self) -> None:
        self._show(max(self._index - 1, 0))

    def resizeEvent(self, event) -> None:  # noqa: N802 - Qt naming
        super().resizeEvent(event)
        self._refresh()

    def keyPressEvent(self, event: QKeyEvent) -> None:  # noqa: N802 - Qt naming
        key = event.key()
        if key == Qt.Key.Key_Escape:
            self.close()
        elif key == Qt.Key.Key_Space:
            self._toggle_running()
        elif key == Qt.Key.Key_Right:
            self.next_tile()
        elif key == Qt.Key.Key_Left:
            self.previous_tile()
        else:
            super().keyPressEvent(event)

    def _toggle_running(self) -> None:
        if self._timer.isActive():
            self._timer.stop()
        else:
            self._timer.start()

    def _show(self, index: int) -> None:
        self._index = index
        self._pixmap = QPixmap(str(self._paths[index]))
        self._refresh()

    def _refresh(self) -> None:
        if self._pixmap.isNull():
            self._label.setText(f"cannot load {self._paths[self._index].name}")
            return
        # Leave white paper around the tile. Filling the screen puts the tile's
        # corner fiducials against the monitor's black bezel, and the camera
        # then merges them into one dark blob the reader cannot use.
        size = self._label.size()
        area = QSize(int(size.width() * self._fill), int(size.height() * self._fill))
        scaled = self._pixmap.scaled(
            area,
            Qt.AspectRatioMode.KeepAspectRatio,
            Qt.TransformationMode.SmoothTransformation,
        )
        self._label.setPixmap(scaled)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Show tile PNGs full screen, one after another, for a camera to read."
    )
    parser.add_argument("directory", type=Path, help="folder holding tile-NNNNN.png files")
    parser.add_argument(
        "--interval", type=int, default=1000, help="milliseconds each tile stays up (default 1000)"
    )
    parser.add_argument("--once", action="store_true", help="stop after the last tile")
    parser.add_argument("--window", action="store_true", help="show in a window, not full screen")
    parser.add_argument(
        "--fill",
        type=float,
        default=DEFAULT_FILL,
        help="share of the screen the tile fills, 0.1 to 1 (default 0.85)",
    )
    args = parser.parse_args(argv)
    if not 0.1 <= args.fill <= 1.0:
        parser.error("--fill must be between 0.1 and 1")

    paths = tile_paths(args.directory)
    if not paths:
        parser.error(f"no tile-*.png files in {args.directory}")

    app = QApplication.instance() or QApplication(sys.argv)
    viewer = TileViewer(paths, args.interval, loop=not args.once, fill=args.fill)
    print(
        f"tile viewer: {len(paths)} tiles, {args.interval} ms each, loop={not args.once}",
        file=sys.stderr,
        flush=True,
    )
    if args.window:
        viewer.resize(1024, 1024)
        viewer.show()
    else:
        viewer.showFullScreen()
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
