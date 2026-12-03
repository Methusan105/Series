package ai.particle.series

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.core.view.doOnLayout
import androidx.media3.ui.PlayerView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

/**
 * Two decoders behind one set of controls.
 *
 * MediaCodec is the one to want: it decodes on the phone's own hardware, draws on
 * the GPU and leaves the battery alone, and on this library that covers HEVC Main
 * 10 at 1080p and 4K. What it cannot do is 10-bit H.264 — `avc1.6E0032` — because
 * no phone ships a hardware decoder for that profile, and Media3 has no software
 * one to fall back on.
 *
 * libVLC carries its own decoders, so when MediaCodec refuses a file the same
 * media is opened again in software. Slower and warmer, but it plays, and the
 * chrome above it never notices which engine is underneath.
 */
interface Engine {
    val isPlaying: Boolean
    val duration: Long
    val position: Long
    fun open(uri: Uri, subtitle: Uri?, startMs: Long)
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun speed(value: Float)
    fun captions(enabled: Boolean)

    /** True once this engine has somewhere real to draw. */
    fun attached(): Boolean = true

    /** Called whenever the window comes back to the front. */
    fun reattach() {}

    fun release()
}

/** The GPU path. Throws the failure back so the caller can hand the file to the other engine. */
@OptIn(UnstableApi::class)
class GpuEngine(
    context: Context,
    private val view: PlayerView,
    private val onFailure: (PlaybackException) -> Unit,
) : Engine {

    private val player: ExoPlayer = run {
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        ExoPlayer.Builder(context, renderers).build().apply {
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) = onFailure(error)
            })
        }
    }

    init {
        view.player = player
        view.useController = false
    }

    override val isPlaying: Boolean get() = player.isPlaying
    override val duration: Long get() = player.duration.coerceAtLeast(0L)
    override val position: Long get() = player.currentPosition.coerceAtLeast(0L)

    override fun open(uri: Uri, subtitle: Uri?, startMs: Long) {
        val item = MediaItem.Builder().setUri(uri).apply {
            if (subtitle != null) {
                setSubtitleConfigurations(
                    listOf(
                        MediaItem.SubtitleConfiguration.Builder(subtitle)
                            .setMimeType(mimeOf(subtitle))
                            .setLanguage("en")
                            .setLabel("English")
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build()
                    )
                )
            }
        }.build()
        player.setMediaItem(item, startMs)
        player.prepare()
        player.playWhenReady = true
    }

    override fun play() { player.play() }
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) = player.seekTo(ms.coerceAtLeast(0L))
    override fun speed(value: Float) = player.setPlaybackSpeed(value)

    override fun captions(enabled: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .build()
    }

    override fun release() {
        view.player = null
        player.release()
    }

    private fun mimeOf(uri: Uri): String =
        if (uri.toString().endsWith(".srt", true)) MimeTypes.APPLICATION_SUBRIP
        else MimeTypes.TEXT_VTT
}

/** The path that always plays: libVLC's own decoders, in software when asked. */
class SoftwareEngine private constructor(
    private val libVlc: LibVLC,
    private val player: MediaPlayer,
    private val layout: VLCVideoLayout,
) : Engine {

    private var rate = 1f
    private var captionsOn = true

    override val isPlaying: Boolean get() = player.isPlaying
    override val duration: Long get() = player.length.coerceAtLeast(0L)
    override val position: Long get() = player.time.coerceAtLeast(0L)

    override fun attached(): Boolean =
        layout.width > 0 && layout.height > 0 && runCatching { player.vlcVout.areViewsAttached() }.getOrDefault(false)

    /**
     * The surface only exists once the window is laid out and awake — an activity
     * that was created while the screen slept has a zero-sized view, and libVLC
     * attached to it draws nothing at all. So the attach is a thing to retry, on
     * every resume, until the surface reports a size.
     */
    override fun reattach() {
        if (attached()) return
        if (layout.width <= 0 || layout.height <= 0) return
        runCatching {
            if (!player.vlcVout.areViewsAttached()) player.attachViews(layout, null, false, false)
        }.onFailure { android.util.Log.e("Series", "software views refused: ${it.message}") }
    }

    override fun open(uri: Uri, subtitle: Uri?, startMs: Long) {
        val media = Media(libVlc, uri).apply {
            // Software on purpose: this engine exists because the hardware refused
            // the file, so asking the hardware again would only fail again.
            setHWDecoderEnabled(false, false)
            addOption(":avcodec-hw=none")
            addOption(":network-caching=3000")
            if (startMs > 1000) addOption(":start-time=${startMs / 1000}")
            if (subtitle != null) {
                addOption(":sub-file=$subtitle")
                addOption(":sub-autodetect-file=1")
            }
        }
        player.media = media
        media.release()
        player.play()
        player.rate = rate
    }

    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) { player.time = ms.coerceAtLeast(0L) }

    override fun speed(value: Float) {
        rate = value
        player.rate = value
    }

    override fun captions(enabled: Boolean) {
        captionsOn = enabled
        // VLC numbers subtitle tracks from one; -1 is what turns them off.
        runCatching { player.spuTrack = if (enabled) 1 else -1 }
    }

    override fun release() {
        runCatching { player.stop(); player.detachViews(); player.release() }
        libVlc.release()
    }

    companion object {
        /**
         * Null when this device has no libVLC for its ABI. The library is checked
         * before the player is built, because libVLC's own constructor calls
         * System.exit when the native library will not load — an app that dies
         * instead of falling back.
         */
        fun create(context: Context, layout: VLCVideoLayout, onFailure: (String) -> Unit): SoftwareEngine? {
            if (runCatching { System.loadLibrary("vlcjni") }.isFailure) return null
            return runCatching {
                val lib = LibVLC(context, arrayListOf("--no-drop-late-frames", "--no-skip-frames"))
                val player = MediaPlayer(lib)
                player.setEventListener { event ->
                    if (event.type == MediaPlayer.Event.EncounteredError) {
                        onFailure("libVLC could not decode this file either")
                    }
                }
                SoftwareEngine(lib, player, layout)
            }.onFailure { android.util.Log.e("Series", "no software engine: ${it.message}") }
                .getOrNull()
        }
    }
}
