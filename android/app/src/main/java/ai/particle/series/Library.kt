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
    private const val INDEX = "https://methusan105.github.io/Series/library.json"

    suspend fun load(context: Context, force: Boolean = false): List<Show> = withContext(Dispatchers.IO) {
        val cache = File(context.filesDir, "library.json")
        if (!force && cache.exists()) {
            val cached = parse(cache.readText())
            if (cached.isNotEmpty()) return@withContext cached
        }
        val fresh = runCatching { fetch(INDEX) }.getOrNull()
        if (fresh != null) {
            cache.writeText(fresh)
            return@withContext parse(fresh)
        }
        if (cache.exists()) parse(cache.readText()) else emptyList()
    }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        try {
            if (connection.responseCode != 200) error("library.json returned ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { it.readText() }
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
