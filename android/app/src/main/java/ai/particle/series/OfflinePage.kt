package ai.particle.series

import android.content.Context
import java.io.File

/**
 * The offline list. It is written here rather than fetched so it works with no
 * network, and it borrows the site's own palette and type so the app does not
 * change shape when you pull the cable.
 */
object OfflinePage {

    fun html(context: Context, items: List<Triple<File, String, String>>, reason: String): String {
        val cards = items.joinToString("") { (file, name, subtitle) ->
            val size = "%.0f MB".format(file.length() / 1_000_000.0)
            val title = Downloads.titleOf(file).replace("&", "&amp;").replace("<", "&lt;")
            val path = file.path.replace("\\", "\\\\").replace("'", "\\'")
            val sub = subtitle.replace("\\", "\\\\").replace("'", "\\'")
            """
            <div class="card">
              <div class="meta">
                <p class="title">${escape(title)}</p>
                <p class="hint">$size · ${if (subtitle.isNotEmpty()) "subtitles" else "no subtitles"}</p>
              </div>
              <button class="play" onclick="seriesHost.playFile('$path', '$sub', '${escape(name)}')">Play</button>
              <button class="remove" onclick="remove('$path', this)">Delete</button>
            </div>
            """.trimIndent()
        }.ifBlank {
            """<p class="empty">Nothing downloaded yet. Open an episode and press Download Video.</p>"""
        }

        val note = reason.ifBlank { "" }.replace("&", "&amp;").replace("<", "&lt;")
        return """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>Downloads</title>
  <style>
    :root {
      --bg:#000; --panel:#141414; --glass:rgba(255,255,255,0.08); --glass-border:rgba(255,255,255,0.18);
      --accent:#e50914; --text:#e5e5e5; --muted:#a5a5a5; --radius:16px;
    }
    html, body {
      margin:0; padding:0; background:var(--bg); color:var(--text); min-height:100vh;
      font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Helvetica,Arial,sans-serif;
    }
    header {
      position:sticky; top:0; z-index:2; display:flex; align-items:center; gap:12px;
      padding:14px 16px; background:rgba(0,0,0,0.86); backdrop-filter:blur(10px);
      border-bottom:1px solid var(--glass-border);
    }
    header h1 { margin:0; font-size:17px; font-weight:700; letter-spacing:-0.01em; }
    header button {
      margin-left:auto; padding:9px 16px; border-radius:999px; border:1px solid var(--glass-border);
      background:var(--glass); color:var(--text); font:600 13px inherit;
    }
    .note { margin:12px 16px 0; color:var(--muted); font-size:13px; }
    .list { padding:12px 16px 40px; display:flex; flex-direction:column; gap:10px; }
    .card {
      display:flex; align-items:center; gap:8px; padding:14px; border-radius:var(--radius);
      background:var(--panel); border:1px solid var(--glass-border);
    }
    .meta { min-width:0; flex:1; }
    .title { margin:0 0 4px; font-size:14px; font-weight:600; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .hint { margin:0; color:var(--muted); font-size:12px; }
    .play, .remove {
      padding:10px 16px; border-radius:999px; border:1px solid var(--glass-border);
      font:600 13px inherit; color:var(--text); background:var(--glass);
    }
    .play { background:var(--accent); border-color:transparent; color:#fff; }
    .remove { color:var(--muted); }
    .empty { color:var(--muted); font-size:14px; text-align:center; padding:48px 16px; }
  </style>
</head>
<body>
  <header>
    <h1>Downloads</h1>
    <button onclick="seriesHost.openSite()">Library</button>
  </header>
  ${if (note.isNotEmpty()) """<p class="note">${escape(note)}</p>""" else ""}
  <div class="list">$cards</div>
  <script>
    function remove(path, button) {
      if (!confirm('Delete this episode from the phone?')) return;
      if (!seriesHost.deleteFile(path)) { alert('Could not delete that file.'); return; }
      button.closest('.card').remove();
    }
  </script>
</body>
</html>
        """.trimIndent()
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
