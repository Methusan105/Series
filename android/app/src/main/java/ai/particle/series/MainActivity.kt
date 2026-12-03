package ai.particle.series

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

/**
 * The site is the app, so what you see is the site: its pages, its video.js
 * controls, its subtitle menu, its sign-in field for the gist token.
 *
 * What the site cannot do on a phone is decode the picture. The library is
 * 10-bit HEVC and a WebView has no decoder for it, so the picture is drawn
 * outside the page: libVLC decodes into a surface sitting under the video
 * element, the page is made transparent over it, and one clock keeps the two
 * together — video.js drives play, pause and seek, VLC drives the progress bar.
 *
 * The player is optional on purpose. libVLC's own constructor calls
 * System.exit(1) when its native library will not load, which on a device with
 * no matching ABI is an app that dies on launch and leaves a black window. The
 * shell therefore proves the library loads before it builds a player, and the
 * site alone is what you get when it does not.
 */
class MainActivity : ComponentActivity() {

    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var surface: VLCVideoLayout
    private lateinit var web: WebView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var downloadsVisible = false
    private var pageTitle = ""
    private var pageSubtitle = ""
    private var rect = intArrayOf(0, 0, 1, 1)
    private var pending: Pending? = null
    private var onSoftwareDecoder = false
    private val trace = ArrayDeque<String>()
    private var playerProblem: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val container = android.widget.FrameLayout(this)
        container.setBackgroundColor(Color.BLACK)

        surface = VLCVideoLayout(this)
        // Full size before the views are attached: libVLC builds its video output
        // from the surface it is handed, and a zero-sized one is a player with no
        // picture. The rectangle is narrowed to the video element once the page
        // reports where that element sits.
        container.addView(surface, android.widget.FrameLayout.LayoutParams(-1, -1))
        // Visible from the first frame on purpose. A SurfaceView set INVISIBLE
        // never creates its surface, and libVLC handed a surface that does not
        // exist reports EncounteredError — which reads as 'no decoder' when the
        // phone has one. Hidden means shrunk, never INVISIBLE.

        if (startPlayer()) {
            surface.post {
                runCatching { mediaPlayer?.attachViews(surface, null, false, false) }
                    .onFailure { Log.e(TAG, "could not attach the video surface: ${it.message}") }
            }
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadsImagesAutomatically = true
            settings.userAgentString = settings.userAgentString + " SeriesApp"
            addJavascriptInterface(Bridge(), "seriesHost")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    downloadsVisible = false
                    view.evaluateJavascript(HYBRID_SCRIPT, null)
                    view.evaluateJavascript(PROBE_SCRIPT) { report ->
                        Log.i(TAG, "page ready: $report")
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (!request.isForMainFrame) return
                    Log.e(TAG, "the page did not load: ${error.errorCode} ${error.description} (${request.url})")
                    showDownloads("No network — showing what is on this phone.")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.i(TAG, "page: ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    return true
                }
            }
            setDownloadListener { downloadUrl, _, _, mimeType, _ ->
                startDownload(downloadUrl, mimeType)
            }
        }
        container.addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(container)

        // Extras drive the same paths the pages drive, for the times there is no
        // hand on the screen — a download to fetch, or the offline list to open.
        runCatching {
            intent?.getStringExtra("download")?.takeIf { it.startsWith("http") }?.let { url ->
                pageTitle = intent.getStringExtra("title") ?: ""
                pageSubtitle = intent.getStringExtra("subtitle") ?: ""
                note("asked to download " + nameOf(url))
                startDownload(url, "video/mp4")
            }
            if (intent?.getBooleanExtra("downloads", false) == true) showDownloads("")
        }.onFailure { note("the extras did not parse: ${it.message}") }

