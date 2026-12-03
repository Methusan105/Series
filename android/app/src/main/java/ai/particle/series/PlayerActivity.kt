package ai.particle.series

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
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
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import java.io.File

/**
 * One episode, decoded by MediaCodec on the GPU and drawn into a Surface the
 * compositor owns — the same decoder the browser uses on this phone, without the
 * browser. When the episode is already on disk, the file plays instead of the
 * network, with its subtitle beside it.
 *
 * The chrome is the site's: its accent, its pill buttons, a scrubber that fills
 * in #e50914. It is drawn here rather than by video.js because there is no page.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var controls: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var playButton: TextView
    private lateinit var clock: TextView
    private lateinit var scrub: SeekBar
    private lateinit var captions: TextView
    private lateinit var speedButton: TextView
    private lateinit var keepButton: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var shows: List<Show> = emptyList()
    private var showTitle = ""
    private var seasonNumber = 1
    private var episodeNumber = 0
    private var size = 1
    private var showing: Episode? = null
    private var lastSaved = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG
        showTitle = intent.getStringExtra(EXTRA_SHOW).orEmpty()
        seasonNumber = intent.getIntExtra(EXTRA_SEASON, 1)
        episodeNumber = intent.getIntExtra(EXTRA_EPISODE, 0)

        val root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }
        view = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Ui.BG)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setKeepContentOnPlayerReset(true)
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))

        // Decoder fallback lives on the renderers factory, not the player: HEVC is
        // the only codec the library uses, so a device that refuses one decoder
        // gets the next before the file is called unplayable.
        val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderers).build().apply {
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) arm() else controls.visibility = View.VISIBLE
                }

                override fun onPlayerError(error: PlaybackException) {
                    note("playback failed: ${error.errorCodeName} ${error.message}")
                    this@PlayerActivity.clock.text =
                        "Could not play this file — ${error.errorCodeName}"
                    controls.visibility = View.VISIBLE
                }
            })
        }
        view.player = player

        buildControls(root)
        tick()
        open()
    }

    private fun season(): Season? = shows.firstOrNull { it.title == showTitle }
        ?.seasons?.firstOrNull { it.season == seasonNumber }

    private fun open() {
        controls.visibility = View.VISIBLE
        titleView.text = "$showTitle S%02dE%02d".format(seasonNumber, episodeNumber)
        lifecycleScope.launch {
            shows = runCatching { Library.load(this@PlayerActivity) }.getOrDefault(emptyList())
            val season = season()
            if (season == null) {
                clock.text = "That season is not in the library."
                note("no season $seasonNumber in $showTitle")
                return@launch
            }
            size = season.episodes.size
            val episode = season.episodes.firstOrNull { it.episode == episodeNumber }
            if (episode == null) {
                clock.text = "That episode is not in the library."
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
        val source = if (kept) android.net.Uri.fromFile(local) else episode.sources.firstOrNull()?.let {
            android.net.Uri.parse(it)
        }
        if (source == null) {
            clock.text = "This episode has no source."
            note("${episode.page} has no source")
            return
        }
        val track = if (kept) {
            Downloads.subtitle(this, showTitle, seasonNumber, episode)
                .takeIf { it.exists() }?.let { android.net.Uri.fromFile(it) }
        } else {
            episode.subtitle?.let { android.net.Uri.parse(it) }
        }

        val item = MediaItem.Builder().setUri(source).apply {
            if (track != null) {
                val subtitle = MediaItem.SubtitleConfiguration.Builder(track)
                    .setMimeType(if (track.toString().endsWith(".srt", true)) MimeTypes.APPLICATION_SUBRIP else MimeTypes.TEXT_VTT)
                    .setLanguage("en")
                    .setLabel("English")
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
                setSubtitleConfigurations(listOf(subtitle))
            }
        }.build()

        val at = Progress.secondsFor(this, episode.page)?.times(1000)?.toLong() ?: 0L
        player.setMediaItem(item, at)
        player.prepare()
        lastSaved = 0L
        keepButton.text = if (kept) "✓" else "⬇"
        keepButton.setTextColor(if (kept) Ui.ACCENT else Ui.MUTED)
        captions.setTextColor(Ui.ACCENT)
        note("playing ${if (kept) local.name else episode.page} at ${at / 1000}s" + (if (track != null) " with subtitles" else ""))
    }

    private fun buildControls(root: FrameLayout) {
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6000000.toInt())
            setPadding(
                Ui.dp(this@PlayerActivity, 16f), Ui.dp(this@PlayerActivity, 12f),
                Ui.dp(this@PlayerActivity, 16f), Ui.dp(this@PlayerActivity, 24f),
            )
        }

        titleView = Ui.label(this, "", 15f).apply { typeface = Typeface.DEFAULT_BOLD }
        val close = Ui.label(this, "✕", 18f, Ui.MUTED).apply {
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

        clock = Ui.label(this, "0:00 / 0:00", 13f, Ui.MUTED)
        controls.addView(clock)

        playButton = control(PAUSE)
        val previous = control("⏮")
        val next = control("⏭")
        speedButton = control("1×", 14f, Ui.MUTED)
        captions = control("CC", 14f, Ui.ACCENT)
        keepButton = control("⬇", 18f, Ui.MUTED)

        controls.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(playButton)
            addView(previous)
            addView(next)
            addView(View(this@PlayerActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(speedButton)
            addView(captions)
            addView(keepButton)
        })

        root.addView(controls, FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.BOTTOM })
        root.setOnClickListener {
            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        playButton.setOnClickListener {
            if (player.isPlaying) player.pause() else player.play()
        }
        previous.setOnClickListener { step(-1) }
        next.setOnClickListener { step(1) }
        speedButton.setOnClickListener { cycleSpeed() }
        captions.setOnClickListener { toggleCaptions() }
        keepButton.setOnClickListener { keep() }

        scrub.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = player.duration.coerceAtLeast(0L)
                if (duration <= 0) return
                val target = duration * value / 1000
                player.seekTo(target)
                clock.text = Ui.time(target / 1000) + " / " + Ui.time(duration / 1000)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {}

            override fun onStopTrackingTouch(bar: SeekBar) {}
        })

        arm()
    }

    private fun control(text: String, size: Float = 20f, color: Int = Ui.TEXT): TextView =
        Ui.label(this, text, size, color).apply {
            setPadding(
                Ui.dp(this@PlayerActivity, 14f), Ui.dp(this@PlayerActivity, 10f),
                Ui.dp(this@PlayerActivity, 14f), Ui.dp(this@PlayerActivity, 10f),
            )
            setOnClickListener { controls.visibility = View.VISIBLE; arm() }
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }

    private fun arm() {
        handler.removeCallbacksAndMessages(null)
        if (player.isPlaying) handler.postDelayed({ controls.visibility = View.GONE }, 3500)
        handler.post(ticker)
    }

    private fun tick() {
        handler.post(ticker)
    }

    /** The clock under the bar, and the position written down every ten seconds. */
    private val ticker = object : Runnable {
        override fun run() {
            val duration = player.duration.coerceAtLeast(0L)
            if (duration > 0) {
                val at = player.currentPosition
                playButton.text = if (player.isPlaying) PAUSE else PLAY
                scrub.progress = (at * 1000 / duration).toInt()
                clock.text = Ui.time(at / 1000) + " / " + Ui.time(duration / 1000)
                if (at - lastSaved > 10_000) {
                    lastSaved = at
                    remember(at, duration)
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun remember(at: Long, duration: Long) {
        val episode = showing ?: return
        if (duration <= 0) return
        Progress.remember(this, episode.page, at / 1000f, duration / 1000f)
    }

    private fun step(direction: Int) {
        val season = season() ?: return
        val index = season.episodes.indexOfFirst { it.episode == episodeNumber }
        val target = season.episodes.getOrNull(index + direction)
        if (target == null) {
            note("no ${if (direction > 0) "next" else "previous"} episode in S$seasonNumber")
            clock.text = "No ${if (direction > 0) "next" else "previous"} episode in this season."
            return
        }
        saveNow()
        episodeNumber = target.episode
        player.stop()
        open()
    }

    private fun toggleCaptions() {
        val disabled = player.trackSelectionParameters.disabledTrackTypes
            .contains(C.TRACK_TYPE_TEXT)
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !disabled)
            .build()
        captions.setTextColor(if (disabled) Ui.ACCENT else Ui.MUTED)
        note(if (disabled) "subtitles on" else "subtitles off")
    }

    private fun cycleSpeed() {
        val next = when (player.playbackParameters.speed) {
            1f -> 1.25f
            1.25f -> 1.5f
            1.5f -> 2f
            2f -> 0.75f
            else -> 1f
        }
        player.setPlaybackSpeed(next)
        speedButton.text = if (next == next.toInt().toFloat()) "${next.toInt()}×" else next.toString().replace(".", ".") + "×"
        speedButton.setTextColor(if (next == 1f) Ui.MUTED else Ui.ACCENT)
    }

    /** The site's own Download Video, answered into this app's storage. */
    private fun keep() {
        val episode = showing ?: return
        if (Downloads.isDownloaded(this, showTitle, seasonNumber, episode)) {
            note("${episode.page} is already on this phone")
            keepButton.text = "✓"
            keepButton.setTextColor(Ui.ACCENT)
            return
        }
        keepButton.text = "0%"
        keepButton.setTextColor(Ui.MUTED)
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
        val duration = player.duration.coerceAtLeast(0L)
        if (duration <= 0) return
        remember(player.currentPosition, duration)
        lifecycleScope.launch { runCatching { Progress.push(this@PlayerActivity) } }
    }

    override fun onPause() {
        super.onPause()
        saveNow()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player.release()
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
        const val PLAY = "▶"
        const val PAUSE = "❚❚"
    }
}
