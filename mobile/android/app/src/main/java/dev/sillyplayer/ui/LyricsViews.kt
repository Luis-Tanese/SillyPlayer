package dev.sillyplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private enum class LyricsAction { Search, Edit, Clear }

@Composable
internal fun LyricsPanel(g: Graph, track: Track?, modifier: Modifier) {
    val state by g.lyrics.state.collectAsStateWithLifecycle()
    if (track == null || state.trackId != track.id) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Hint(tr(if (track == null) "player.chooseSong" else "player.lyrics.loading"))
        }
        return
    }
    key(track.id) {
        var menu by remember { mutableStateOf(false) }
        var action by remember { mutableStateOf<LyricsAction?>(null) }
        val source = when (state.source) {
            "lrclib" -> "LRCLIB"
            "sidecar" -> tr("player.lyrics.source.local")
            "manual" -> tr("player.lyrics.source.manual")
            "embedded" -> tr("player.lyrics.source.embedded")
            else -> ""
        }
        Column(modifier) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val kind = tr(if (state.synced) "player.lyrics.synced" else "player.lyrics.plain")
                Text(
                    if (state.hasLyrics) listOf(kind, source).filter { it.isNotBlank() }.joinToString(" · ")
                    else tr("player.lyrics.title"),
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box {
                    IconAction("ellipsis", tr("player.lyrics.title") + " · " + tr("player.options")) { menu = true }
                    DropdownMenu(menu, { menu = false }) {
                        ActionMenuItem("player.lyrics.search") {
                            menu = false
                            action = LyricsAction.Search
                        }
                        ActionMenuItem("player.lyrics.edit") {
                            menu = false
                            action = LyricsAction.Edit
                        }
                        ActionMenuItem("player.lyrics.refresh") {
                            menu = false
                            g.lyrics.refresh()
                        }
                        DropdownMenuItem(
                            text = { Text(tr("player.lyrics.suppressAuto")) },
                            leadingIcon = { Glyph("link-2-off", modifier = Modifier.size(20.dp)) },
                            trailingIcon = { Checkbox(state.suppressed, null) },
                            onClick = {
                                menu = false
                                g.lyrics.setSuppressed(!state.suppressed)
                            },
                        )
                        if (state.hasLyrics) ActionMenuItem("player.lyrics.clear") {
                            menu = false
                            action = LyricsAction.Clear
                        }
                    }
                }
            }
            when {
                state.loading -> Progress(tr("player.lyrics.loading"))
                state.error.isNotBlank() -> Text(state.error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                state.status.isNotBlank() && state.status != "No lyrics found" -> Hint(state.status)
            }
            if (state.hasLyrics) {
                key(state.rawText) { LyricsLines(g, state, Modifier.weight(1f)) }
            } else if (!state.loading) {
                Column(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (state.error.isBlank()) Hint(tr("player.lyrics.notFound"))
                    Row {
                        Action(tr("common.search"), "search") { action = LyricsAction.Search }
                        Action(tr("player.lyrics.edit"), "file-text") { action = LyricsAction.Edit }
                    }
                }
            }
        }
        when (action) {
            LyricsAction.Search -> LyricsSearch(g, track, state) { action = null }
            LyricsAction.Edit -> LyricsEditor(g, state.rawText) { action = null }
            LyricsAction.Clear -> Confirmation(
                title = tr("player.lyrics.clear"),
                text = tr("player.lyrics.confirmClear"),
                confirm = tr("player.lyrics.clear"),
                danger = true,
                onDismiss = { action = null },
            ) { g.lyrics.clearLyrics(state.suppressed) }
            null -> Unit
        }
    }
}

