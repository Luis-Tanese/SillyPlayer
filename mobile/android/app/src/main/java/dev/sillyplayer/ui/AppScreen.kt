package dev.sillyplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sillyplayer.Graph
import dev.sillyplayer.R
import dev.sillyplayer.data.*
import dev.sillyplayer.media.PlaybackState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class Pickers(
    val folder: (String) -> Unit,
    val files: () -> Unit,
    val image: ((String) -> Unit) -> Unit,
    val backup: () -> Unit,
    val restore: () -> Unit,
    val locate: (String) -> Unit,
    val exportPlaylist: (String, String) -> Unit = { _, _ -> },
    val importPlaylist: () -> Unit = {},
    val importLocale: () -> Unit = {},
)

@Composable
fun AppScreen(g: Graph, pickers: Pickers) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.IO) { g.sync.watchReviews() }
        }
    }
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val engine by g.engine.collectAsStateWithLifecycle()
    val fallback = remember { MutableStateFlow(PlaybackState()) }
    val playback by (engine?.state ?: fallback).collectAsStateWithLifecycle()
    // observe only the active playing track so batch sync updates to other songs never recompose AppScreen
    val activeTrackId = playback.music?.id
    val currentFromDb by
        remember(activeTrackId) {
            if (activeTrackId == null) flowOf(null)
            else g.library.trackById.map { it[activeTrackId] }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(playback.music)
    var page by rememberSaveable { mutableStateOf("Music") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var queue by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<Pair<Track, String>?>(null) }
    val holder = rememberSaveableStateHolder()
    val notice by g.message.collectAsStateWithLifecycle()
    val pairing by g.sync.pendingLink.collectAsStateWithLifecycle()
    val openPlayer by g.openPlayer.collectAsStateWithLifecycle()
    val openedOnline by g.online.opened.collectAsStateWithLifecycle()
    val update by g.updates.state.collectAsStateWithLifecycle()
    var updateBannerDismissed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openPlayer, engine, playback.owner, playback.music, playback.online) {
        if (openPlayer) {
            if (playback.owner == "online" && playback.online != null) {
                g.online.reopenPlayer(playback.online)
                page = "Browse"
                expanded = false
                g.openPlayer.value = false
            } else if (playback.music != null) {
                page = "Music"
                expanded = true
                g.openPlayer.value = false
            } else if (engine != null) {
                page = "Music"
                expanded = false
                g.openPlayer.value = false
            }
        }
    }
    val snackbar = remember { SnackbarHostState() }
    var split by rememberSaveable { mutableFloatStateOf(.5f) }
    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            snackbar.showSnackbar(notice)
            g.message.value = ""
        }
    }
    LaunchedEffect(pairing) {
        if (pairing.isNotBlank()) {
            expanded = false
            page = "Settings"
        }
    }
    BackHandler(expanded || queue || page == "Settings") {
        when {
            queue -> queue = false
            expanded -> expanded = false
            else -> page = "Music"
        }
    }
    val current = currentFromDb ?: playback.music
    val localeRev by g.localeRevision.collectAsStateWithLifecycle()
    val strings = remember(prefs.language, localeRev) { I18nCatalog.load(g.context, prefs.language) }
    SillyTheme(prefs) {
        CompositionLocalProvider(
            LocalCropArtwork provides prefs.cropArtwork,
            LocalStrings provides strings,
        ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= 840.dp
                val splitWidth = with(LocalDensity.current) { maxWidth.toPx() }
                LaunchedEffect(wide) { if (!wide && page == "Split") page = "Music" }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    snackbarHost = { SnackbarHost(snackbar) },
                    topBar = {
                        Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Image(
                                    painterResource(R.drawable.sillyplayer),
                                    "SillyPlayer",
                                    Modifier.size(34.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (expanded) tr("nav.music")
                                    else if (page == "Settings") tr("nav.settings") else "SillyPlayer",
                                    Modifier.weight(1f),
                                    fontSize = 17.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (wide)
                                    TextButton({
                                        expanded = false
                                        page = "Split"
                                    }) {
                                        Text(
                                            tr("nav.split"),
                                            color =
                                                if (page == "Split") MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                if (page != "Settings" || expanded) {
                                    IconAction("settings", tr("nav.settings")) {
                                        expanded = false
                                        page = "Settings"
                                    }
                                }
                            }
                            if (update.updateAvailable && prefs.updateNotifications && !updateBannerDismissed && !expanded) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                                        .padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        tr("update.available", "version" to update.latestVersion),
                                        Modifier.weight(1f),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Action(tr("update.viewRelease"), "external-link") { g.updates.openReleasePage() }
                                    IconAction("x", tr("common.dismiss")) { updateBannerDismissed = true }
                                }
                            }
                        }
                    },
                    bottomBar = {
                        Column {
                            if (!expanded)
                                CompactPlayer(
                                    g,
                                    playback,
                                    current,
                                    showOnline =
                                        playback.owner == "online" &&
                                            playback.online != null &&
                                            !(page in listOf("Browse", "Split") && openedOnline != null),
                                    onExpand = {
                                        page = "Music"
                                        expanded = true
                                    },
                                    onOpenOnline = {
                                        g.online.reopenPlayer(playback.online)
                                        page = "Browse"
                                        expanded = false
                                    },
                                    onQueue = { queue = true },
                                )
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .navigationBarsPadding()
                            ) {
                                for ((name, labelKey, icon) in
                                    listOf(
                                        Triple("Music", "nav.music", "music-2"),
                                        Triple("Browse", "nav.browse", "search"),
                                        Triple("Downloads", "nav.downloads", "download"),
                                        Triple("Me!", "nav.me", "heart"),
                                    )) {
                                    Column(
                                        Modifier.weight(1f)
                                            .clickable {
                                                page = name
                                                expanded = false
                                            }
                                            .padding(top = 7.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Glyph(icon, modifier = Modifier.size(20.dp))
                                        Text(
                                            tr(labelKey),
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color =
                                                if (page == name) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(5.dp))
                                        Box(
                                            Modifier.fillMaxWidth(.5f)
                                                .height(2.dp)
                                                .background(
                                                    if (page == name)
                                                        MaterialTheme.colorScheme.primary
                                                    else
                                                        androidx.compose.ui.graphics.Color
                                                            .Transparent
                                                )
                                        )
                                    }
                                }
                            }
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        if (expanded)
                            ExpandedPlayer(
                                g,
                                playback,
                                current,
                                onBack = { expanded = false },
                                onQueue = { queue = true },
                                onAction = { t, a -> action = t to a },
                            )
                        else
                            holder.SaveableStateProvider(page) {
                                when (page) {
                                    "Music" ->
                                        MusicScreen(
                                            g,
                                            pickers,
                                            onExpand = { expanded = true },
                                            onAction = { t, a -> action = t to a },
                                        )
                                    "Browse" -> BrowseScreen(g, pickers)
                                    "Downloads" -> DownloadsScreen(g)
                                    "Me!" ->
                                        StatisticsScreen(
                                            g,
                                            onPlay = { t, list ->
                                                engine?.playTrack(t, list, "Most Played")
                                            },
                                        )
                                    "Settings" -> SettingsScreen(g, pickers)
                                    "Split" ->
                                        Row(Modifier.fillMaxSize()) {
                                            Box(Modifier.weight(split)) {
                                                MusicScreen(
                                                    g,
                                                    pickers,
                                                    onExpand = {
                                                        page = "Music"
                                                        expanded = true
                                                    },
                                                    onAction = { t, a -> action = t to a },
                                                )
                                            }
                                            Box(
                                                Modifier.fillMaxHeight()
                                                    .width(8.dp)
                                                    .background(
                                                        MaterialTheme.colorScheme.outlineVariant
                                                    )
                                                    .pointerInput(splitWidth) {
                                                        detectHorizontalDragGestures {
                                                            change,
                                                            amount ->
                                                            change.consume()
                                                            split =
                                                                (split +
                                                                        amount /
                                                                            splitWidth
                                                                                .coerceAtLeast(1f))
                                                                    .coerceIn(.3f, .7f)
                                                        }
                                                    }
                                            )
                                            Box(Modifier.weight(1 - split)) {
                                                BrowseScreen(g, pickers)
                                            }
                                        }
                                }
                            }
                    }
                }
                SyncReviewPrompt(g)
                BackupRestorePrompt(g)
                if (queue) QueuePanel(g, playback) { queue = false }
                action?.let { (track, name) ->
                    val liveTrack by
                        remember(track.id) {
                            g.library.trackById.map { it[track.id] }.distinctUntilChanged()
                        }.collectAsStateWithLifecycle(track)
                    SongActionDialog(
                        g,
                        pickers,
                        liveTrack ?: track,
                        name,
                    ) {
                        action = null
                    }
                }
            }
        }
        }
    }
}
