#!/usr/bin/env python3
"""The same site, in a Qt window, with mpv decoding the picture.

Qt WebEngine renders the page — the grid, the season cards, the video.js
controls, the gist login — exactly as the browser does. The picture is not drawn
by it: mpv does that, into a window placed under the page, and the page is made
transparent over the video area so its controls sit on top of a picture the
engine never decodes.

That split is the whole design: Chromium is good at the page and has no HEVC
decoder; mpv is good at the film and has no page. Each does the half it can.
"""

from __future__ import annotations

import os
import sys

# libmpv embeds by X11 window id, and on a native Wayland session Qt hands back a
# Wayland surface instead — mpv then shuts its core down and no picture appears.
# XWayland is what makes the arrangement work, so the app asks for it.
if os.environ.get("WAYLAND_DISPLAY") and not os.environ.get("QT_QPA_PLATFORM"):
    os.environ["QT_QPA_PLATFORM"] = "xcb"

from PySide6.QtCore import Qt, QUrl
from PySide6.QtGui import QColor
from PySide6.QtWebEngineCore import QWebEnginePage, QWebEngineSettings
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import QApplication, QMainWindow, QStackedLayout, QWidget

SITE = "https://methusan105.github.io/Series/index.html"

# The page's video element goes transparent, and so does everything behind it, so
# the window underneath shows through. A single opaque background anywhere in the
# stack hides the picture, which is why they are all named here.
TRANSPARENT_OVER_VIDEO = """
.vjs-tech { opacity: 0 !important; }
.video-js, .video-container, #my-video, .player,
body, html { background: transparent !important; }
"""


class Page(QWebEnginePage):
    def javaScriptConsoleMessage(self, level, message, line, source):  # noqa: N802
        print(f"page: {message} ({source}:{line})", file=sys.stderr)


class VideoWindow(QWidget):
    """The window mpv draws into, kept under the page."""

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setAttribute(Qt.WA_NativeWindow, True)
        self.setAttribute(Qt.WA_DontCreateNativeAncestors, True)
        self.setStyleSheet("background: black;")
        self._mpv = None

    def play(self, url: str, subtitle: str = "", start_seconds: int = 0) -> None:
        import mpv

        self.stop()
        options = {
            "vo": "gpu",
            "hwdec": "auto-safe",
            "keep-open": "no",
            "input-default-bindings": "no",
            "osc": "no",
        }
        self._mpv = mpv.MPV(wid=str(int(self.winId())), **options)
        if start_seconds:
            self._mpv.start = f"+{start_seconds}"
        if subtitle:
            self._mpv.sub_files = [subtitle]
        self._mpv.play(url)

    def stop(self) -> None:
        if self._mpv is not None:
            try:
                self._mpv.terminate()
            finally:
                self._mpv = None


class Shell(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("Series")
        self.resize(1280, 860)

        root = QWidget()
        # Stacked, not side by side: the picture and the page occupy the same
        # rectangle, and whichever is added last sits on top. That ordering is the
        # whole arrangement, so it is done in one place instead of by moving two
        # windows to agree.
        layout = QStackedLayout(root)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setStackingMode(QStackedLayout.StackAll)

        self.video = VideoWindow(root)
        layout.addWidget(self.video)

        self.view = QWebEngineView(root)
        page = Page(self.view)
        page.setBackgroundColor(QColor(Qt.transparent))
        page.settings().setAttribute(QWebEngineSettings.PlaybackRequiresUserGesture, False)
        self.view.setPage(page)
        self.view.setStyleSheet("background: transparent;")
        layout.addWidget(self.view)

        self.setCentralWidget(root)
        self.view.loadFinished.connect(self.on_loaded)
        self.view.setUrl(QUrl(SITE))

    def on_loaded(self, ok: bool) -> None:
        if not ok:
            print("the site did not load", file=sys.stderr)
            return
        self.view.page().runJavaScript(TRANSPARENT_OVER_VIDEO)

    def closeEvent(self, event):  # noqa: N802
        self.video.stop()
        super().closeEvent(event)


def main() -> int:
    app = QApplication(sys.argv)
    # Transparency between the web view and the window below it needs the page's
    # own surface to be cleared, not just styled.
    app.setAttribute(Qt.AA_ShareOpenGLContexts, True)
    shell = Shell()
    shell.show()
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
