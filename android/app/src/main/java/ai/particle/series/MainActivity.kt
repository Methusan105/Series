package ai.particle.series

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SeriesApp()
            }
        }
    }
}

private sealed class Screen {
    object Library : Screen()
    data class Seasons(val show: Show) : Screen()
    data class Episodes(val show: Show, val season: Season) : Screen()
    data class Watch(val show: Show, val season: Season, val episode: Episode, val local: File?) : Screen()
    object Downloads : Screen()
    data class Error(val message: String) : Screen()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeriesApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var shows by remember { mutableStateOf<List<Show>?>(null) }
    var screen by remember { mutableStateOf<Screen>(Screen.Library) }
    var failure by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableStateOf(0) }

    LaunchedEffect(reloads) {
        shows = null
        failure = null
        val loaded = runCatching { Library.load(context, force = reloads > 0) }
        shows = loaded.getOrDefault(emptyList())
        failure = loaded.exceptionOrNull()?.message
    }

    BackHandler(enabled = screen != Screen.Library) {
        screen = when (val now = screen) {
            is Screen.Seasons -> Screen.Library
            is Screen.Episodes -> Screen.Seasons(now.show)
            is Screen.Watch -> Screen.Episodes(now.show, now.season)
            else -> Screen.Library
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (val now = screen) {
                            is Screen.Seasons -> now.show.title
                            is Screen.Episodes -> "${now.show.title} · S${now.season.season}"
                            is Screen.Watch -> "${now.show.title} · S${now.season.season}E${now.episode.episode}"
                            Screen.Downloads -> "Downloaded"
                            else -> "Series"
                        }
                    )
                },
                actions = {
                    if (screen == Screen.Library) {
                        TextButton(onClick = { screen = Screen.Downloads }) { Text("Downloads") }
                    }
                },
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (val now = screen) {
                Screen.Library -> LibraryScreen(
                    shows = shows,
                    failure = failure,
                    onShow = { screen = Screen.Seasons(it) },
                    onDownloads = { screen = Screen.Downloads },
                    onRetry = { reloads += 1 },
                )
                is Screen.Seasons -> SeasonScreen(now.show) { screen = Screen.Episodes(now.show, it) }
                is Screen.Episodes -> EpisodeScreen(
                    show = now.show,
                    season = now.season,
                    onWatch = { episode -> screen = Screen.Watch(now.show, now.season, episode, localFor(context, now.show, now.season, episode)) },
                )
                is Screen.Watch -> WatchScreen(
                    show = now.show,
                    season = now.season,
                    episode = now.episode,
                    local = now.local,
                )
                Screen.Downloads -> DownloadsScreen(
                    onPlay = { file ->
                        scope.launch {
                            val showsNow = Library.load(context)
                            val opened = openLocal(showsNow, file)
                            if (opened != null) {
                                val (show, season, episode) = opened
                                screen = Screen.Watch(show, season, episode, file)
                            }
                        }
                    },
                )
                is Screen.Error -> Text(now.message, Modifier.padding(16.dp))
            }
        }
    }
}

private fun localFor(context: android.content.Context, show: Show, season: Season, episode: Episode): File? =
    Downloads.file(context, show.title, season.season, episode).takeIf { it.exists() }

private fun openLocal(shows: List<Show>, file: File): Triple<Show, Season, Episode>? {
    val showTitle = file.parentFile?.parentFile?.name ?: return null
    val seasonName = file.parentFile?.name ?: return null
    val number = file.nameWithoutExtension.toIntOrNull() ?: return null
    val show = shows.firstOrNull { it.title == showTitle } ?: return null
    val season = show.seasons.firstOrNull { "S%02d".format(it.season) == seasonName } ?: return null
    val episode = season.episodes.firstOrNull { it.episode == number } ?: return null
    return Triple(show, season, episode)
}

