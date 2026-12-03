package ai.particle.series

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.launch
import java.io.File

/**
 * The library, drawn natively: the site's palette, its rounded glass cards and its
 * wording, but every row is a view the app owns rather than a page in a web
 * engine. Three levels — shows, then their seasons, then the episodes of a season
 * — with the system back button walking back up them, and a fourth that shows only
 * what is already on the phone.
 */
class MainActivity : ComponentActivity() {

    private lateinit var rows: RecyclerView
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var adapter: Rows

    private var shows: List<Show> = emptyList()
    private var saved: List<File> = emptyList()
    private var route: Route = Route.Shows

    /** Where the list is standing, and what it is listing because of it. */
    sealed class Route {
        object Shows : Route()
        object Offline : Route()
        data class Seasons(val show: Show) : Route()
        data class Episodes(val show: Show, val season: Season) : Route()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        root.addView(header())

        spinner = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            visibility = View.VISIBLE
        }
        root.addView(spinner, LinearLayout.LayoutParams(-1, Ui.dp(this, 2f)))

        status = Ui.label(this, "", 14f, Ui.MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(
                Ui.dp(this@MainActivity, 28f), Ui.dp(this@MainActivity, 48f),
                Ui.dp(this@MainActivity, 28f), 0,
            )
            visibility = View.GONE
        }
        root.addView(status)

