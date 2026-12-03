package ai.particle.series

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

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
    object Continue : Screen()
    object Downloads : Screen()
    object Settings : Screen()
    data class Seasons(val show: Show) : Screen()
    data class Episodes(val show: Show, val season: Season) : Screen()
    data class Watch(val show: Show, val season: Season, val episode: Episode, val local: File?) : Screen()
}

@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun SeriesApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var shows by remember { mutableStateOf<List<Show>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableStateOf(0) }
    var screen by remember { mutableStateOf<Screen>(Screen.Library) }
    var settings by remember { mutableStateOf(Progress.settings(context)) }
    var note by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reloads) {
        shows = null
        failure = null
        val loaded = runCatching { Library.load(context, force = reloads > 0) }
        shows = loaded.getOrDefault(emptyList())
        failure = loaded.exceptionOrNull()?.message
    }

    // A saved gist is a login: it is read once at startup and used from then on,
    // so progress follows across devices without being retyped.
    LaunchedEffect(settings.token, settings.gistId) {
        if (!settings.usable) return@LaunchedEffect
        val pulled = Progress.pull(context)
        note = pulled.fold({ it }, {
            // No network is not something to report: the local copy is what the
            // app runs on offline, and the gist is only the shared one.
            if (online(context)) "gist: ${it.message}" else "offline — using this phone's progress"
        })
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
                            is Screen.Watch -> "S${now.season.season}E${now.episode.episode}"
                            Screen.Continue -> "Continue watching"
                            Screen.Downloads -> "Downloaded"
                            Screen.Settings -> "Gist login"
                            else -> "Series"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    when (screen) {
                        Screen.Library -> {
                            TextButton(onClick = { screen = Screen.Continue }) { Text("Continue") }
                            TextButton(onClick = { screen = Screen.Downloads }) { Text("Downloads") }
                            TextButton(onClick = { screen = Screen.Settings }) { Text("Account") }
                        }
                        else -> {
                            TextButton(onClick = { screen = Screen.Library }) { Text("Shows") }
                        }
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
                    note = note,
                    onShow = { screen = Screen.Seasons(it) },
                    onRetry = { reloads += 1 },
                )
                is Screen.Seasons -> SeasonScreen(now.show) { screen = Screen.Episodes(now.show, it) }
                is Screen.Episodes -> EpisodeScreen(
                    show = now.show,
                    season = now.season,
                    onWatch = { episode ->
                        screen = Screen.Watch(
                            now.show,
                            now.season,
                            episode,
                            Downloads.file(context, now.show.title, now.season.season, episode)
                                .takeIf { it.exists() },
                        )
                    },
                )
                is Screen.Watch -> {
                    val episodes = now.season.episodes
                    val index = episodes.indexOfFirst { it.episode == now.episode.episode }
                    fun open(episode: Episode) {
                        screen = Screen.Watch(
                            now.show,
                            now.season,
                            episode,
                            Downloads.file(context, now.show.title, now.season.season, episode)
                                .takeIf { it.exists() },
                        )
                    }
                    WatchScreen(
                        show = now.show,
                        season = now.season,
                        episode = now.episode,
                        local = now.local,
                        onSaved = { seconds, duration ->
                            Progress.remember(context, now.episode.page, seconds, duration)
                        },
                        onPrev = if (index > 0) ({ open(episodes[index - 1]) }) else null,
                        onNext = if (index >= 0 && index + 1 < episodes.size) ({ open(episodes[index + 1]) }) else null,
                        onBack = { screen = Screen.Episodes(now.show, now.season) },
                        onFinished = { scope.launch { if (online(context)) Progress.push(context) } },
                    )
                }
                Screen.Continue -> ContinueScreen(
                    shows = shows ?: emptyList(),
                    onOpen = { page ->
                        val located = locate(shows ?: emptyList(), page)
                        if (located == null) {
                            screen = Screen.Library
                        } else {
                            val (show, season, episode) = located
                            screen = Screen.Watch(
                                show,
                                season,
                                episode,
                                Downloads.file(context, show.title, season.season, episode)
                                    .takeIf { it.exists() },
                            )
                        }
                    },
                )
                Screen.Downloads -> DownloadsScreen { file ->
                    screen = Progress.parseDownloaded(shows ?: emptyList(), file)?.let {
                        Screen.Watch(it.first, it.second, it.third, file)
                    } ?: Screen.Library
                }
                Screen.Settings -> SettingsScreen(
                    settings = settings,
                    onSave = { updated ->
                        Progress.saveSettings(context, updated)
                        settings = updated
                    },
                    onSync = {
                        scope.launch {
                            note = Progress.push(context).fold({ it }, { "push failed: ${it.message}" })
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun LibraryScreen(
    shows: List<Show>?,
    failure: String?,
    note: String?,
    onShow: (Show) -> Unit,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    val imageLoader = remember {
        ImageLoader.Builder(context)
            .crossfade(false)
            .respectCacheHeaders(false)
            .build()
    }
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
        else -> Column(Modifier.fillMaxSize()) {
            if (note != null) {
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(140.dp),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(shows, key = { it.title }) { show ->
                    Column(Modifier.clickable { onShow(show) }) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(show.poster)
                                // Decoded at the size it is drawn instead of the
                                // file's own; posters are stored larger than the grid
                                // ever shows them.
                                .size(360, 540)
                                .crossfade(false)
                                .build(),
                            contentDescription = show.title,
                            imageLoader = imageLoader,
                            modifier = Modifier.fillMaxWidth().height(200.dp),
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
            val downloaded = done[episode.episode]
                ?: Downloads.file(context, show.title, season.season, episode).exists()
            val running = progress[episode.episode]
            val seen = Progress.secondsFor(context, episode.page)

            Row(
                Modifier.fillMaxWidth().clickable { onWatch(episode) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("E${episode.episode}", Modifier.width(56.dp), style = MaterialTheme.typography.titleSmall)
                Column(Modifier.weight(1f)) {
                    Text(
                        if (downloaded) "Downloaded" else if (seen != null && seen > 5) "Resume from ${clockOf(seen)}" else "Stream",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (running != null) {
                        Box(Modifier.fillMaxWidth().height(4.dp).padding(top = 6.dp)) {
                            Box(Modifier.fillMaxWidth(running.coerceIn(0f, 1f)).height(4.dp).background(Color(0xFF2F80ED)))
                        }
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
private fun WatchScreen(
    show: Show,
    season: Season,
    episode: Episode,
    local: File?,
    onSaved: (Float, Float) -> Unit,
    onPrev: (() -> Unit)?,
    onNext: (() -> Unit)?,
    onBack: () -> Unit,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    var problem by remember { mutableStateOf<String?>(null) }
    var position by remember { mutableStateOf(0f) }
    var total by remember { mutableStateOf(0f) }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setHandleAudioBecomingNoisy(true)
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    problem = describe(error)
                    Log.e("Series", "playback failed", error)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying) {
                        onSaved(currentPosition / 1000f, duration.coerceAtLeast(0L) / 1000f)
                    }
                }
            })
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onSaved(player.currentPosition / 1000f, player.duration.coerceAtLeast(0L) / 1000f)
            onFinished()
            player.release()
        }
    }

    LaunchedEffect(player) {
        val saved = Progress.secondsFor(context, episode.page) ?: 0f
        val uri = local?.let { Uri.fromFile(it) }
            ?: episode.sources.firstOrNull()?.let { Uri.parse(it) }
        if (uri == null) {
            problem = "This episode has no source."
            return@LaunchedEffect
        }

        // Pull the subtitle down first: a VTT that is missing used to be able to
        // take the episode with it, because it is attached to the same item.
        val subtitle = episode.subtitle?.let { fetchSubtitle(context, it, episode.episode) }
        val configuration = subtitle?.let {
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(it))
                .setMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        }
        val item = MediaItem.Builder().setUri(uri).apply {
            if (configuration != null) setSubtitleConfigurations(listOf(configuration))
        }.build()

        player.setMediaItem(item, (saved * 1000).toLong())
        player.prepare()
        player.playWhenReady = true
    }

    LaunchedEffect(player) {
        while (true) {
            delay(1000)
            position = player.currentPosition / 1000f
            total = player.duration.coerceAtLeast(0L) / 1000f
        }
    }

    LaunchedEffect(player) {
        while (true) {
            delay(10000)
            if (player.isPlaying) {
                onSaved(player.currentPosition / 1000f, player.duration.coerceAtLeast(0L) / 1000f)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { viewContext ->
                    PlayerView(viewContext).apply {
                        this.player = player
                        useController = true
                        setShowSubtitleButton(true)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (problem != null) {
                Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("This episode won't play", style = MaterialTheme.typography.titleMedium)
                    Text(
                        problem ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = {
                            problem = null
                            player.prepare()
                            player.playWhenReady = true
                        }) { Text("Try again") }
                        Button(onClick = {
                            runCatching { openExternally(context, local, episode) }
                                .onFailure { problem = it.message }
                        }) { Text("Play in VLC") }
                        TextButton(onClick = onBack) { Text("Back") }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { onPrev?.invoke() }, enabled = onPrev != null) { Text("Prev") }
            TextButton(onClick = { onNext?.invoke() }, enabled = onNext != null) { Text("Next") }
            TextButton(onClick = {
                problem = null
                val at = player.currentPosition
                player.seekTo(at)
                player.prepare()
                player.playWhenReady = true
            }) { Text("Refresh") }
            Text(
                clockOf(position) + " / " + clockOf(total),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onBack() }) { Text("Episodes") }
        }
    }
}

@Composable
private fun ContinueScreen(shows: List<Show>, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val entries = remember { Progress.entries(context) }
    if (entries.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("No saved progress yet") }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(entries, key = { it.page }) { entry ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(entry.page) }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(entry.page, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "at ${clockOf(entry.seconds)}" +
                            if (shows.isNotEmpty() && locate(shows, entry.page) == null) " · not in this library" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = { onOpen(entry.page) }) { Text("Resume") }
            }
            Divider()
        }
    }
}

private fun locate(shows: List<Show>, page: String): Triple<Show, Season, Episode>? {
    for (show in shows) {
        for (season in show.seasons) {
            for (episode in season.episodes) {
                if (episode.page == page) return Triple(show, season, episode)
            }
        }
    }
    return null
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
            Divider()
        }
    }
}

@Composable
private fun SettingsScreen(
    settings: GistSettings,
    onSave: (GistSettings) -> Unit,
    onSync: () -> Unit,
) {
    var username by remember { mutableStateOf(settings.username) }
    var gistId by remember { mutableStateOf(settings.gistId) }
    var token by remember { mutableStateOf(settings.token) }

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(
            "The same gist the website uses. Saved once here and read at every start, so progress follows you between the phone and the browser.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("GitHub username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )
        OutlinedTextField(
            value = gistId,
            onValueChange = { gistId = it },
            label = { Text("Gist id") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("Token") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        )
        Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { onSave(GistSettings(username.trim(), gistId.trim(), token.trim())) }) {
                Text("Save")
            }
            TextButton(onClick = onSync) { Text("Push progress") }
        }
        Text(
            "The token is kept in this app's private storage, not in a shared one. It is still a token that can write to that single gist, so give it only the gist scope.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 24.dp),
        )
    }
}

private fun online(context: Context): Boolean {
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

/** Hand the episode to a player that decodes 10-bit HEVC when this phone cannot. */
private fun openExternally(context: Context, local: File?, episode: Episode) {
    val source = local?.let {
        FileProvider.getUriForFile(context, context.packageName + ".files", it)
    } ?: episode.sources.firstOrNull()?.let { Uri.parse(it) }
        ?: error("this episode has no source")
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(source, "video/mp4")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(intent) }
        .onFailure { error("no player on this phone will open it — VLC is the one that decodes HEVC") }
}

private fun describe(error: PlaybackException): String = buildString {
    append(error.errorCodeName)
    error.message?.let { append(" — ").append(it) }
    var cause = error.cause
    var depth = 0
    while (cause != null && depth < 3) {
        append("\n").append(cause.javaClass.simpleName).append(": ").append(cause.message ?: "")
        cause = cause.cause
        depth += 1
    }
}

/** Pull the VTT to cache once, so a subtitle that 404s cannot kill playback. */
private suspend fun fetchSubtitle(context: Context, url: String, episode: Int): File? =
    withContext(Dispatchers.IO) {
        val target = File(File(context.cacheDir, "subs"), "$episode.vtt")
        target.parentFile?.mkdirs()
        if (target.exists() && target.length() > 0) return@withContext target
        runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            connection.setRequestProperty("User-Agent", "SeriesApp")
            try {
                if (connection.responseCode in 200..299) {
                    val text = connection.inputStream.bufferedReader().use { it.readText() }
                    if (text.isNotBlank()) {
                        target.writeText(text)
                        return@runCatching target
                    }
                }
            } finally {
                connection.disconnect()
            }
            null
        }.getOrNull()
    }

private fun clockOf(seconds: Float): String {
    val total = seconds.toInt().coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}