        web.loadUrl(SITE)
    }

    /**
     * True when libVLC can decode here. Loading the native library first is the
     * whole point: it either loads, or it throws something this can catch instead
     * of letting the player take the process down with it.
     */
    private fun startPlayer(): Boolean {
        val loadError = runCatching { System.loadLibrary("vlcjni") }.exceptionOrNull()
        if (loadError != null) {
            playerProblem = loadError::class.java.simpleName + ": " + (loadError.message ?: "no message")
            note("libvlcjni would not load — $playerProblem")
            return false
        }
        return runCatching {
            val vlc = LibVLC(this, arrayListOf("--no-drop-late-frames", "--no-skip-frames", "--audio-time-stretch"))
            val player = MediaPlayer(vlc)
            player.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Playing -> note(
                        "playing" + (mediaPlayer?.spuCount?.let { ", $it subtitle track(s)" } ?: "")
                    )
                    MediaPlayer.Event.EndReached -> note("reached the end")
                    MediaPlayer.Event.EncounteredError -> {
                        if (!onSoftwareDecoder) {
                            note("the hardware decoder refused it; opening it again in software")
                            web.post { start(software = true) }
                        } else {
                            fail("VLC could not decode this file, hardware or software.")
                        }
                    }
                    MediaPlayer.Event.Vout -> note("video output ${event.voutCount} on")
                }
            }
            libVlc = vlc
            mediaPlayer = player
            true
        }.onFailure {
            playerProblem = it::class.java.simpleName + ": " + (it.message ?: "no message")
            note("the player would not start — $playerProblem")
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        scope.cancel()
        mediaPlayer?.let { it.stop(); it.release() }
        libVlc?.release()
        super.onDestroy()
    }

    /** The page calls these; every one of them lands on the UI thread. */
    inner class Bridge {
        @JavascriptInterface
        fun play(url: String, subtitle: String, startMs: Long, title: String) {
            runOnUiThread { playSource(url, subtitle, startMs, title) }
        }

        @JavascriptInterface
        fun playFile(path: String, subtitle: String, title: String) {
            runOnUiThread { playSource(path, subtitle, 0L, title) }
        }

        @JavascriptInterface
        fun setPaused(paused: Boolean) {
            runOnUiThread { mediaPlayer?.let { if (paused) it.pause() else it.play() } }
        }

        @JavascriptInterface
        fun seek(ms: Long) {
            runOnUiThread { mediaPlayer?.time = ms.coerceAtLeast(0L) }
        }

        @JavascriptInterface
        fun positionMs(): Long = mediaPlayer?.time?.coerceAtLeast(0L) ?: 0L

        @JavascriptInterface
        fun durationMs(): Long = mediaPlayer?.length?.coerceAtLeast(0L) ?: 0L

        @JavascriptInterface
        fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

        @JavascriptInterface
        fun hasPlayer(): Boolean = mediaPlayer != null

        @JavascriptInterface
        fun setRect(left: Int, top: Int, width: Int, height: Int) {
            runOnUiThread {
                rect = intArrayOf(left, top, width, height)
                place(left, top, width, height)
            }
        }

        @JavascriptInterface
        fun setVideoVisible(visible: Boolean) {
            runOnUiThread {
                if (visible) place(rect[0], rect[1], rect[2], rect[3])
                else place(0, 0, 1, 1)
            }
        }

        @JavascriptInterface
        fun openDownloads(reason: String) {
            runOnUiThread { showDownloads(reason) }
        }

        @JavascriptInterface
        fun openSite() {
            runOnUiThread { web.loadUrl(SITE) }
        }

        @JavascriptInterface
        fun pageInfo(title: String, videoUrl: String, subtitleUrl: String) {
            pageTitle = title
            pageSubtitle = subtitleUrl
        }

        @JavascriptInterface
        fun deleteFile(path: String): Boolean {
            val file = File(path)
            val removed = file.delete()
            File(file.parentFile, file.nameWithoutExtension + ".vtt").delete()
            Log.i(TAG, "delete $path: $removed")
            return removed
        }

        @JavascriptInterface
        fun status(): String = traced()

        @JavascriptInterface
        fun log(message: String) {
            Log.d(TAG, "page: $message")
        }
    }

    /**
     * The last few lines the app lived through. They go to a file as well as to
     * logcat: this phone returns nothing at all from logcat, and a screen cannot
     * be read remotely, so the file is the only channel that reaches whoever is
     * looking.
     */
    private fun note(line: String) {
        synchronized(trace) {
            trace.addLast(line)
            while (trace.size > 6) trace.removeFirst()
        }
        Log.i(TAG, line)
        runCatching {
            val folder = getExternalFilesDir(null) ?: filesDir
            folder.mkdirs()
            File(folder, "log.txt").appendText(line + "\n")
        }
    }

    /** Shrunk rather than hidden: the surface has to outlive every rectangle change. */
    private fun place(left: Int, top: Int, width: Int, height: Int) {
        val density = resources.displayMetrics.density
        val params = surface.layoutParams
        params.width = (width * density).toInt().coerceAtLeast(1)
        params.height = (height * density).toInt().coerceAtLeast(1)
        surface.layoutParams = params
        surface.x = left * density
        surface.y = top * density
    }

    private fun nameOf(url: String): String = url.substringAfterLast('/').substringBefore('?')

    private data class Pending(val url: String, val subtitle: String, val startMs: Long, val title: String)

    private fun playSource(url: String, subtitle: String, startMs: Long, title: String) {
        if (mediaPlayer == null) {
            fail("This build has no player — " + (playerProblem ?: "no reason was recorded"))
            return
        }
        pending = Pending(url, subtitle, startMs, title)
        start(software = false)
    }

    /**
     * The library is 10-bit HEVC and phones disagree about whose job decoding it
     * is. The hardware decoder is tried first because it is the one that keeps a
     * 1080p episode cool; when it refuses, the same media is opened again with
     * avcodec's own decoder, which is slower and plays the file.
     */
    private fun start(software: Boolean) {
        val player = mediaPlayer ?: return
        val job = pending ?: return
        val target = if (job.url.startsWith("http")) android.net.Uri.parse(job.url)
        else android.net.Uri.fromFile(File(job.url))
        val media = Media(libVlc ?: return, target).apply {
            setHWDecoderEnabled(!software, false)
            if (software) addOption(":avcodec-hw=none")
            addOption(":network-caching=3000")
            if (job.startMs > 1000) addOption(":start-time=${job.startMs / 1000}")
            if (job.subtitle.isNotEmpty()) {
                addOption(":sub-file=${job.subtitle}")
                addOption(":sub-autodetect-file=1")
            }
            if (job.title.isNotEmpty()) addOption(":meta-title=${job.title}")
        }
        onSoftwareDecoder = software
        note("${nameOf(job.url)} on the ${if (software) "software" else "hardware"} decoder")
        player.media = media
        media.release()
        player.play()
    }

    /** Says on screen what actually happened, since this phone's logcat says nothing. */
    private fun fail(reason: String) {
        note(reason)
        if (!::web.isInitialized) return
        val text = (reason + " (" + traced() + ")")
            .replace("\\", "\\\\").replace("'", "\\'").take(400)
        web.post { runCatching { web.evaluateJavascript("window.__hybridFailed && window.__hybridFailed('$text')", null) } }
    }

    private fun traced(): String = synchronized(trace) { trace.joinToString(" · ") }

    /**
     * The site's own Download button, answered here instead of by the browser, so
     * the file lands in this app's storage with its subtitle beside it and shows
     * up in the offline list rather than in a downloads folder nobody looks in.
     */
    private fun startDownload(url: String, mimeType: String?) {
        Log.i(TAG, "downloading $url")
        val asset = java.net.URLDecoder.decode(url.substringAfterLast('/'), "UTF-8").substringBefore('?')
        val fromTitle = Regex("(.+?)\\s*[—-]\\s*S(\\d{2})E(\\d{2})").find(pageTitle)
        val show = fromTitle?.groupValues?.get(1)?.trim()
            ?: asset.split(Regex("[Ss]\\d{2}[Ee]\\d{2}")).first().trimEnd('.', ' ', '-')
        val season = fromTitle?.groupValues?.get(2)?.toIntOrNull()
            ?: Regex("[Ss](\\d{2})").find(asset)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
        val episode = fromTitle?.groupValues?.get(3)?.toIntOrNull()
            ?: Regex("[Ee](\\d{2})").find(asset)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        val subtitle = pageSubtitle.takeIf { it.isNotBlank() && it.startsWith("http") } ?: ""
        val entry = Episode(episode, "", listOf(url), subtitle)

        scope.launch {
            notify("Downloading $asset", 0, true)
            runCatching {
                Downloads.fetch(this@MainActivity, show.ifBlank { "Series" }, season, entry) { progress ->
                    notify("Downloading $asset", (progress * 100).toInt(), true)
                }
            }.onSuccess { file ->
                notify("Downloaded $asset", 100, false)
                Log.i(TAG, "saved ${file.absolutePath} (${file.length()} bytes)")
            }.onFailure {
                notify("Download failed: $asset", 0, false)
                Log.e(TAG, "download failed: ${it.message}")
            }
        }
    }

    private fun showDownloads(reason: String) {
        downloadsVisible = true
        val items = Downloads.list(this).map { file ->
            val subtitle = File(file.parentFile, file.nameWithoutExtension + ".vtt")
            Triple(file, file.nameWithoutExtension, if (subtitle.exists()) subtitle.path else "")
        }
        web.loadDataWithBaseURL(SITE_ROOT, OfflinePage.html(this, items, reason), "text/html", "utf-8", null)
    }

    private fun notify(title: String, percent: Int, ongoing: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .apply { if (ongoing) setProgress(100, percent, false) }
            .build()
        // A notification needs POST_NOTIFICATIONS on 33+, and a download that
        // finished is worth saying out loud even when the shade refused it.
        runCatching { manager.notify(CHANNEL.hashCode(), notification) }
        if (!ongoing) android.widget.Toast.makeText(this, title, android.widget.Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "Series"
        const val CHANNEL = "downloads"
        const val SITE = "https://methusan105.github.io/Series/index.html"
        const val SITE_ROOT = "https://methusan105.github.io/Series/"
        const val SUBS = "https://raw.githubusercontent.com/Methusan105/Series/main"

        /**
         * Handed to every page the shell loads. It hides the element the WebView
         * would draw into, makes the page transparent so the surface underneath is
         * what you see, and keeps the page's clock and VLC's in step.
         */
        val HYBRID_SCRIPT = """
        (function () {
          if (window.__hybrid) return; window.__hybrid = true;

          var style = document.createElement('style');
          style.textContent = [
            '.vjs-tech { opacity: 0 !important; }',
            '.video-js, .video-container, #my-video, .player { background: transparent !important; }',
            '#sourceError { display: none !important; }',
            'body.offline-card { background: #000 !important; }'
          ].join(' ');
          document.head && document.head.appendChild(style);

          function chip(text, onClick) {
            var el = document.createElement('button');
            el.textContent = text;
            el.style.cssText = 'position:fixed;right:16px;bottom:88px;z-index:2147483647;padding:12px 18px;' +
              'border:1px solid rgba(255,255,255,0.18);border-radius:999px;background:rgba(20,20,20,0.92);' +
              'color:#e5e5e5;font:600 14px -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;';
            el.onclick = onClick;
            document.body.appendChild(el);
            return el;
          }

          function attach() {
            var video = document.getElementById('my-video');
            var player = window.player;
            if (!video || !player) return setTimeout(attach, 200);

            if (!document.getElementById('seriesDownloadsChip')) {
              var el = chip('Downloads', function () { seriesHost.openDownloads(''); });
              el.id = 'seriesDownloadsChip';
            }

            var source = (video.querySelector('source') || {}).src || '';
            var track = (video.querySelector('track') || {}).src || '';
            var start = Math.round((video.currentTime || 0) * 1000);
            seriesHost.pageInfo(document.title || '', source, track);
            if (source) seriesHost.play(source, track, start, document.title);

            player.on('play', function () { seriesHost.setPaused(false); });
            player.on('pause', function () { seriesHost.setPaused(true); });
            player.on('seeking', function () { seriesHost.seek(Math.round(player.currentTime() * 1000)); });

            player.duration = function () { return seriesHost.durationMs() / 1000; };

            window.__hybridFailed = function (reason) {
              var said = (reason || 'The player could not open this file.');
              try { said += ' — ' + seriesHost.status(); } catch (e) {}
              var note = document.getElementById('seriesNoPlayer');
              if (note) { note.textContent = said; return; }
              note = document.createElement('p');
              note.id = 'seriesNoPlayer';
              note.style.cssText = 'position:absolute;inset:auto 0 40% 0;text-align:center;color:#a5a5a5;' +
                'font:600 15px -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;z-index:50';
              note.textContent = said;
              (document.querySelector('.video-container') || document.body).appendChild(note);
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
              var live = rect.width > 0 && rect.height > 0 &&
                (seriesHost.isPlaying() || player.paused() === false);
              seriesHost.setVideoVisible(live);
            }, 500);
          }
          attach();
        })();
        """

        /** Logged on every page load so a page that did not come up says why. */
        val PROBE_SCRIPT = """
        (function () {
          var video = document.getElementById('my-video');
          return JSON.stringify({
            url: location.href,
            title: document.title,
            state: document.readyState,
            video: !!video,
            source: video ? ((video.querySelector('source') || {}).src || '') : '',
            track: video ? ((video.querySelector('track') || {}).src || '') : '',
            player: typeof window.player,
            text: (document.body ? document.body.innerText.slice(0, 160) : '')
          });
        })();
        """
    }
}
