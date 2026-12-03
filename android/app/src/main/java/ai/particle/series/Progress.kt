package ai.particle.series

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GistSettings(val username: String, val gistId: String, val token: String) {
    val usable: Boolean get() = gistId.isNotBlank() && token.isNotBlank()
}

/**
 * Progress lives in the same gist the website writes, so an episode started in a
 * browser resumes on the phone. The file is `video_progress.json` with a section
 * per site: `series` keyed by absolute page URL. The key has to match the site's
 * exactly — the scheme, host and percent-encoding of the path — or the two
 * would keep separate entries for the same episode.
 */
object Progress {
    private const val PREFS = "series"
    private const val KEY_SETTINGS = "gist"
    private const val GIST_FILE = "video_progress.json"
    private const val SECTION = "series"
    private const val API = "https://api.github.com/gists/"

    fun settings(context: Context): GistSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return GistSettings("", "", "")
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return GistSettings("", "", "")
        return GistSettings(
            username = json.optString("username"),
            gistId = json.optString("gistId"),
            token = json.optString("token"),
        )
    }

    fun saveSettings(context: Context, settings: GistSettings) {
        val json = JSONObject()
            .put("username", settings.username)
            .put("gistId", settings.gistId)
            .put("token", settings.token)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SETTINGS, json.toString()).apply()
    }

    /**
     * Progress lives beside the library cache, but storage on this phone has
     * refused that directory more than once — an open that returns ENOENT for a
     * folder that should exist — and an uncaught throw there took the whole app
     * down from a handler thread. So the directory is made, and when it cannot be
     * made the file moves somewhere that works rather than crashing.
     */
    private fun storeFile(context: Context): File {
        val home = runCatching { context.filesDir }.getOrNull()
        if (home != null) {
            runCatching { home.mkdirs() }
            if (home.exists()) return File(home, GIST_FILE)
        }
        val fallback = runCatching { context.getExternalFilesDir(null) }.getOrNull()
            ?.also { runCatching { it.mkdirs() } }
        return File(fallback ?: context.cacheDir, GIST_FILE)
    }

    // Held in memory because every episode row asks for its position: parsing the
    // file per row was the cost that made a list feel heavy, not the file itself.
    private var cached: JSONObject? = null

    fun readLocal(context: Context): JSONObject {
        cached?.let { return it }
        val file = storeFile(context)
        val loaded = if (file.exists()) {
            runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        } else {
            JSONObject()
        }
        cached = loaded
        return loaded
    }

    private fun writeLocal(context: Context, store: JSONObject) {
        cached = store
        runCatching { storeFile(context).writeText(store.toString()) }
            .onFailure { android.util.Log.e("Series", "progress not written: ${it.message}") }
    }

    fun urlFor(page: String): String =
        "https://methusan105.github.io/Series/" + page.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    fun secondsFor(context: Context, page: String): Float? {
        val entry = readLocal(context).optJSONObject(SECTION)?.optJSONObject(urlFor(page)) ?: return null
        if (!entry.has("progress")) return null
        return entry.optDouble("progress").toFloat()
    }

    fun remember(context: Context, page: String, seconds: Float, duration: Float) {
        val store = readLocal(context)
        val section = store.optJSONObject(SECTION) ?: JSONObject()
        val entry = JSONObject()
            .put("progress", seconds.toDouble())
            .put("duration", duration.toDouble())
            .put("updatedAt", System.currentTimeMillis())
        section.put(urlFor(page), entry)
        store.put(SECTION, section)
        store.put("last", urlFor(page))
        writeLocal(context, store)
    }

    data class Entry(val page: String, val seconds: Float, val updatedAt: Long)

    /** Everything with a position, newest first, the way the site's home page lists it. */
    fun entries(context: Context): List<Entry> {
        val section = readLocal(context).optJSONObject(SECTION) ?: return emptyList()
        val out = mutableListOf<Entry>()
        section.keys().forEach { url ->
            val entry = section.optJSONObject(url) ?: return@forEach
            val seconds = entry.optDouble("progress", 0.0).toFloat()
            if (seconds <= 0f) return@forEach
            val page = pageFromUrl(url) ?: return@forEach
            out += Entry(page, seconds, entry.optLong("updatedAt"))
        }
        return out.sortedByDescending { it.updatedAt }
    }

    /** `…/Series/Supernatural/S05/5.html` back to `Supernatural/S05/5.html`. */
    fun pageFromUrl(url: String): String? {
        val marker = "/Series/"
        val index = url.indexOf(marker)
        if (index < 0) return null
        val tail = url.substring(index + marker.length).substringBefore('#').substringBefore('?')
        return tail.split("/").joinToString("/") { segment -> segment.replace("%20", " ") }
    }

    /** Pull the gist, fold it into this device's copy, and report what came back. */
    suspend fun pull(context: Context): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settings(context)
            if (!settings.usable) error("no gist configured")
            val response = call("GET", API + settings.gistId, settings.token, null)
            val file = JSONObject(response).optJSONObject("files")?.optJSONObject(GIST_FILE)
            var content = file?.optString("content") ?: error("the gist has no $GIST_FILE")
            if (file.optBoolean("truncated")) {
                content = call("GET", file.optString("raw_url"), settings.token, null)
            }
            val remote = JSONObject(content)
            val local = readLocal(context)
            val merged = JSONObject()
            remote.optJSONObject(SECTION)?.let { merged.put(SECTION, it) }
            local.optJSONObject(SECTION)?.let { ours ->
                val bucket = merged.optJSONObject(SECTION) ?: JSONObject()
                ours.keys().forEach { key ->
                    val incoming = ours.optJSONObject(key) ?: return@forEach
                    val existing = bucket.optJSONObject(key)
                    val newer = existing == null ||
                        incoming.optLong("updatedAt") > existing.optLong("updatedAt")
                    if (newer) bucket.put(key, incoming)
                }
                merged.put(SECTION, bucket)
            }
            writeLocal(context, merged)
            val count = merged.optJSONObject(SECTION)?.length() ?: 0
            "pulled $count entries"
        }
    }

    /** Push this device's copy back, keeping the movies section the site owns. */
    suspend fun push(context: Context): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settings(context)
            if (!settings.usable) error("no gist configured")
            val existing = JSONObject(call("GET", API + settings.gistId, settings.token, null))
            val file = existing.optJSONObject("files")?.optJSONObject(GIST_FILE)
            val remote = file?.optString("content")?.let { runCatching { JSONObject(it) }.getOrNull() }
            val outgoing = remote ?: JSONObject()
            outgoing.put(SECTION, readLocal(context).optJSONObject(SECTION) ?: JSONObject())
            val body = JSONObject().put(
                "files", JSONObject().put(GIST_FILE, JSONObject().put("content", outgoing.toString()))
            )
            call("PATCH", API + settings.gistId, settings.token, body.toString())
            val count = outgoing.optJSONObject(SECTION)?.length() ?: 0
            "pushed $count entries"
        }
    }

    /** Work out which show, season and episode a downloaded file belongs to. */
    fun parseDownloaded(shows: List<Show>, file: File): Triple<Show, Season, Episode>? {
        val showTitle = file.parentFile?.parentFile?.name ?: return null
        val seasonName = file.parentFile?.name ?: return null
        val number = file.nameWithoutExtension.toIntOrNull() ?: return null
        val show = shows.firstOrNull { it.title == showTitle } ?: return null
        val season = show.seasons.firstOrNull { "S%02d".format(it.season) == seasonName } ?: return null
        val episode = season.episodes.firstOrNull { it.episode == number } ?: return null
        return Triple(show, season, episode)
    }

    private fun call(method: String, url: String, token: String, body: String?): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("Authorization", "token $token")
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "SeriesApp")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) error("GitHub returned $code: ${text.take(160)}")
            return text
        } finally {
            connection.disconnect()
        }
    }
}
