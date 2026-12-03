#!/usr/bin/env python3
"""The site in a Qt window, with mpv decoding the picture underneath it.

Qt WebEngine draws the page — grid, seasons, video.js controls, subtitles menu,
gist login — exactly as the browser does. It does not draw the film: that is mpv,
using its own ffmpeg, into a native window measured to the video element's
rectangle. The page is transparent over that rectangle, so the controls sit on a
picture the engine never decodes.

The seam between them is one small state object: which source, where on screen,
how far in, whether paused. Play, pause and seek cross it in both directions.

Downloads are the browser's own: QtWebEngine raises a download request and this
side answers with a path in the app's folder. Offline, the shell shows what is on
disk instead of the site, and mpv plays the local file with the subtitle beside
it — the same mechanism with a path where a URL was.
"""

from __future__ import annotations

import json
import os
import sys

# libmpv embeds by X11 window id, and on a native Wayland session Qt hands back a
# Wayland surface instead — mpv shuts its core down and no picture appears. Probed
# on this machine: under QT_QPA_PLATFORM=xcb the same window reports
# vo_configured True, video-format hevc, 1920x1080.
if os.environ.get("WAYLAND_DISPLAY") and not os.environ.get("QT_QPA_PLATFORM"):
    os.environ["QT_QPA_PLATFORM"] = "xcb"

from PySide6.QtCore import Qt, QTimer, QUrl, QStandardPaths
from PySide6.QtGui import QColor, QGuiApplication
from PySide6.QtWebEngineCore import QWebEnginePage, QWebEngineProfile
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import QApplication, QMainWindow, QStackedLayout, QWidget

SITE = os.environ.get("SERIES_URL", "https://methusan105.github.io/Series/index.html")

# Everything the page and the player agree on, in one script. It hides the video
# element, reports its rectangle and clock, and adopts mpv's position so the
# progress bar moves with the film rather than with a decoder that isn't there.
BRIDGE = r"""
(function () {
  if (window.__hybrid) return; window.__hybrid = true;
  window.__state = { src: '', sub: '', time: 0, paused: true, rect: null, ready: false };

  var style = document.createElement('style');
  style.textContent = [
    '.vjs-tech { opacity: 0 !important; }',
    '.video-js, .video-container, #my-video, .player, body, html { background: transparent !important; }',
    '#sourceError { display: none !important; }'
  ].join(' ');
  document.head && document.head.appendChild(style);

  function attach() {
    var video = document.getElementById('my-video');
    if (!video || !window.player) return setTimeout(attach, 200);
    window.__state.ready = true;

    setInterval(function () {
      var rect = video.getBoundingClientRect();
      window.__state.src = (video.querySelector('source') || {}).src || '';
      window.__state.sub = (video.querySelector('track') || {}).src || '';
      window.__state.rect = {
        x: Math.round(rect.left), y: Math.round(rect.top),
        w: Math.round(rect.width), h: Math.round(rect.height)
      };
      window.__state.paused = window.player.paused();
      window.__state.time = window.player.currentTime() || 0;
      var position = window.__mposition;
      if (typeof position === 'number' && !window.player.seeking()) {
        var drift = Math.abs(window.player.currentTime() * 1000 - position);
        if (drift > 800) window.player.currentTime(position / 1000);
      }
    }, 300);
  }
  attach();
})();
"""

OFFLINE_PAGE = """<!doctype html><html><head><meta charset="utf-8"><style>
html,body{{margin:0;height:100%;background:transparent;color:#f2f2f2;font:14px system-ui}}
#list{{position:fixed;inset:0;padding:24px;overflow:auto;background:#0b0b0b}}
.row{{display:flex;gap:12px;align-items:center;padding:12px 4px;border-bottom:1px solid #262626;cursor:pointer}}
.row:hover{{background:#161616}}
.small{{color:#a3a3a3;font-size:12px}}
</style></head><body>
<div id="list"><p class="small">No network — showing the downloads on this machine.</p>{rows}</div>
<script>
document.querySelectorAll('.row').forEach(function (row) {{
  row.addEventListener('click', function () {{
    window.player = window.player || {{
      paused: function () {{ return document.getElementById('video').paused; }},
      currentTime: function (t) {{
        var v = document.getElementById('video');
        if (typeof t === 'number') v.currentTime = t;
        return v.currentTime;
      }},
      seeking: function () {{ return false; }}
    }};
    var video = document.getElementById('video');
    if (!video) {{
      video = document.createElement('video');
      video.id = 'video';
      video.style.position = 'fixed';
      video.style.inset = '0';
      video.style.width = '100%';
      video.style.height = '100%';
      video.style.opacity = '0';
      document.body.appendChild(video);
      video.addEventListener('play', function () {{ window.__state.paused = false; }});
      video.addEventListener('pause', function () {{ window.__state.paused = true; }});
      window.__state.ready = true;
      setInterval(function () {{
        var rect = video.getBoundingClientRect();
        window.__state.rect = {{ x: Math.round(rect.left), y: Math.round(rect.top),
                                 w: Math.round(rect.width), h: Math.round(rect.height) }};
        window.__state.paused = video.paused;
        window.__state.time = video.currentTime || 0;
        var position = window.__mposition;
        if (typeof position === 'number' && Math.abs(video.currentTime * 1000 - position) > 800) {{
          video.currentTime = position / 1000;
        }}
      }}, 300);
    }}
    window.__state.src = row.dataset.video;
    window.__state.sub = row.dataset.sub || '';
    video.play().catch(function () {{}});
  }});
}});
</script></body></html>
"""