        rows = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setBackgroundColor(Ui.BG)
            setPadding(
                Ui.dp(this@MainActivity, 16f), Ui.dp(this@MainActivity, 8f),
                Ui.dp(this@MainActivity, 16f), Ui.dp(this@MainActivity, 24f),
            )
            clipToPadding = false
        }
        adapter = Rows()
        rows.adapter = adapter
        root.addView(rows, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)

        // An episode named in the launch intent opens straight away, so the player
        // can be driven over adb when there is no hand on the screen.
        val asked = intent?.getStringExtra("show")
        if (!asked.isNullOrBlank() && intent.hasExtra("episode")) {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra("show", asked)
                    .putExtra("season", intent.getIntExtra("season", 1))
                    .putExtra("episode", intent.getIntExtra("episode", 1))
            )
        }
        load()
    }

    private fun header(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(this@MainActivity, 20f), Ui.dp(this@MainActivity, 16f),
                Ui.dp(this@MainActivity, 20f), Ui.dp(this@MainActivity, 6f),
            )
        }
        header.addView(Ui.label(this, "Series", 26f).apply {
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))

        header.addView(pill(if (route is Route.Offline) "☰ Library" else "⤓ Offline") {
            route = if (route is Route.Offline) Route.Shows else Route.Offline
            saved = Downloads.list(this@MainActivity)
            refresh()
        })
        header.addView(pill("◎ Sign in") { signIn() })
        return header
    }

    private fun pill(text: String, onClick: () -> Unit): TextView =
        Ui.label(this, text, 13f).apply {
            background = Ui.pill(this@MainActivity)
            setPadding(
                Ui.dp(this@MainActivity, 14f), Ui.dp(this@MainActivity, 8f),
                Ui.dp(this@MainActivity, 14f), Ui.dp(this@MainActivity, 8f),
            )
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = Ui.dp(this@MainActivity, 8f)
            }
            setOnClickListener { onClick() }
        }

    private fun load() {
        spinner.visibility = View.VISIBLE
        status.visibility = View.GONE
        lifecycleScope.launch {
            runCatching { Library.load(this@MainActivity) }
                .onSuccess {
                    shows = it
                    saved = Downloads.list(this@MainActivity)
                    spinner.visibility = View.GONE
                    route = Route.Shows
                    refresh()
                    log("library: ${shows.size} shows, ${saved.size} downloaded")
                }
                .onFailure {
                    spinner.visibility = View.GONE
                    status.visibility = View.VISIBLE
                    status.text = "The library did not load — ${it.message}\n\nTap here to try again."
                    status.setOnClickListener { load() }
                    log("library failed: ${it.message}")
                }
        }
    }

    private fun refresh() {
        adapter.notifyDataSetChanged()
        val count = adapter.itemCount
        status.visibility = if (count == 0) View.VISIBLE else View.GONE
        if (count > 0) return
        status.text = when (val current = route) {
            is Route.Shows -> "The library is empty."
            is Route.Offline -> "Nothing on the phone yet. Open an episode and press ⬇ to keep it."
            is Route.Seasons -> "${current.show.title} has no seasons yet."
            is Route.Episodes -> "Season ${current.season.season} has no episodes yet."
        }
    }

    override fun onBackPressed() {
        when (val current = route) {
            is Route.Episodes -> {
                route = Route.Seasons(current.show)
                refresh()
            }
            is Route.Seasons -> {
                route = Route.Shows
                refresh()
            }
            is Route.Offline -> {
                route = Route.Shows
                refresh()
            }
            is Route.Shows -> super.onBackPressed()
        }
    }

    private fun signIn() {
        val settings = Progress.settings(this)
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ui.dp(this@MainActivity, 24f), Ui.dp(this@MainActivity, 8f),
                Ui.dp(this@MainActivity, 24f), 0,
            )
        }
        holder.addView(Ui.label(
            this,
            "Progress is kept in your gist, the same one the site writes. Paste the token once.",
            12f, Ui.MUTED,
        ).apply { setPadding(0, 0, 0, Ui.dp(this@MainActivity, 12f)) })

        val gist = textField(holder, "Gist id", settings.gistId)
        val user = textField(holder, "GitHub name", settings.username)
        val token = textField(holder, "Token with gist scope", settings.token)

        android.app.AlertDialog.Builder(this)
            .setTitle("Sign in")
            .setView(holder)
            .setPositiveButton("Save") { _, _ ->
                Progress.saveSettings(
                    this,
                    GistSettings(
                        username = user.text.toString().trim(),
                        gistId = gist.text.toString().trim(),
                        token = token.text.toString().trim(),
                    ),
                )
                log("settings saved for ${user.text}")
                lifecycleScope.launch {
                    runCatching { Progress.pull(this@MainActivity) }
                        .onSuccess {
                            refresh()
                            toast("Progress pulled from the gist.")
                        }
                        .onFailure { toast("Could not pull progress: ${it.message}") }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun textField(holder: LinearLayout, hint: String, value: String): EditText {
        holder.addView(Ui.label(this, hint, 12f, Ui.MUTED).apply {
            setPadding(0, Ui.dp(this@MainActivity, 10f), 0, Ui.dp(this@MainActivity, 2f))
        })
        val input = EditText(this).apply {
            setText(value)
            setTextColor(Ui.TEXT)
            textSize = 14f
            setSingleLine(true)
        }
        holder.addView(input)
        return input
    }

    private fun toast(message: String) =
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()

    private fun log(line: String) {
        android.util.Log.i("Series", line)
        runCatching {
            val folder = getExternalFilesDir(null) ?: filesDir
            folder.mkdirs()
            File(folder, "log.txt").appendText(line + "\n")
        }
    }

    private fun play(show: Show, season: Season, episode: Episode) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra("show", show.title)
                .putExtra("season", season.season)
                .putExtra("episode", episode.episode)
        )
    }

    private inner class Rows : RecyclerView.Adapter<Rows.Holder>() {

        inner class Holder(val row: LinearLayout) : RecyclerView.ViewHolder(row)

        override fun getItemCount(): Int = when (val current = route) {
            is Route.Shows -> shows.size
            is Route.Seasons -> current.show.seasons.size
            is Route.Episodes -> current.season.episodes.size
            is Route.Offline -> saved.size
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.surface(parent.context)
                setPadding(
                    Ui.dp(parent.context, 12f), Ui.dp(parent.context, 12f),
                    Ui.dp(parent.context, 16f), Ui.dp(parent.context, 12f),
                )
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    bottomMargin = Ui.dp(parent.context, 10f)
                }
            }
            return Holder(row)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = holder.row
            row.removeAllViews()
            row.setOnClickListener(null)
            when (val current = route) {
                is Route.Shows -> bindShow(row, shows.getOrNull(position) ?: return)
                is Route.Seasons -> bindSeason(row, current.show, current.show.seasons.getOrNull(position) ?: return)
                is Route.Episodes -> bindEpisode(
                    row, current.show, current.season, current.season.episodes.getOrNull(position) ?: return
                )
                is Route.Offline -> bindSaved(row, saved.getOrNull(position) ?: return)
            }
        }

        private fun bindShow(row: LinearLayout, show: Show) {
            val poster = ImageView(row.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Ui.PANEL)
                show.poster?.let { load(it) }
            }
            row.addView(poster, LinearLayout.LayoutParams(
                Ui.dp(row.context, 62f), Ui.dp(row.context, 92f)
            ))

            val text = LinearLayout(row.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ui.dp(row.context, 16f), 0, 0, 0)
            }
            text.addView(Ui.label(row.context, show.title, 16f).apply {
                typeface = Typeface.DEFAULT_BOLD
            })
            val episodes = show.seasons.sumOf { it.episodes.size }
            text.addView(Ui.label(
                row.context,
                "${show.seasons.size} seasons · $episodes episodes",
                12f, Ui.MUTED,
            ).apply { setPadding(0, Ui.dp(row.context, 6f), 0, 0) })
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Ui.label(row.context, "›", 20f, Ui.MUTED))

            row.setOnClickListener {
                route = Route.Seasons(show)
                refresh()
            }
        }

        private fun bindSeason(row: LinearLayout, show: Show, season: Season) {
            val text = LinearLayout(row.context).apply { orientation = LinearLayout.VERTICAL }
            text.addView(Ui.label(row.context, "Season ${season.season}", 16f).apply {
                typeface = Typeface.DEFAULT_BOLD
            })
            text.addView(Ui.label(row.context, "${season.episodes.size} episodes", 12f, Ui.MUTED).apply {
                setPadding(0, Ui.dp(row.context, 6f), 0, 0)
            })
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Ui.label(row.context, "›", 20f, Ui.MUTED))
            row.setOnClickListener {
                route = Route.Episodes(show, season)
                refresh()
            }
        }

        private fun bindEpisode(row: LinearLayout, show: Show, season: Season, episode: Episode) {
            val text = LinearLayout(row.context).apply { orientation = LinearLayout.VERTICAL }
            text.addView(Ui.label(row.context, "S%02dE%02d".format(season.season, episode.episode), 15f).apply {
                typeface = Typeface.DEFAULT_BOLD
            })

            val at = Progress.secondsFor(row.context, episode.page)
            val length = Progress.durationFor(row.context, episode.page)
            val line = when {
                at != null && length != null && length > 0 ->
                    "resumes at ${Ui.time(at.toLong())} · ${"%.0f".format(at / length * 100)}%"
                at != null -> "resumes at ${Ui.time(at.toLong())}"
                else -> "not started"
            }
            text.addView(Ui.label(row.context, line, 12f, if (at != null) Ui.ACCENT else Ui.MUTED).apply {
                setPadding(0, Ui.dp(row.context, 6f), 0, 0)
            })

            if (at != null && length != null && length > 0) {
                text.addView(ProgressBar(row.context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = (at / length * 1000).toInt().coerceIn(0, 1000)
                    progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x22FFFFFF)
                    layoutParams = LinearLayout.LayoutParams(-1, Ui.dp(row.context, 3f)).apply {
                        topMargin = Ui.dp(row.context, 8f)
                    }
                })
            }
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))

            val kept = Downloads.isDownloaded(row.context, show.title, season.season, episode)
            row.addView(Ui.label(row.context, if (kept) "✓" else "▸", 18f, if (kept) Ui.ACCENT else Ui.MUTED))
            row.setOnClickListener { play(show, season, episode) }
        }

        private fun bindSaved(row: LinearLayout, file: File) {
            val text = LinearLayout(row.context).apply { orientation = LinearLayout.VERTICAL }
            text.addView(Ui.label(row.context, Downloads.titleOf(file), 15f).apply {
                typeface = Typeface.DEFAULT_BOLD
            })
            text.addView(Ui.label(row.context, Ui.size(file.length()), 12f, Ui.MUTED).apply {
                setPadding(0, Ui.dp(row.context, 6f), 0, 0)
            })
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))

            val remove = Ui.label(row.context, "✕", 16f, Ui.MUTED).apply {
                setPadding(Ui.dp(row.context, 16f), Ui.dp(row.context, 8f), Ui.dp(row.context, 4f), Ui.dp(row.context, 8f))
                setOnClickListener {
                    val gone = file.delete()
                    File(file.parentFile, file.nameWithoutExtension + ".vtt").delete()
                    saved = Downloads.list(this@MainActivity)
                    refresh()
                    toast(if (gone) "Deleted ${file.name}" else "Could not delete ${file.name}")
                    log("delete ${file.name}: $gone")
                }
            }
            row.addView(remove)
            row.setOnClickListener {
                val parsed = Progress.parseDownloaded(shows, file)
                if (parsed == null) {
                    toast("That file is not in the library any more.")
                    return@setOnClickListener
                }
                play(parsed.first, parsed.second, parsed.third)
            }
        }
    }
}
