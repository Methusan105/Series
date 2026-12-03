package ai.particle.series

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

/**
 * One episode, with the GPU decoder in front and the software one behind it.
 *
 * The player tries MediaCodec first because it is the one that draws on the GPU
 * and leaves the battery alone. When that decoder refuses a file — 10-bit H.264 on
 * this library, which no phone decodes in hardware — the same episode opens again
 * in libVLC at the same second, and nothing above it changes: same chrome, same
 * clock, same progress in the gist.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var root: FrameLayout
    private lateinit var gpuView: PlayerView
    private lateinit var softwareView: VLCVideoLayout
    private lateinit var controls: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var playButton: TextView
    private lateinit var clock: TextView
    private lateinit var scrub: SeekBar
    private lateinit var captionsButton: TextView
    private lateinit var speedButton: TextView
    private lateinit var keepButton: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var engine: Engine? = null
    private var software: SoftwareEngine? = null

    private var shows: List<Show> = emptyList()
    private var showTitle = ""
    private var seasonNumber = 1
    private var episodeNumber = 0
    private var showing: Episode? = null
    private var captionsWanted = true
    private var speedWanted = 1f
    private var lastSaved = 0L
    private var triedSoftware = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG
        showTitle = intent.getStringExtra(EXTRA_SHOW).orEmpty()
        seasonNumber = intent.getIntExtra(EXTRA_SEASON, 1)
        episodeNumber = intent.getIntExtra(EXTRA_EPISODE, 0)

        root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }

        // The software surface is created first and never hidden, so it has a
        // surface from the moment the window exists. The GPU view is drawn over
        // it and covers it completely, so nothing of it shows until a file needs
        // it — at which point the GPU view goes away and the picture is already
        // running underneath.
        softwareView = VLCVideoLayout(this)
        root.addView(softwareView, FrameLayout.LayoutParams(-1, -1))
        software = SoftwareEngine.create(this, softwareView) { reason ->
            titleView.text = reason
            note(reason)
        }

        gpuView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Ui.BG)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setKeepContentOnPlayerReset(true)
        }
        root.addView(gpuView, FrameLayout.LayoutParams(-1, -1))

        buildChrome()
        open()
    }

    private fun season(): Season? =
        shows.firstOrNull { it.title == showTitle }?.seasons?.firstOrNull { it.season == seasonNumber }

    private fun open() {
        controls.visibility = View.VISIBLE
        titleView.text = "$showTitle S%02dE%02d".format(seasonNumber, episodeNumber)
        lifecycleScope.launch {
            val pulled = runCatching { Library.load(this@PlayerActivity) }
            shows = pulled.getOrDefault(emptyList())
            note(
                "player has ${shows.size} shows for [$showTitle] S$episodeNumber's season $seasonNumber" +
                    (pulled.exceptionOrNull()?.let { " — the load failed: ${it.message}" } ?: "")
            )
            val season = season()
            if (season == null) {
                titleView.text = "That season is not in the library."
                note("no season $seasonNumber in $showTitle")
                return@launch
            }
            val episode = season.episodes.firstOrNull { it.episode == episodeNumber }
            if (episode == null) {
                titleView.text = "That episode is not in the library."
                note("no episode $episodeNumber in $showTitle S$seasonNumber")
                return@launch
            }
            showing = episode
            start(episode)
        }
    }

    /** The file on this phone if it is there, the release if it is not. */
    private fun start(episode: Episode) {
        val local = Downloads.file(this, showTitle, seasonNumber, episode)
        val kept = local.exists()
        val source: Uri? = if (kept) Uri.fromFile(local)
        else episode.sources.firstOrNull()?.let { Uri.parse(it) }
        if (source == null) {
            titleView.text = "This episode has no source."
            note("${episode.page} has no source")
            return
        }
        val track: Uri? = if (kept) {
            Downloads.subtitle(this, showTitle, seasonNumber, episode)
                .takeIf { it.exists() }?.let { Uri.fromFile(it) }
        } else {
            episode.subtitle?.let { Uri.parse(it) }
        }

        val at = (Progress.secondsFor(this, episode.page)?.times(1000))?.toLong() ?: 0L
        keepButton.text = if (kept) "✓" else "⬇"
        keepButton.setTextColor(if (kept) Ui.ACCENT else Ui.MUTED)
        note("opening ${if (kept) local.name else episode.page} at ${at / 1000}s" + (if (track != null) " with subtitles" else ""))

        triedSoftware = false
        engine?.release()
        engine = GpuEngine(this, gpuView) { error -> onGpuFailure(error, source, track, at) }
            .also {
                gpuView.visibility = View.VISIBLE
                it.open(source, track, at)
                it.captions(captionsWanted)
                it.speed(speedWanted)
                arm()
            }
    }

    /**
     * The moment the hardware decoder says it cannot take the file. Nothing about
     * this is an error state: the episode moves to the software decoder, at the
     * second the hardware player had reached, and keeps going.
     */
    private fun onGpuFailure(error: PlaybackException, source: Uri, track: Uri?, at: Long) {
        if (triedSoftware) {
            titleView.text = "This file would not decode."
            note("both decoders refused it: ${error.errorCodeName}")
            return
        }
        triedSoftware = true
        val where = engine?.position ?: at
        note("hardware refused it (${error.errorCodeName}); opening it in software at ${where / 1000}s")
        engine?.release()
        engine = null
        gpuView.visibility = View.GONE

        val made = software ?: SoftwareEngine.create(this, softwareView) { reason ->
            titleView.text = reason
            note(reason)
        }.also { software = it }

        if (made == null) {
            titleView.text = "This phone has no software decoder to fall back on."
            note("libVLC is not available on this device")
            return
        }
        ensureSoftwareSurface {
            made.reattach()
            made.open(source, track, where)
            note("software surface ${softwareView.width}x${softwareView.height}, attached ${made.attached()}")
        }
        made.captions(captionsWanted)
        made.speed(speedWanted)
        engine = made
        arm()
    }

    /**
     * Waits for the software surface to be a real size before handing it a film.
     * The first attempt often lands while the window is still measuring, and a
     * player attached to nothing reports no error — it simply draws nothing.
     */
    private fun ensureSoftwareSurface(attempt: Int = 0, then: () -> Unit) {
        val engine_ = software
        val ready = engine_ != null && softwareView.width > 0 && softwareView.height > 0
        note("software surface attempt ${attempt + 1}: ${softwareView.width}x${softwareView.height}")
        if (ready || attempt >= 12) {
            then()
            return
        }
        handler.postDelayed({ ensureSoftwareSurface(attempt + 1, then) }, 300)
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed({ engine?.reattach() }, 300)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildChrome() {
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6000000.toInt())
            setPadding(
                Ui.dp(this@PlayerActivity, 16f), Ui.dp(this@PlayerActivity, 12f),
                Ui.dp(this@PlayerActivity, 16f), Ui.dp(this@PlayerActivity, 24f),
            )
        }

        titleView = Ui.label(this, "", 15f).apply {
            setPadding(0, 0, 0, Ui.dp(this@PlayerActivity, 4f))
        }
        val close = Ui.label(this, "✕", 18f, Ui.CHROME_MUTED).apply {
            setPadding(Ui.dp(this@PlayerActivity, 16f), 0, 0, Ui.dp(this@PlayerActivity, 6f))
            setOnClickListener { finish() }
        }
        controls.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
            addView(close)
        })

        scrub = SeekBar(this).apply {
            max = 1000
            thumb = null
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
        }
        controls.addView(scrub, LinearLayout.LayoutParams(-1, Ui.dp(this, 20f)).apply {
            topMargin = Ui.dp(this@PlayerActivity, 6f)
        })

        clock = Ui.label(this, "0:00 / 0:00", 13f, Ui.CHROME_MUTED)
        controls.addView(clock)

        playButton = button("❚❚", 20f)
        val previous = button("⏮", 20f)
        val next = button("⏭", 20f)
        speedButton = button("1×", 14f, Ui.CHROME_MUTED)
        captionsButton = button("CC", 14f, Ui.ACCENT)
        keepButton = button("⬇", 18f, Ui.CHROME_MUTED)

        controls.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(playButton)
            addView(previous, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@PlayerActivity, 8f) })
            addView(next, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@PlayerActivity, 8f) })
            addView(View(this@PlayerActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(speedButton)
            addView(captionsButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@PlayerActivity, 8f) })
            addView(keepButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@PlayerActivity, 8f) })
        })

        root.addView(controls, FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.BOTTOM })
        root.setOnClickListener {
            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        playButton.setOnClickListener {
            val playing = engine?.isPlaying == true
            if (playing) engine?.pause() else engine?.play()
            playButton.text = if (playing) "▶" else "❚❚"
            reveal()
        }
        previous.setOnClickListener { step(-1) }
        next.setOnClickListener { step(1) }
        speedButton.setOnClickListener { cycleSpeed() }
        captionsButton.setOnClickListener { toggleCaptions() }
        keepButton.setOnClickListener { keep() }

        scrub.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                val total = engine?.duration ?: 0L
                if (total <= 0) return
                val target = total * value / 1000
                engine?.seekTo(target)
                clock.text = Ui.time(target / 1000) + " / " + Ui.time(total / 1000)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {}

            override fun onStopTrackingTouch(bar: SeekBar) {}
        })

        arm()
    }

    private fun button(text: String, size: Float, color: Int = Ui.TEXT): TextView =
        Ui.label(this, text, size, color).apply {
            setPadding(
                Ui.dp(this@PlayerActivity, 12f), Ui.dp(this@PlayerActivity, 8f),
                Ui.dp(this@PlayerActivity, 12f), Ui.dp(this@PlayerActivity, 8f),
            )
            setOnClickListener { reveal() }
        }

    private fun reveal() {
        controls.visibility = View.VISIBLE
        arm()
    }

    private fun arm() {
        handler.removeCallbacksAndMessages(null)
        if (engine?.isPlaying == true) {
            handler.postDelayed({ controls.visibility = View.GONE }, 3500)
        }
        handler.post(ticker)
    }

    /** The clock under the bar, and the position written down every ten seconds. */
    private val ticker = object : Runnable {
        override fun run() {
            val total = engine?.duration ?: 0L
            val at = engine?.position ?: 0L
            if (total > 0) {
                playButton.text = if (engine?.isPlaying == true) "❚❚" else "▶"
                scrub.progress = (at * 1000 / total).toInt().coerceIn(0, 1000)
                clock.text = Ui.time(at / 1000) + " / " + Ui.time(total / 1000)
                if (at - lastSaved > 10_000) {
                    lastSaved = at
                    remember(at, total)
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun remember(at: Long, total: Long) {
        val episode = showing ?: return
        if (total <= 0) return
        Progress.remember(this, episode.page, at / 1000f, total / 1000f)
    }

    private fun step(direction: Int) {
        val season = season() ?: return
        val index = season.episodes.indexOfFirst { it.episode == episodeNumber }
        val target = season.episodes.getOrNull(index + direction)
        if (target == null) {
            clock.text = "No ${if (direction > 0) "next" else "previous"} episode in this season."
            note("no ${if (direction > 0) "next" else "previous"} episode in S$seasonNumber")
            return
        }
        saveNow()
        episodeNumber = target.episode
        showing = target
        engine?.release()
        engine = null
        lastSaved = 0L
        start(target)
    }

    private fun toggleCaptions() {
        captionsWanted = !captionsWanted
        engine?.captions(captionsWanted)
        captionsButton.setTextColor(if (captionsWanted) Ui.ACCENT else Ui.CHROME_MUTED)
        note(if (captionsWanted) "subtitles on" else "subtitles off")
    }

    private fun cycleSpeed() {
        speedWanted = when (speedWanted) {
            1f -> 1.25f
            1.25f -> 1.5f
            1.5f -> 2f
            2f -> 0.75f
            else -> 1f
        }
        engine?.speed(speedWanted)
        speedButton.text = if (speedWanted == speedWanted.toInt().toFloat()) "${speedWanted.toInt()}×"
        else "$speedWanted×"
        speedButton.setTextColor(if (speedWanted == 1f) Ui.CHROME_MUTED else Ui.ACCENT)
    }

    /** The site's own Download Video, answered into this app's storage. */
    private fun keep() {
        val episode = showing ?: return
        if (Downloads.isDownloaded(this, showTitle, seasonNumber, episode)) {
            keepButton.text = "✓"
            keepButton.setTextColor(Ui.ACCENT)
            note("${episode.page} is already on this phone")
            return
        }
        keepButton.setTextColor(Ui.CHROME_MUTED)
        lifecycleScope.launch {
            runCatching {
                Downloads.fetch(this@PlayerActivity, showTitle, seasonNumber, episode) { progress ->
                    runOnUiThread { keepButton.text = "${(progress * 100).toInt()}%" }
                }
            }.onSuccess { file ->
                keepButton.text = "✓"
                keepButton.setTextColor(Ui.ACCENT)
                note("saved ${file.name} (${file.length()} bytes)")
                toast("Saved ${file.name} · ${Ui.size(file.length())}")
            }.onFailure {
                keepButton.text = "⬇"
                note("save failed: ${it.message}")
                toast("Could not save: ${it.message}")
            }
        }
    }

    private fun saveNow() {
        val total = engine?.duration ?: 0L
        if (total <= 0) return
        remember(engine?.position ?: 0L, total)
        lifecycleScope.launch { runCatching { Progress.push(this@PlayerActivity) } }
    }

    override fun onPause() {
        super.onPause()
        saveNow()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        engine?.release()
        software = null
        super.onDestroy()
    }

    private fun toast(message: String) =
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()

    private fun note(line: String) {
        android.util.Log.i("Series", line)
        runCatching {
            val folder = getExternalFilesDir(null) ?: filesDir
            folder.mkdirs()
            File(folder, "log.txt").appendText(line + "\n")
        }
    }

    private companion object {
        const val EXTRA_SHOW = "show"
        const val EXTRA_SEASON = "season"
        const val EXTRA_EPISODE = "episode"
    }
}
