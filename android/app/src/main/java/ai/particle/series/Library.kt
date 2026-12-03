package ai.particle.series

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class Episode(
    val episode: Int,
    val page: String,
    val sources: List<String>,
    val subtitle: String?,
)

data class Season(val season: Int, val episodes: List<Episode>)

data class Show(val title: String, val poster: String?, val seasons: List<Season>)

/**
 * The site publishes library.json, so the app reads the whole library in one
 * request instead of following the page URL scheme. The last copy is cached, so
 * a cold start with no network still shows what you have rather than nothing.
 */
object Library {
    // The published site first, the repository as the fallback: a Pages build
    // only runs when dispatched, so the raw copy is often newer and is what
    // keeps the app working between deploys.
    private val INDEXES = listOf(
        "https://methusan105.github.io/Series/library.json",
        "https://raw.githubusercontent.com/Methusan105/Series/main/library.json",
    )

    suspend fun load(context: Context, force: Boolean = false): List<Show> = withContext(Dispatchers.IO) {
        runCatching { context.filesDir.mkdirs() }
        val cache = File(context.filesDir, "library.json")
        if (!force && cache.exists()) {
            val cached = runCatching { parse(cache.readText()) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) return@withContext cached
        }
        val problems = mutableListOf<String>()
        for (url in INDEXES) {
            try {
                val fresh = fetch(url)
                // The cache is a courtesy, not a step: when storage refuses the
                // write the library still loads, it just has to be fetched again
                // next time instead of failing to open at all.
                runCatching { cache.writeText(fresh) }
                return@withContext parse(fresh)
            } catch (error: Exception) {
                problems += "${error::class.java.simpleName}: ${error.message} (${hostOf(url)})"
            }
        }
        if (cache.exists()) {
            val cached = runCatching { parse(cache.readText()) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) return@withContext cached
        }
        error("library.json is not published yet — " + problems.joinToString("; "))
    }

    private fun hostOf(url: String): String = url.substringAfter("://").substringBefore('/')

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        try {
            val code = connection.responseCode
            if (code != 200) error("HTTP $code")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            if (body.isBlank()) error("empty body")
            return body
        } finally {
            connection.disconnect()
        }
    }

    fun parse(json: String): List<Show> {
        val shows = mutableListOf<Show>()
        val root = JSONObject(json)
        val array = root.optJSONArray("shows") ?: return shows
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val seasons = mutableListOf<Season>()
            val seasonArray = item.optJSONArray("seasons") ?: continue
            for (seasonIndex in 0 until seasonArray.length()) {
                val seasonObject = seasonArray.getJSONObject(seasonIndex)
                val episodes = mutableListOf<Episode>()
                val episodeArray = seasonObject.optJSONArray("episodes") ?: continue
                for (episodeIndex in 0 until episodeArray.length()) {
                    val object_ = episodeArray.getJSONObject(episodeIndex)
                    val sources = mutableListOf<String>()
                    val sourceArray = object_.optJSONArray("sources")
                    if (sourceArray != null) {
                        for (sourceIndex in 0 until sourceArray.length()) {
                            sources += sourceArray.getString(sourceIndex)
                        }
                    }
                    episodes += Episode(
                        episode = object_.getInt("episode"),
                        page = object_.optString("page"),
                        sources = sources,
                        subtitle = object_.optString("subtitle").takeIf { it.isNotEmpty() },
                    )
                }
                seasons += Season(seasonObject.getInt("season"), episodes)
            }
            shows += Show(
                title = item.getString("title"),
                poster = item.optString("poster").takeIf { it.isNotEmpty() },
                seasons = seasons,
            )
        }
        return shows
    }
}