@Composable
private fun LyricsLines(g: Graph, state: LyricsUiState, modifier: Modifier) {
    val engine by g.engine.collectAsStateWithLifecycle()
    val position = PlaybackPosition(g, false)
    val offset = state.offsetMs + state.tagOffsetMs
    val active by remember(state.lines, state.synced, position, offset) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (!state.synced) -1
            else LyricsParser.findActiveLine(state.lines, state.synced, position.value, offset)
        }
    }
    val list = rememberLazyListState()
    val dragging by list.interactionSource.collectIsDraggedAsState()
    var manual by remember { mutableStateOf(false) }
    LaunchedEffect(dragging, manual) {
        if (dragging) manual = true
        else if (manual) {
            snapshotFlow { list.isScrollInProgress }.first { !it }
            delay(5500)
            manual = false
        }
    }
    Column(modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val center = constraints.maxHeight / 2
            val density = LocalDensity.current
            val rowHeight = with(density) { (48.dp * density.fontScale.coerceAtLeast(1f)).roundToPx() }
            LaunchedEffect(active, manual, center) {
                if (state.synced && !manual && !dragging) {
                    val index = active.coerceAtLeast(0)
                    val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                    list.animateScrollToItem(index, (row?.size ?: rowHeight) / 2 - center)
                }
            }
            LazyColumn(Modifier.fillMaxSize(), state = list) {
                itemsIndexed(state.lines) { index, line ->
                    val current = index == active
                    val seek = if (!state.synced) Modifier else Modifier.clickable {
                        engine?.seek((line.timeMs.toLong() + offset).coerceAtLeast(0L))
                        manual = false
                    }
                    Row(
                        Modifier.fillMaxWidth().then(seek).heightIn(min = if (state.synced) 48.dp else 32.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            line.text.ifBlank { if (state.synced) "♪" else "" },
                            modifier = Modifier.weight(1f).padding(vertical = 5.dp),
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                            fontSize = if (current) 21.sp else 19.sp,
                            lineHeight = 27.sp,
                            color = when {
                                current -> MaterialTheme.colorScheme.primary
                                state.synced -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (state.synced) {
                            IconAction("clock", tr("player.lyrics.lineNow"), tint = MaterialTheme.colorScheme.onSurfaceVariant) {
                                g.lyrics.calibrateLineNow(index, position.value)
                                manual = false
                            }
                        }
                    }
                }
            }
            if (manual && active >= 0) {
                FilledTonalButton({ manual = false }, Modifier.align(Alignment.BottomCenter)) {
                    Text(tr("player.lyrics.jump"))
                }
            }
        }
        if (state.synced) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Action("−250 ms") { g.lyrics.nudgeOffset(-250) }
                val value = (if (state.offsetMs > 0) "+" else "") + state.offsetMs + " ms"
                val label = tr("player.lyrics.offset")
                Text(value, Modifier.semantics { contentDescription = "$label $value" }, fontSize = 13.sp)
                Action("+250 ms") { g.lyrics.nudgeOffset(250) }
                IconAction("rotate-ccw", tr("player.lyrics.resetOffset"), state.offsetMs != 0) {
                    g.lyrics.setOffsetMs(0)
                }
            }
        }
    }
}

@Composable
private fun LyricsSearch(g: Graph, track: Track, state: LyricsUiState, close: () -> Unit) {
    var query by remember { mutableStateOf(track.title) }
    var artist by remember { mutableStateOf(track.artist) }
    DisposableEffect(g) { onDispose { g.lyrics.clearSearch() } }
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        if (state.searching || query.isBlank()) return
        keyboard?.hide()
        g.lyrics.searchOnline(query, artist)
    }
    AppModalDialog(
        onDismissRequest = close,
        title = tr("player.lyrics.search") + " · LRCLIB",
        actions = {
            ModalTonalButton(tr("common.close"), onClick = close)
            ModalPrimaryButton(tr("common.search"), "search", enabled = !state.searching && query.isNotBlank()) { submit() }
        },
    ) {
        Input(query, { query = it }, tr("common.title"), onSubmit = { submit() })
        Input(artist, { artist = it }, tr("common.artist"), onSubmit = { submit() })
        if (state.searching) Progress(tr("player.lyrics.loading"))
        if (state.searchError.isNotBlank()) Text(state.searchError, color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            itemsIndexed(state.searchResults) { index, match ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        g.lyrics.pickSearchResult(index)
                        close()
                    }.libraryRowPadding(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(match.trackName, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val detail = listOf(match.artistName, match.albumName).filter { it.isNotBlank() }.joinToString(" · ")
                        Text(detail, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(tr(if (match.synced) "player.lyrics.synced" else "player.lyrics.plain"), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Text(time((match.duration * 1000).toLong()), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricsEditor(g: Graph, raw: String, close: () -> Unit) {
    var draft by remember { mutableStateOf(raw) }
    AppModalDialog(
        onDismissRequest = close,
        title = tr("player.lyrics.edit"),
        actions = {
            ModalTonalButton(tr("common.cancel"), onClick = close)
            ModalPrimaryButton(tr("player.lyrics.save"), enabled = draft.isNotBlank()) {
                g.lyrics.saveManualLyrics(draft)
                close()
            }
        },
    ) {
        OutlinedTextField(
            draft,
            { draft = it },
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            placeholder = { Text(tr("player.lyrics.pastePlaceholder")) },
            minLines = 7,
        )
    }
}
