package ai.particle.series

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * The site is the app, so the player you see is the site's: the same video.js
 * controls, the same subtitle menu, the same gist login.
 *
 * What it cannot do is decode the picture. The library is 10-bit HEVC, most
 * phones have no decoder for that, and a WebView will draw a black frame instead.
 * So the picture is not drawn by the WebView at all: libVLC decodes into a
 * surface placed exactly under the video element, the element is made
 * transparent, and the two keep one clock — video.js's play, pause and seek drive
 * VLC, and VLC's position drives the progress bar.
 */
class MainActivity : ComponentActivity() {

    private lateinit var libVlc: LibVLC
    private lateinit var mediaPlayer: MediaPlayer
    private lateinit var surface: VLCVideoLayout
    private lateinit var web: WebView

    private var surfaceWidth = 1
    private var surfaceHeight = 1

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        libVlc = LibVLC(this, arrayListOf("--no-drop-late-frames", "--no-skip-frames", "--audio-time-stretch"))
        mediaPlayer = MediaPlayer(libVlc).apply {
            setEventListener { event ->
                if (event.type == MediaPlayer.Event.EncounteredError) {
                    Log.e("Series", "VLC could not decode ${event.type}")
                    web.post { web.evaluateJavascript("window.__hybridFailed && window.__hybridFailed()", null) }
                }
            }
        }

        val root = ViewGroup.LayoutParams.MATCH_PARENT
        val container = android.widget.FrameLayout(this)

        surface = VLCVideoLayout(this)
        container.addView(surface, android.widget.FrameLayout.LayoutParams(1, 1))
        // libVLC refuses a surface that is not attached to a window yet, and that
        // throw took the whole page down with it — which is a blank screen. The
        // page now renders first, and the surface joins once it has a window.
        surface.post {
            runCatching { mediaPlayer.attachViews(surface, null, false, false) }
                .onFailure { Log.e("Series", "could not attach the video surface: ${'$'}{it.message}") }
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadsImagesAutomatically = true
            addJavascriptInterface(Bridge(), "seriesHost")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript(HYBRID_SCRIPT, null)
                }
            }
            setDownloadListener { downloadUrl, _, _, _, _ ->
                saveInBackground(downloadUrl)
            }
        }
        container.addView(web, android.widget.FrameLayout.LayoutParams(root, root))
        setContentView(container)

        web.loadUrl(SITE)
    }

    override fun onDestroy() {
        mediaPlayer.stop()
        mediaPlayer.release()
        libVlc.release()
        super.onDestroy()
    }

    /** The page calls these; every one of them lands on the UI thread. */
    inner class Bridge {
        @JavascriptInterface
        fun play(url: String, subtitle: String, startMs: Long, title: String) {
            runOnUiThread {
                val media = Media(libVlc, android.net.Uri.parse(url)).apply {
                    setHWDecoderEnabled(true, false)
                    addOption(":network-caching=3000")
                    if (startMs > 1000) addOption(":start-time=${startMs / 1000}")
                    if (subtitle.isNotEmpty()) addOption(":sub-file=$subtitle")
                    if (title.isNotEmpty()) addOption(":meta-title=$title")
                }
                mediaPlayer.media = media
                media.release()
                mediaPlayer.play()
            }
        }

        @JavascriptInterface
        fun setPaused(paused: Boolean) {
            runOnUiThread { if (paused) mediaPlayer.pause() else mediaPlayer.play() }
        }

        @JavascriptInterface
        fun seek(ms: Long) {
            runOnUiThread { mediaPlayer.time = ms.coerceAtLeast(0L) }
        }

        @JavascriptInterface
        fun positionMs(): Long = mediaPlayer.time.coerceAtLeast(0L)

        @JavascriptInterface
        fun durationMs(): Long = mediaPlayer.length.coerceAtLeast(0L)

        @JavascriptInterface
        fun isPlaying(): Boolean = mediaPlayer.isPlaying

        @JavascriptInterface
        fun setRect(left: Int, top: Int, width: Int, height: Int) {
            runOnUiThread {
                val density = resources.displayMetrics.density
                val params = surface.layoutParams
                params.width = (width * density).toInt().coerceAtLeast(1)
                params.height = (height * density).toInt().coerceAtLeast(1)
                surface.layoutParams = params
                surface.x = left * density
                surface.y = top * density
                surfaceWidth = params.width
                surfaceHeight = params.height
            }
        }

        @JavascriptInterface
        fun setVideoVisible(visible: Boolean) {
            runOnUiThread { surface.visibility = if (visible) View.VISIBLE else View.INVISIBLE }
        }

        @JavascriptInterface
        fun log(message: String) {
            Log.d("Series", message)
        }
    }

    private fun saveInBackground(url: String) {
        Thread {
            runCatching {
                val name = URLDecoder.decode(url.substringAfterLast('/'), "UTF-8").ifBlank { "episode.mp4" }
                val target = File(File(getExternalFilesDir(null), "downloads"), name)
                target.parentFile?.mkdirs()
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "SeriesApp")
                connection.inputStream.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                connection.disconnect()
                Log.i("Series", "saved ${target.absolutePath}")
            }.onFailure { Log.e("Series", "download failed: ${it.message}") }
        }.start()
    }

    private companion object {
        const val SITE = "https://methusan105.github.io/Series/index.html"

        val HYBRID_SCRIPT = """
        (function () {
          if (window.__hybrid) return; window.__hybrid = true;

          var style = document.createElement('style');
          style.textContent = [
            '.vjs-tech { opacity: 0 !important; }',
            '.video-js, .video-container, #my-video, .player { background: transparent !important; }',
            '#sourceError { display: none !important; }'
          ].join(' ');
          document.head && document.head.appendChild(style);

          function attach() {
            var video = document.getElementById('my-video');
            var player = window.player;
            if (!video || !player) return setTimeout(attach, 200);

            var source = (video.querySelector('source') || {}).src || '';
            var track = (video.querySelector('track') || {}).src || '';
            var start = Math.round((video.currentTime || 0) * 1000);
            if (source) seriesHost.play(source, track, start, document.title);

            player.on('play', function () { seriesHost.setPaused(false); });
            player.on('pause', function () { seriesHost.setPaused(true); });
            player.on('seeking', function () { seriesHost.seek(Math.round(player.currentTime() * 1000)); });

            player.duration = function () { return seriesHost.durationMs() / 1000; };

            window.__hybridFailed = function () {
              var box = document.querySelector('.video-container') || document.body;
              var note = document.createElement('p');
              note.className = 'hint';
              note.textContent = 'This file would not decode.';
              box.appendChild(note);
            };

            setInterval(function () {
              var total = seriesHost.durationMs();
              var now = seriesHost.positionMs();
              if (!player.seeking() && total > 0) {
                var drift = Math.abs(player.currentTime() * 1000 - now);
                if (drift > 800) player.currentTime(now / 1000);
              }
              var rect = video.getBoundingClientRect();
              seriesHost.setRect(
                Math.round(rect.left), Math.round(rect.top),
                Math.round(rect.width), Math.round(rect.height)
              );
              seriesHost.setVideoVisible(rect.width > 0 && rect.height > 0 && !video.paused);
            }, 500);
          }
          attach();
        })();
        """
    }
}
