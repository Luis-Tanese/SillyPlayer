package dev.sillyplayer.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import dev.sillyplayer.media.PlaybackState
import dev.sillyplayer.online.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowseScreen(g: Graph, pickers: Pickers) {
    var provider by rememberSaveable { mutableStateOf("youtube") }
    val states by g.online.searches.collectAsStateWithLifecycle()
    val opened by g.online.opened.collectAsStateWithLifecycle()
    val resolving by g.online.resolving.collectAsStateWithLifecycle()
    val history by g.online.history.collectAsStateWithLifecycle()
    val collection by g.online.collection.collectAsStateWithLifecycle()
    var collectionInput by remember { mutableStateOf(false) }
    var collectionUrl by remember { mutableStateOf("") }
    var downloading by remember { mutableStateOf<Source?>(null) }
    val holder = rememberSaveableStateHolder()
    LaunchedEffect(opened?.provider) { opened?.let { provider = it.provider } }
    Column(Modifier.fillMaxSize()) {
        SectionTabs(
            provider,
            listOf(
                "youtube" to "YouTube",
                "soundcloud" to "SoundCloud",
                "direct" to tr("browse.directLink"),
                "spotify" to tr("online.spotify.title"),
            ),
        ) { provider = it }
        holder.SaveableStateProvider(provider) {
            val state = states[provider] ?: SearchState()
            var query by rememberSaveable { mutableStateOf(state.query) }
            val list = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
            val keyboard = LocalSoftwareKeyboardController.current
            val submitSearch = {
                if (query.isNotBlank()) {
                    if (provider == "spotify") g.online.loadCollection(query.trim())
                    else g.online.search(provider, query.trim())
                    keyboard?.hide()
                }
            }
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SearchBarField(
                        value = query,
                        onChange = { query = it },
                        placeholder =
                            if (provider == "spotify") tr("online.spotify.placeholder")
                            else if (provider == "direct") tr("browse.directPlaceholder")
                            else tr("browse.searchGenericPlaceholder"),
                        modifier = Modifier.weight(1f),
                        trailing = {
                            IconButton(
                                onClick = submitSearch,
                                enabled = query.isNotBlank(),
                                modifier = Modifier.size(34.dp),
                            ) {
                                Glyph(
                                    "arrow-right",
                                    tr("common.search"),
                                    Modifier.size(18.dp),
                                    tint = if (query.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        onSubmit = submitSearch,
                    )
                    if (provider == "direct") HelpButton(tr("browse.directHelpMobile"))
                    if (provider == "youtube") {
                        IconAction("list-music", tr("browse.playlistMix")) { collectionInput = true }
                    }
                }
                if (provider == "spotify") {
                    ModalPrimaryButton(
                        tr("online.spotify.import"),
                        "download",
                        enabled = query.isNotBlank(),
                        modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp),
                        onClick = submitSearch,
                    )
                } else if (opened != null && opened?.provider == provider) {
                    val source = opened!!
                    // collect engine playback state only while the online player view is open
                    val engine by g.engine.collectAsStateWithLifecycle()
                    val playback by
                        (engine?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(PlaybackState()) })
                            .collectAsStateWithLifecycle()
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)
                    ) {
                        Row(Modifier.fillMaxWidth()) {
                            Action(tr("common.back"), "arrow-left") { g.online.dismissPlayerView() }
                            Spacer(Modifier.weight(1f))
                            Action(tr("browse.download"), "download") { downloading = source }
                        }
                        if (
                            playback.owner == "online" &&
                                playback.online?.sourceProvider == "youtube-video" &&
                                playback.online?.sourceUrl == source.url &&
                                engine != null
                        )
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory = { context ->
                                    androidx.media3.ui.PlayerView(context).apply {
                                        useController = false
                                        player = engine?.player
                                    }
                                },
                                update = { it.player = engine?.player },
                                onRelease = { it.player = null },
                                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                            )
                        else
                            Artwork(
                                source.thumbnail,
                                240,
                                Modifier.align(Alignment.CenterHorizontally)
                                    .fillMaxWidth(.85f)
                                    .aspectRatio(1f),
                                youtubeId = source.id.takeIf { source.provider == "youtube" }.orEmpty(),
                            )
                        if (source.provider == "youtube")
                            Row {
                                Action(tr("browse.audio")) { g.online.play(source) }
                                Action(tr("browse.video")) { g.online.play(source, true) }
                            }
                        Spacer(Modifier.height(14.dp))
                        Text(source.title, fontSize = 19.sp)
                        Hint(source.uploader)
                        if (resolving) Progress(tr("browse.loadingAudio"))
                        else {
                            val matching = playback.online?.sourceUrl == source.url
                            val duration =
                                if (matching && playback.owner == "online") playback.duration
                                else (source.duration * 1000).toLong()
                            PlaybackPosition(g, online = true) { currentPosition ->
                                val position = if (matching) currentPosition else 0
                                SeekLine(position, duration, source.url) { engine?.seek(it, false) }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconAction(
                                        "rewind",
                                        tr("player.seekBack15"),
                                        enabled = matching && playback.owner == "online",
                                    ) {
                                        engine?.seekRelative(-dev.sillyplayer.media.ONLINE_SEEK_STEP_MS)
                                    }
                                    IconAction(
                                        if (matching && playback.owner == "online" && playback.playing)
                                            "pause"
                                        else "play",
                                        tr("player.playPause"),
                                    ) {
                                        if (matching) engine?.toggleOnline() else g.online.retryPlayback()
                                    }
                                    IconAction(
                                        "fast-forward",
                                        tr("player.seekForward15"),
                                        enabled = matching && playback.owner == "online",
                                    ) {
                                        engine?.seekRelative(dev.sillyplayer.media.ONLINE_SEEK_STEP_MS)
                                    }
                                    Text(time(position), fontSize = 12.sp)
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        if (duration > 0) time(duration) else tr("common.unknownDuration"),
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                            if (matching && playback.owner == "online" && playback.buffering)
                                Progress(tr("browse.buffering"))
                            if (matching && playback.owner == "online" && playback.error.isNotBlank()) {
                                Hint(playback.error)
                                Action(tr("common.retry"), "rotate-ccw") {
                                    g.online.retryPlayback()
                                }
                            }
                            MasterVolume(g, true)
                        }
                    }
                } else if (state.query.isBlank() && !state.loading) {
                    val providerHistory = remember(history, provider) { history.filter { it.provider == provider } }
                    LazyColumn(state = list, contentPadding = PaddingValues(12.dp)) {
                        if (provider != "direct" && providerHistory.isEmpty())
                            item(contentType = "hint") { Hint(tr("browse.searchEmptyMobile")) }
                        items(providerHistory, key = { it.query }, contentType = { "history" }) {
                            entry ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    query = entry.query
                                    g.online.search(provider, entry.query)
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    entry.query,
                                    Modifier.weight(1f).padding(vertical = 14.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                IconAction("x", tr("browse.removeSearch")) {
                                    g.task { g.dao.deleteSearch(provider, entry.query) }
                                }
                            }
                        }
                        if (providerHistory.isNotEmpty())
                            item(contentType = "action") {
                                Action(tr("browse.clearHistory"), "trash-2") {
                                    g.task { g.dao.clearSearches(provider) }
                                }
                            }
                    }
                } else
                    LazyColumn(
                        state = list,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        if (state.loading) item(contentType = "progress") { Progress(tr("browse.searchingGeneric")) }
                        if (state.message.isNotBlank()) item(contentType = "hint") { Hint(state.message) }
                        itemsIndexed(state.rows, key = { i, row -> "$i:${row.url}" }, contentType = { _, _ -> "result" }) { _, source ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(enabled = source.playable) { g.online.play(source) }
                                    .padding(vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Artwork(source.thumbnail, 72, youtubeId = source.id.takeIf { source.provider == "youtube" }.orEmpty())
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        source.title,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 14.sp,
                                    )
                                    Text(
                                        source.uploader,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Hint(
                                        if (source.playable && source.duration > 0)
                                            time((source.duration * 1000).toLong())
                                        else source.reason
                                    )
                                }
                                IconAction("download", tr("browse.download"), source.playable) {
                                    downloading = source
                                }
                            }
                        }
                        if (state.more)
                            item {
                                Action(tr("common.loadMore"), enabled = !state.loading) {
                                    g.online.search(provider, state.query, true)
                                }
                            }
                    }
            }
        }
    }
    if (collectionInput)
        AppModalDialog(
            onDismissRequest = { collectionInput = false },
            title = tr("browse.playlist.title"),
            subtitle = tr("browse.playlist.subtitle"),
            icon = "list-music",
            actions = {
                ModalTonalButton(tr("common.cancel")) { collectionInput = false }
                ModalPrimaryButton(tr("common.load"), icon = "arrow-right", enabled = collectionUrl.isNotBlank()) {
                    g.online.loadCollection(collectionUrl)
                    collectionInput = false
                }
            },
        ) {
            Input(collectionUrl, { collectionUrl = it }, tr("browse.playlist.urlPlaceholder"))
        }
    if (collection != null) CollectionDownloadDialog(g, pickers)
    downloading?.let { source -> DownloadDialog(g, pickers, source) { downloading = null } }
}