class Page(QWebEnginePage):
    def javaScriptConsoleMessage(self, level, message, line, source):  # noqa: N802
        print(f"page: {message} ({source}:{line})", file=sys.stderr)


class Shell(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("Series")
        self.resize(1280, 860)

        self.mpv = None
        self.playing = ""
        self.paused = True
        self.downloads = self.download_dir()

        root = QWidget()
        layout = QStackedLayout(root)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setStackingMode(QStackedLayout.StackAll)

        self.video = QWidget(root)
        self.video.setAttribute(Qt.WA_NativeWindow, True)
        self.video.setAttribute(Qt.WA_DontCreateNativeAncestors, True)
        self.video.setStyleSheet("background: black;")
        layout.addWidget(self.video)

        self.view = QWebEngineView(root)
        self.page = Page(self.view)
        self.page.setBackgroundColor(QColor(Qt.transparent))
        self.view.setPage(self.page)
        self.view.setStyleSheet("background: transparent;")
        layout.addWidget(self.view)

        profile = self.page.profile()
        profile.downloadRequested.connect(self.on_download)

        self.setCentralWidget(root)
        self.view.loadFinished.connect(self.on_loaded)
        self.view.setUrl(QUrl(SITE))

        self.ticker = QTimer(self)
        self.ticker.timeout.connect(self.tick)
        self.ticker.start(300)

    # ---- downloads --------------------------------------------------------
    def download_dir(self) -> str:
        base = QStandardPaths.writableLocation(QStandardPaths.MoviesLocation) or os.path.expanduser("~")
        path = os.path.join(base, "Series")
        os.makedirs(path, exist_ok=True)
        return path

    def on_download(self, item) -> None:
        name = os.path.basename(item.downloadFileName() or "episode.mp4")
        item.setDownloadDirectory(self.downloads)
        item.setDownloadFileName(name)
        item.isFinishedChanged.connect(lambda: print("saved", os.path.join(self.downloads, name), flush=True))
        item.accept()

    # ---- offline ----------------------------------------------------------
    def offline_html(self) -> str:
        rows = []
        for name in sorted(os.listdir(self.downloads)):
            if not name.endswith(".mp4"):
                continue
            video = QUrl.fromLocalFile(os.path.join(self.downloads, name)).toString()
            subtitle = os.path.join(self.downloads, name[:-4] + ".vtt")
            sub = QUrl.fromLocalFile(subtitle).toString() if os.path.exists(subtitle) else ""
            rows.append(
                f'<div class="row" data-video="{video}" data-sub="{sub}">'
                f'<div>{name}</div><div class="small">{os.path.getsize(os.path.join(self.downloads, name)) // 1048576} MB</div></div>'
            )
        return OFFLINE_PAGE.format(rows="\n".join(rows) or '<p class="small">Nothing downloaded yet.</p>')

    # ---- the seam ---------------------------------------------------------
    def on_loaded(self, ok: bool) -> None:
        if not ok:
            print("no network; showing what is downloaded", file=sys.stderr)
            self.page.setHtml(self.offline_html(), QUrl("https://offline.series/"))
            return
        self.page.runJavaScript(BRIDGE)

    def tick(self) -> None:
        self.page.runJavaScript("JSON.stringify(window.__state || null)", self.on_state)

    def on_state(self, payload) -> None:
        if not payload or payload == "null":
            return
        state = json.loads(payload)
        if not state.get("ready"):
            return

        rect = state.get("rect")
        if rect and rect["w"] > 0 and rect["h"] > 0:
            screen = QGuiApplication.primaryScreen()
            scale = screen.devicePixelRatio() if screen else 1.0
            self.video.setGeometry(
                int(rect["x"] * scale), int(rect["y"] * scale),
                int(rect["w"] * scale), int(rect["h"] * scale),
            )

        source = state.get("src") or ""
        if source and source != self.playing:
            self.play(source, state.get("sub") or "", state.get("time") or 0)

        if self.mpv is not None:
            paused = bool(state.get("paused"))
            if paused != self.paused:
                self.paused = paused
                self.mpv.pause = paused
            self.page.runJavaScript(
                "window.__mposition = %d" % int((self.mpv.time_pos or 0) * 1000)
            )

    def play(self, url: str, subtitle: str, start_seconds) -> None:
        import mpv

        self.stop()
        self.playing = url
        self.mpv = mpv.MPV(
            wid=str(int(self.video.winId())),
            vo="gpu",
            hwdec="auto-safe",
            osc="no",
            **{"input-default-bindings": "no", "terminal": "no", "keep-open": "no"},
        )
        if start_seconds:
            self.mpv.start = "+%d" % int(start_seconds)
        if subtitle:
            # QtWebEngine refuses the cross-origin .vtt the page asks for, but mpv
            # fetches it itself, so the subtitle is passed through rather than
            # dropped with the engine's refusal.
            self.mpv.sub_files = [subtitle]
            self.mpv.sub_visibility = "yes"
        self.mpv.play(url)
        print("playing", url, flush=True)

    def stop(self) -> None:
        if self.mpv is not None:
            try:
                self.mpv.terminate()
            finally:
                self.mpv = None
                self.playing = ""

    def closeEvent(self, event):  # noqa: N802
        self.stop()
        super().closeEvent(event)


def main() -> int:
    app = QApplication(sys.argv)
    app.setAttribute(Qt.AA_ShareOpenGLContexts, True)
    shell = Shell()
    shell.show()
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