@Composable
private fun LibraryScreen(
    shows: List<Show>?,
    failure: String?,
    onShow: (Show) -> Unit,
    onDownloads: () -> Unit,
    onRetry: () -> Unit,
) {
    when {
        shows == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        shows.isEmpty() -> Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("No library yet", style = MaterialTheme.typography.titleMedium)
            Text(
                failure ?: "library.json could not be read",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) { Text("Retry") }
        }
        else -> LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = rememberLazyGridState(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(shows, key = { it.title }) { show ->
                Column(Modifier.clickable { onShow(show) }) {
                    AsyncImage(
                        model = show.poster,
                        contentDescription = show.title,
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                    )
                    Text(
                        show.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SeasonScreen(show: Show, onSeason: (Season) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(show.seasons, key = { it.season }) { season ->
            Row(
                Modifier.fillMaxWidth().clickable { onSeason(season) }.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Season ${season.season}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text("${season.episodes.size} episodes", style = MaterialTheme.typography.bodySmall)
            }
            Divider()
        }
    }
}

@Composable
private fun EpisodeScreen(show: Show, season: Season, onWatch: (Episode) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress = remember { mutableStateMapOf<Int, Float>() }
    val done = remember { mutableStateMapOf<Int, Boolean>() }
    val failed = remember { mutableStateMapOf<Int, String>() }

    LazyColumn(Modifier.fillMaxSize()) {
        items(season.episodes, key = { it.episode }) { episode ->
            val downloaded = done[episode.episode] ?: Downloads.isDownloaded(context, show.title, season.season, episode)
            val running = progress[episode.episode]
            Row(
                Modifier.fillMaxWidth().clickable { onWatch(episode) }.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("E${episode.episode}", Modifier.size(width = 56.dp, height = 24.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (downloaded) "Downloaded" else "Stream", style = MaterialTheme.typography.bodyMedium)
                    if (running != null) {
                        LinearProgressIndicator(progress = { running }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                    }
                    failed[episode.episode]?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFF6B6B))
                    }
                }
                if (downloaded) {
                    TextButton(onClick = {
                        Downloads.delete(context, show.title, season.season, episode)
                        done[episode.episode] = false
                    }) { Text("Remove") }
                } else if (running == null) {
                    TextButton(onClick = {
                        progress[episode.episode] = 0f
                        failed.remove(episode.episode)
                        scope.launch {
                            runCatching {
                                Downloads.fetch(context, show.title, season.season, episode) { fraction ->
                                    progress[episode.episode] = fraction
                                }
                            }.onSuccess {
                                done[episode.episode] = true
                            }.onFailure {
                                failed[episode.episode] = it.message ?: "download failed"
                            }
                            progress.remove(episode.episode)
                        }
                    }) { Text("Download") }
                }
            }
            Divider()
        }
    }
}

@Composable
private fun WatchScreen(show: Show, season: Season, episode: Episode, local: File?) {
    val context = LocalContext.current
    val uri = local?.let { Uri.fromFile(it) }
        ?: episode.sources.firstOrNull()?.let { Uri.parse(it) }
        ?: return

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            val subtitle = local?.let { Downloads.subtitle(context, show.title, season.season, episode) }
                ?.takeIf { it.exists() }?.let { Uri.fromFile(it) }
                ?: episode.subtitle?.let { Uri.parse(it) }
            val item = MediaItem.Builder().setUri(uri).apply {
                if (subtitle != null) {
                    setSubtitleConfigurations(
                        listOf(
                            MediaItem.SubtitleConfiguration.Builder(subtitle)
                                .setMimeType(MimeTypes.TEXT_VTT)
                                .setLanguage("en")
                                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                                .build()
                        )
                    )
                }
            }.build()
            setMediaItem(item)
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(Unit) {
        onDispose { player.release() }
    }

    AndroidView(
        factory = { viewContext ->
            PlayerView(viewContext).apply {
                this.player = player
                useController = true
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun DownloadsScreen(onPlay: (File) -> Unit) {
    val context = LocalContext.current
    val files = remember { Downloads.list(context) }
    if (files.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Nothing downloaded yet") }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(files, key = { it.path }) { file ->
            Column(Modifier.fillMaxWidth().clickable { onPlay(file) }.padding(16.dp)) {
                Text(Downloads.titleOf(file), style = MaterialTheme.typography.bodyLarge)
                Text("${file.length() / (1024 * 1024)} MB", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
