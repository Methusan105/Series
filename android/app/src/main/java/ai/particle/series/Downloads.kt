package ai.particle.series

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Episodes are kept in app storage, so uninstalling takes them with it and no
 * storage permission is needed. A download goes to a .part file and is renamed
 * only when it is whole, so an interrupted episode never looks playable.
 */
object Downloads {
    private fun root(context: Context) = File(context.filesDir, "downloads")

    private fun folder(context: Context, show: String, season: Int): File =
        File(root(context), "$show/S%02d".format(season))

    fun file(context: Context, show: String, season: Int, episode: Episode): File =
        File(folder(context, show, season), "%02d.mp4".format(episode.episode))

    fun subtitle(context: Context, show: String, season: Int, episode: Episode): File =
        File(folder(context, show, season), "%02d.vtt".format(episode.episode))

    fun isDownloaded(context: Context, show: String, season: Int, episode: Episode): Boolean =
        file(context, show, season, episode).exists()

    fun totalBytes(context: Context): Long =
        root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun list(context: Context): List<File> =
        root(context).walkTopDown().filter { it.isFile && it.extension == "mp4" }.sortedBy { it.path }.toList()

    fun delete(context: Context, show: String, season: Int, episode: Episode): Boolean {
        val video = file(context, show, season, episode)
        val track = subtitle(context, show, season, episode)
        track.delete()
        return !video.exists() || video.delete()
    }

    suspend fun fetch(
        context: Context,
        show: String,
        season: Int,
        episode: Episode,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val target = file(context, show, season, episode)
        val partial = File(target.path + ".part")
        target.parentFile?.mkdirs()
        val url = episode.sources.firstOrNull() ?: error("this episode has no source")

        var connection: HttpURLConnection? = null
        try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.instanceFollowRedirects = true
            if (connection.responseCode !in 200..299) error("download returned ${connection.responseCode}")
            val length = connection.contentLengthLong
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (length > 0) {
                            val percent = (copied * 100 / length).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent / 100f)
                            }
                        }
                    }
                }
            }
            if (length > 0 && partial.length() != length) error("download stopped at ${partial.length()} of $length")
            if (target.exists()) target.delete()
            if (!partial.renameTo(target)) error("could not move the finished download into place")
            episode.subtitle?.let { writeSubtitle(context, show, season, episode, it) }
            onProgress(1f)
            target
        } finally {
            partial.delete()
            connection?.disconnect()
        }
    }

    private fun writeSubtitle(context: Context, show: String, season: Int, episode: Episode, url: String) {
        runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            if (connection.responseCode in 200..299) {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                subtitle(context, show, season, episode).writeText(text)
            }
            connection.disconnect()
        }
    }

    fun titleOf(file: File): String {
        val season = file.parentFile?.name ?: ""
        val show = file.parentFile?.parentFile?.name ?: ""
        return "$show $season · episode ${file.nameWithoutExtension.toIntOrNull() ?: file.nameWithoutExtension}"
    }
}