@Composable
fun DownloadDialog(g: Graph, pickers: Pickers, source: Source, onDismiss: () -> Unit) {
    var kind by remember { mutableStateOf("Original") }
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val jobs by g.online.jobs.collectAsStateWithLifecycle()
    var duplicate by remember { mutableStateOf<DownloadJob?>(null) }
    var info by remember(source.url) { mutableStateOf<Stream?>(null) }
    LaunchedEffect(source.url) {
        try {
            info = g.online.resolve(source)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // format information is optional here, the worker reports download errors
        }
    }
    val originalAudioLabel = tr("browse.format.original")
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("browse.download"),
        subtitle = source.title,
        icon = "download",
        actions = {
            ModalTonalButton(tr("common.cancel"), onClick = onDismiss)
            ModalPrimaryButton(tr("browse.download"), icon = "download", enabled = prefs.musicDir.isNotBlank()) {
                val existing =
                    jobs.firstOrNull {
                        it.url == source.url && it.kind == kind && it.state == "Completed"
                    }
                if (existing != null) duplicate = existing
                else {
                    g.task { g.online.enqueue(source, kind) }
                    onDismiss()
                }
            }
        },
    ) {
        ModalSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("browse.format"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                PickMenu(
                    kind,
                    if (source.provider == "direct") listOf("Original")
                    else listOf("Original", "MP3"),
                    label = { if (it == "Original") originalAudioLabel else it },
                ) {
                    kind = it
                }
            }
            Text(
                info?.let {
                    tr(
                        "browse.format.source",
                        "quality" to ((if (it.bitrate > 0) "${it.bitrate} kbps · " else "") + it.suffix.uppercase()),
                    )
                } ?: if (kind == "MP3") tr("browse.format.mp3Desc") else tr("browse.format.originalDesc"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ModalOptionRow(
            title = tr("browse.downloadFolder"),
            subtitle = prefs.musicDir.ifBlank { tr("browse.downloadFolderTap") },
            icon = "folder",
            selected = prefs.musicDir.isNotBlank(),
        ) {
            pickers.folder("destination")
        }
    }
    duplicate?.let { job ->
        AppModalDialog(
            onDismissRequest = { duplicate = null },
            title = tr("browse.duplicate.title"),
            subtitle = source.title,
            icon = "download",
            actions = {
                ModalTonalButton(tr("common.skip")) {
                    duplicate = null
                    onDismiss()
                }
                ModalTonalButton(tr("common.open"), icon = "external-link") {
                    openFile(g, job.output)
                    duplicate = null
                    onDismiss()
                }
                ModalPrimaryButton(tr("browse.duplicate.again"), icon = "download") {
                    g.task { g.online.enqueue(source, kind, true) }
                    duplicate = null
                    onDismiss()
                }
            },
        ) {
            Text(
                tr("browse.duplicate.desc"),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CollectionDownloadDialog(g: Graph, pickers: Pickers) {
    val collection by g.online.collection.collectAsStateWithLifecycle()
    val c = collection ?: return
    val spotify = remember(c.url) { provider(c.url) == "spotify" }
    var replacing by remember(c.url) { mutableStateOf<Int?>(null) }
    var kind by remember { mutableStateOf("Original") }
    var create by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var again by remember { mutableStateOf(false) }
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    LaunchedEffect(c.title) { if (name.isBlank()) name = c.title }
    val all = remember(c.rows) { c.rows.indices.filter { c.rows[it].playable }.toSet() }
    val originalAudioLabel = tr("browse.format.original")
    AppModalSheet(onDismissRequest = { g.online.dismissCollection() }) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (spotify && c.rows.isNotEmpty()) Artwork(c.rows.first().thumbnail, 40)
                Column(Modifier.weight(1f)) {
                    Text(
                        c.title.ifBlank { tr(if (spotify) "online.spotify.import" else "browse.playlist.title") },
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        tr("browse.playlist.counts", "selected" to c.selected.size, "loaded" to c.rows.size),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ToolPillButton(
                    if (all.isNotEmpty() && c.selected == all) tr("common.deselectAll") else tr("common.selectAll"),
                    "list-checks",
                    enabled = all.isNotEmpty(),
                ) {
                    g.online.selectAll()
                }
            }
            if (c.message.isNotBlank()) Hint(c.message)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(c.rows, key = { i, s -> "$i:${s.id}" }) { i, source ->
                    val checked = i in c.selected
                    Surface(
                        onClick = { if (source.playable) g.online.select(i) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.11f) else androidx.compose.ui.graphics.Color.Transparent,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().libraryRowPadding(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, { g.online.select(i) }, enabled = source.playable)
                            Artwork(source.thumbnail, 40, youtubeId = if (spotify) "" else source.id)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${i+1}. ${source.title}",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    source.reason.ifBlank { source.uploader },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (source.duration > 0) Text(time((source.duration * 1000).toLong()), fontSize = 12.sp)
                            if (spotify) {
                                IconAction(
                                    "pencil",
                                    tr("online.spotify.replaceSource"),
                                    enabled = source.playable,
                                    tint = if (source.overrideUrl.isBlank()) LocalContentColor.current else MaterialTheme.colorScheme.primary,
                                ) { replacing = i }
                            }
                        }
                    }
                }
                item {
                    if (c.loading) Progress(tr("browse.loadingPlaylist"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (c.more)
                            ModalTonalButton(tr("common.loadMore"), "plus", enabled = !c.loading) {
                                g.online.loadCollection(c.url, true)
                            }
                        if (c.loading)
                            ModalTonalButton(tr("browse.playlist.cancelLoading"), "x") {
                                g.online.cancelCollectionLoading()
                            }
                    }
                }
            }
            ModalSectionCard(Modifier.heightIn(max = 290.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PickMenu(kind, listOf("Original", "MP3"), label = { if (it == "Original") originalAudioLabel else it }) { kind = it }
                    Text(tr("browse.format.bestSource"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    ToolPillButton(tr("browse.folder"), "folder") { pickers.folder("destination") }
                }
                if (kind != "Video") Choice(tr("browse.playlist.createLocal"), create, tr("browse.playlist.createHint")) { create = it }
                if (create) Input(name, { name = it }, tr("browse.playlist.namePlaceholder"))
                Choice(tr("browse.playlist.downloadCompletedAgain"), again) { again = it }
                ModalPrimaryButton(
                    label = if (create) tr("browse.playlist.downloadAndCreate") else tr("browse.playlist.downloadSelected", "count" to c.selected.size),
                    icon = "download",
                    enabled =
                        !c.loading &&
                            c.selected.isNotEmpty() &&
                            prefs.musicDir.isNotBlank() &&
                            (!create || name.isNotBlank()),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    g.task {
                        g.online.enqueueCollection(
                            kind,
                            if (create && kind != "Video") name else null,
                            again,
                        )
                    }
                }
            }
            if (prefs.musicDir.isBlank()) Hint(tr("browse.chooseFolderFirst"))
            Spacer(Modifier.height(8.dp))
        }
    }
    replacing?.let { index ->
        val row = c.rows.getOrNull(index) ?: return@let
        var url by remember(index) { mutableStateOf(row.overrideUrl) }
        AppModalDialog(
            onDismissRequest = { replacing = null },
            title = tr("online.spotify.replaceSource"),
            subtitle = row.title,
            actions = {
                ModalTonalButton(tr("common.cancel")) { replacing = null }
                ModalPrimaryButton(
                    tr("common.save"),
                    enabled = url.isBlank() || provider(url) in listOf("youtube", "soundcloud", "direct"),
                ) {
                    g.online.overrideCollectionUrl(index, url)
                    replacing = null
                }
            },
        ) {
            Hint(tr("online.spotify.sourceHint"))
            Input(url, { url = it }, tr("browse.directPlaceholder"))
        }
    }
}

fun openFile(g: Graph, uri: String) {
    runCatching {
            g.context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(
                        Uri.parse(uri),
                        g.context.contentResolver.getType(Uri.parse(uri)) ?: "audio/*",
                    )
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
            )
        }
        .onFailure { g.message.value = "No application could open this audio file" }
}

@Composable
fun DownloadsScreen(g: Graph) {
    val jobs by g.online.jobs.collectAsStateWithLifecycle()
    var detailJob by remember { mutableStateOf<DownloadJob?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("nav.downloads"), Modifier.weight(1f), fontSize = 20.sp)
            Action(tr("downloads.clearFailed"), "trash-2") { g.task { g.online.clearHistory(true) } }
            Action(tr("downloads.clearDone")) { g.task { g.online.clearHistory(false) } }
        }
        val list = rememberLazyListState()
        val firstId = jobs.firstOrNull()?.id
        val following = remember(firstId) { !list.canScrollBackward && !list.isScrollInProgress }
        LaunchedEffect(firstId) {
            if (firstId != null && following) list.scrollToItem(0)
        }
        LazyColumn(state = list) {
            itemsIndexed(jobs, key = { _, j -> j.id }) { i, job ->
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    if (i == 0 || jobs[i - 1].state != job.state)
                        Text(
                            when (job.state) {
                                "Active" -> tr("downloads.state.active")
                                "Resolving" -> tr("downloads.state.resolving")
                                "Post-processing" -> tr("downloads.state.postProcessing")
                                "Queued" -> tr("downloads.state.queued")
                                "Paused" -> tr("downloads.state.paused")
                                "Interrupted" -> tr("downloads.state.interrupted")
                                "Failed" -> tr("downloads.state.failed")
                                "Completed" -> tr("downloads.state.completed")
                                "Cancelled" -> tr("downloads.state.canceled")
                                else -> job.state
                            },
                            Modifier.padding(bottom = 7.dp),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    Text(
                        job.title,
                        fontSize = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Hint(job.kind + " · " + job.destination)
                    if (job.state == "Completed") {
                        val remaining = remember(job.activityAt) {
                            (job.activityAt + 3000 - System.currentTimeMillis()).coerceIn(0L, 3000L)
                        }
                        if (remaining > 0) {
                            var recent by remember(job.activityAt) { mutableStateOf(true) }
                            LaunchedEffect(job.activityAt) {
                                kotlinx.coroutines.delay(remaining)
                                recent = false
                            }
                            if (recent) Progress("", 1f)
                        }
                    } else if (job.state in listOf("Active", "Resolving", "Post-processing"))
                        Progress(job.stage, if (job.progress > 0) job.progress / 100 else -1f)
                    if (job.error.isNotBlank())
                        Text(
                            job.error,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    Row {
                        when (job.state) {
                            "Queued",
                            "Resolving",
                            "Active",
                            "Post-processing" -> {
                                Action(tr("downloads.pause"), "pause") { g.task { g.online.stop(job.id, true) } }
                                Action(tr("common.cancel"), "x") { g.task { g.online.stop(job.id, false) } }
                            }
                            "Paused",
                            "Interrupted",
                            "Failed" -> {
                                val paused = job.state == "Paused"
                                Action(if (paused) tr("downloads.resume") else tr("common.retry"), if (paused) "play" else "rotate-ccw") {
                                    g.task { g.online.retry(job.id) }
                                }
                            }
                            "Completed" ->
                                Action(tr("common.open"), "external-link") { openFile(g, job.output) }
                        }
                        if (job.error.isNotBlank())
                            Action(tr("common.details"), "info") { detailJob = job }
                        if (
                            job.state !in listOf("Queued", "Resolving", "Active", "Post-processing")
                        )
                            Action(tr("downloads.remove"), "trash-2") { g.task { g.online.remove(job.id) } }
                    }
                }
            }
            if (jobs.isEmpty()) item { Hint(tr("downloads.empty")) }
        }
    }
    detailJob?.let { job ->
        AppModalDialog(
            onDismissRequest = { detailJob = null },
            title = tr("downloads.detailsTitle"),
            subtitle = job.title,
            actions = { ModalTonalButton(tr("common.close")) { detailJob = null } },
        ) {
            Text(job.error, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
