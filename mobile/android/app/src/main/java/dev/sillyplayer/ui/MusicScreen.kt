package dev.sillyplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import kotlin.math.hypot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged

private const val LibraryCoverSize = 40

internal fun Modifier.libraryRowPadding() =
    heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)

private data class SongRow(val key: String, val track: Track, val member: Member? = null)
private data class GroupRow(
    val id: String,
    val title: String,
    val count: Int,
    val cover: String,
    val totalDuration: Double = 0.0,
    val latestAdded: Long = 0L,
    val sortOrder: Int = 0,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun MusicScreen(
    g: Graph,
    pickers: Pickers,
    onExpand: () -> Unit,
    onAction: (Track, String) -> Unit,
) {
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val tracks by g.library.tracks.collectAsStateWithLifecycle()
    val collections by g.library.collections.collectAsStateWithLifecycle()
    val members by g.library.members.collectAsStateWithLifecycle()
    val roots by g.library.roots.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf("Songs") }
    var collectionId by rememberSaveable { mutableStateOf("") }
    var collectionName by rememberSaveable { mutableStateOf("") }
    var folderPath by rememberSaveable { mutableStateOf("") }
    val pinnedPlaylists = remember(prefs.pinnedPlaylists) { prefs.pinnedPlaylists.toSet() }
    val pinnedArtists = remember(prefs.pinnedArtists) { prefs.pinnedArtists.toSet() }
    fun togglePinPlaylist(id: String) {
        g.task {
            g.prefs.update { p ->
                p.copy(pinnedPlaylists = if (id in p.pinnedPlaylists) p.pinnedPlaylists - id else p.pinnedPlaylists + id)
            }
        }
    }
    fun togglePinArtist(id: String) {
        g.task {
            g.prefs.update { p ->
                p.copy(pinnedArtists = if (id in p.pinnedArtists) p.pinnedArtists - id else p.pinnedArtists + id)
            }
        }
    }
    val needsLikes = collectionId == "liked" || (collectionId.isBlank() && tab == "Playlists")
    val likesSource = remember(needsLikes) { if(needsLikes) g.library.likes else flowOf(emptySet<String>()) }
    val likes by likesSource.collectAsStateWithLifecycle(emptySet())
    val needsRecent = collectionId == "recent" || (collectionId.isBlank() && tab == "Playlists")
    val recentSource = remember(needsRecent) { if(needsRecent) g.dao.observeRecentTrackIds().distinctUntilChanged() else flowOf(emptyList<String>()) }
    val recent by recentSource.collectAsStateWithLifecycle(emptyList())
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf("Recently Added") }
    var sortAsc by rememberSaveable { mutableStateOf(false) }
    var playlistSort by rememberSaveable { mutableStateOf("Playlist Order") }
    var playlistSortAsc by rememberSaveable { mutableStateOf(true) }
    var artistSort by rememberSaveable { mutableStateOf("Name") }
    var artistSortAsc by rememberSaveable { mutableStateOf(true) }
    var playlistsTabSort by rememberSaveable { mutableStateOf("Default Order") }
    var playlistsTabSortAsc by rememberSaveable { mutableStateOf(true) }
    var albumType by rememberSaveable { mutableStateOf("Generated") }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var moreSelectionMenu by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var rename by remember { mutableStateOf<dev.sillyplayer.data.Collection?>(null) }
    var delete by remember { mutableStateOf<dev.sillyplayer.data.Collection?>(null) }
    var collectionMenu by remember { mutableStateOf<dev.sillyplayer.data.Collection?>(null) }
    var removeDuplicatesTarget by remember { mutableStateOf<Pair<dev.sillyplayer.data.Collection, Int>?>(null) }
    var artistMenu by remember { mutableStateOf<Pair<String, String>?>(null) }
    var addTo by remember { mutableStateOf(false) }
    var showSongPicker by rememberSaveable { mutableStateOf(false) }
    var trash by remember { mutableStateOf(false) }
    var batchEdit by remember { mutableStateOf(false) }
    var batchArtist by remember { mutableStateOf("") }
    var batchAlbum by remember { mutableStateOf("") }
    var batchAlbumArtist by remember { mutableStateOf("") }
    var batchCover by remember { mutableStateOf("") }
    var cleanPreview by remember { mutableStateOf<List<Triple<String, String, String>>?>(null) }
    val scope = rememberCoroutineScope()
    val trackById by g.library.trackById.collectAsStateWithLifecycle()
    val collectionById by g.library.collectionById.collectAsStateWithLifecycle()
    val membersByCollection by g.library.membersByCollection.collectAsStateWithLifecycle()
    fun closeSelection() {
        selected = emptyList()
        selecting = false
    }
    fun open(id: String, title: String) {
        collectionId = id
        collectionName = title
        query = ""
        playlistSort = "Playlist Order"
        playlistSortAsc = true
        closeSelection()
        editing = false
        showSongPicker = false
    }
    BackHandler(selecting || collectionId.isNotEmpty() || (tab == "Folders" && folderPath.isNotEmpty())) {
        when {
            selecting -> closeSelection()
            collectionId.isNotEmpty() -> open("", "")
            tab == "Folders" && folderPath.isNotEmpty() -> {
                folderPath = folderPath.substringBeforeLast('/', "")
                query = ""
            }
        }
    }
    val showingSongs = tab == "Songs" || collectionId.isNotBlank()
    val emptyLibrary = tab == "Songs" && collectionId.isBlank() && tracks.isEmpty() && query.isBlank() && !selecting
    // avoid depending on both tracks and trackById so each sync DB flush triggers one sort instead of two
    val orderedState by produceState<Pair<String, List<SongRow>>>(
        "" to emptyList(), showingSongs, tracks, membersByCollection, likes, recent, collectionId, sort, sortAsc, playlistSort, playlistSortAsc,
    ) {
        if (!showingSongs) {
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            val byId = if (collectionId == "recent" || (collectionId.isNotBlank() && collectionId != "liked")) tracks.associateBy { it.id } else emptyMap()
            val values: List<SongRow> =
                when {
                    collectionId == "liked" ->
                        tracks.filter { it.id in likes }.map { SongRow(it.id, it) }
                    collectionId == "recent" ->
                        recent.mapNotNull { byId[it]?.let { t -> SongRow(t.id, t) } }
                    collectionId.startsWith("artist:") -> {
                        val targetArtist = collectionId.removePrefix("artist:")
                        tracks
                            .filter { track ->
                                splitArtists(track.artist).any {
                                    it.lowercase(Locale.ROOT) == targetArtist
                                }
                            }
                            .map { SongRow(it.id, it) }
                    }
                    collectionId.startsWith("album:") -> {
                        // dont split on | since generated album ids are just album:<name> and real album titles can contain |
                        val targetAlbum = collectionId.removePrefix("album:").trim().lowercase(Locale.ROOT)
                        tracks
                            .filter { it.album.trim().lowercase(Locale.ROOT) == targetAlbum }
                            .map { SongRow(it.id, it) }
                    }
                    collectionId.isNotBlank() ->
                        (membersByCollection[collectionId] ?: emptyList())
                            .mapNotNull { m -> byId[m.track]?.let { SongRow(m.id, it, m) } }
                    else -> tracks.map { SongRow(it.id, it) }
                }
            val ordered =
                if (collectionId.isNotBlank()) {
                    when (playlistSort) {
                        "Recently Added", "Recently added" ->
                            if (playlistSortAsc) values.sortedWith(compareBy<SongRow> { it.track.added }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.added }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                        "Title" ->
                            if (playlistSortAsc) values.sortedBy { it.track.title.lowercase(Locale.ROOT) }
                            else values.sortedByDescending { it.track.title.lowercase(Locale.ROOT) }
                        "Artist" ->
                            if (playlistSortAsc) values.sortedWith(compareBy<SongRow> { it.track.artist.lowercase(Locale.ROOT) }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.artist.lowercase(Locale.ROOT) }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                        "Duration" ->
                            if (playlistSortAsc) values.sortedWith(compareBy<SongRow> { it.track.duration }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.duration }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                        else -> if (playlistSortAsc) values else values.reversed()
                    }
                } else
                    when (sort) {
                        "Title" ->
                            if (sortAsc) values.sortedBy { it.track.title.lowercase(Locale.ROOT) }
                            else values.sortedByDescending { it.track.title.lowercase(Locale.ROOT) }
                        "Artist" ->
                            if (sortAsc) values.sortedWith(compareBy<SongRow> { it.track.artist.lowercase(Locale.ROOT) }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.artist.lowercase(Locale.ROOT) }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                        "Duration" ->
                            if (sortAsc) values.sortedWith(compareBy<SongRow> { it.track.duration }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.duration }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                        else ->
                            if (sortAsc) values.sortedWith(compareBy<SongRow> { it.track.added }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                            else values.sortedWith(compareByDescending<SongRow> { it.track.added }.thenBy { it.track.title.lowercase(Locale.ROOT) })
                    }
            "$collectionId|$sort|$sortAsc|$playlistSort|$playlistSortAsc" to ordered
        }
    }
    val orderedRows = orderedState.second
    val rowsState by produceState(orderedState, showingSongs, orderedState, query) {
        if (!showingSongs) {
            return@produceState
        }
        if (query.isNotBlank()) delay(120)
        value = withContext(Dispatchers.Default) {
            val filtered =
                if (query.isBlank()) orderedState.second
                else orderedState.second.filter {
                    it.track.title.contains(query, true) || it.track.artist.contains(query, true) ||
                        it.track.album.contains(query, true)
                }
            orderedState.first to filtered
        }
    }
    val rows = rowsState.second
    val playbackContext =
        when {
            collectionId.isBlank() -> "Songs"
            collectionId == "liked" || collectionId == "recent" -> "Playlist: $collectionName"
            collectionId.startsWith("artist:") -> "Artist: $collectionName"
            collectionId.startsWith("album:") -> "Album: $collectionName"
            collections.firstOrNull { it.id == collectionId }?.kind == "custom" ->
                "Album: $collectionName"
            else -> "Playlist: $collectionName"
        }
    val selectedKeys = remember(selected) { selected.toHashSet() }
    val chosen = remember(orderedRows, selectedKeys) { if(selectedKeys.isEmpty()) emptyList() else orderedRows.filter { it.key in selectedKeys } }
    val actualIds = remember(chosen) { chosen.map { it.track.id } }
    val all = remember(rows, selectedKeys) { rows.isNotEmpty() && selectedKeys.size >= rows.size && rows.all { it.key in selectedKeys } }
    val latestSelectedKeys by rememberUpdatedState(selectedKeys)
    val toggleRowSelection =
        remember {
            { key: String ->
                selected = if (key in latestSelectedKeys) selected - key else selected + key
            }
        }
    Column(
        Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyUp && it.key == Key.Escape && selecting) {
                closeSelection()
                true
            } else false
        }
    ) {
        if (!emptyLibrary && prefs.musicDir.isBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tr("music.saveFolderHint"), Modifier.weight(1f), fontSize = 12.sp)
                Action(tr("browse.downloadFolderChoose"), "folder") { pickers.folder("destination") }
            }
            PermissionNotice(pickers, compact = true)
        }
        SectionTabs(
            tab,
            listOf(
                "Songs" to tr("music.tab.songs"),
                "Playlists" to tr("music.tab.playlists"),
                "Artists" to tr("music.tab.artists"),
                "Albums" to tr("music.tab.albums"),
                "Folders" to tr("music.tab.folders"),
            ),
        ) {
            tab = it
            if (it == "Folders") folderPath = ""
            open("", "")
        }
        if (collectionId.isNotBlank())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconAction("arrow-left", tr("common.back")) { open("", "") }
                Text(
                    collectionName,
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (collectionId.startsWith("artist:")) {
                    val isPinned = collectionId in pinnedArtists
                    IconAction(
                        if (isPinned) "pin-off" else "pin",
                        if (isPinned) tr("music.unpinArtist") else tr("music.pinArtist"),
                        tint = if (isPinned) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    ) {
                        togglePinArtist(collectionId)
                    }
                }
                if (orderedRows.isNotEmpty() && (collectionId == "liked" || collectionId == "recent")) {
                    IconAction("file-output", tr("music.exportPlaylist")) {
                        pickers.exportPlaylist(collectionId, collectionName)
                    }
                }
                if (collectionById[collectionId]?.kind in listOf("playlist", "custom")) {
                    IconAction("list-plus", tr("music.addSongs")) { showSongPicker = true }
                    IconAction(
                        if (editing) "check" else "arrow-down-up",
                        if (editing) tr("common.done") else tr("music.reorder"),
                    ) {
                        editing = !editing
                        closeSelection()
                    }
                    IconAction("ellipsis", tr("music.playlistOptions")) {
                        collectionMenu = collectionById[collectionId]
                    }
                }
            }
        if (tab == "Albums" && collectionId.isBlank())
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolPillButton(tr("music.albums.generated"), active = albumType == "Generated") { albumType = "Generated" }
                ToolPillButton(tr("music.albums.custom"), active = albumType == "Custom") { albumType = "Custom" }
            }
        if (!emptyLibrary) Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchBarField(
                value = query,
                onChange = { query = it },
                placeholder =
                    when {
                        collectionId.isNotBlank() ->
                            if (collectionId == "liked" || collectionId == "recent" || collections.any { it.id == collectionId }) tr("music.search.playlist")
                            else tr("music.search.collection")
                        showingSongs -> tr("music.search.songs")
                        tab == "Folders" -> if (folderPath.isNotEmpty()) tr("music.search.filterFolder") else tr("music.search.filterFolders")
                        tab == "Playlists" -> tr("music.search.playlists")
                        tab == "Artists" -> tr("music.search.artists")
                        else -> tr("music.search.albums")
                    },
                modifier = Modifier.weight(1f),
            )
            if (!showingSongs && (tab == "Playlists" || tab == "Albums" && albumType == "Custom")) {
                var adding by remember { mutableStateOf(false) }
                fun newCollection() {
                    name = ""
                    create = true
                }
                Box {
                    IconAction("plus", tr(if (tab == "Playlists") "common.add" else "music.newAlbum")) {
                        if (tab == "Playlists") adding = true else newCollection()
                    }
                    DropdownMenu(adding, { adding = false }) {
                        ActionMenuItem("music.newPlaylist") {
                            adding = false
                            newCollection()
                        }
                        ActionMenuItem("music.importPlaylist") {
                            adding = false
                            pickers.importPlaylist()
                        }
                    }
                }
            }
            when {
                showingSongs && !selecting -> {
                    IconAction("list-checks", tr("music.selectSongs"), enabled = rows.isNotEmpty()) { selecting = true }
                    if (collectionId.isBlank()) {
                        SortControl(
                            value = if (sort == "Recently added") "Recently Added" else sort,
                            ascending = sortAsc,
                            options = listOf("Recently Added", "Title", "Artist", "Duration"),
                            onPick = { picked ->
                                if (picked != sort) {
                                    sort = picked
                                    sortAsc = picked == "Title" || picked == "Artist"
                                }
                            },
                            onToggleDirection = { sortAsc = !sortAsc },
                        )
                    } else {
                        val isEditableCollection = collections.any { it.id == collectionId && it.kind in listOf("playlist", "custom") }
                        val defaultLabel = if (isEditableCollection) "Playlist Order" else "Default Order"
                        val currentLabel =
                            when (playlistSort) {
                                "Playlist order", "Playlist Order" -> defaultLabel
                                "Recently added" -> "Recently Added"
                                else -> playlistSort
                            }
                        SortControl(
                            value = currentLabel,
                            ascending = playlistSortAsc,
                            options = listOf(defaultLabel, "Recently Added", "Title", "Artist", "Duration"),
                            onPick = { picked ->
                                val next = if (picked == defaultLabel) "Playlist Order" else picked
                                if (next != playlistSort) {
                                    playlistSort = next
                                    playlistSortAsc = next != "Recently Added"
                                }
                            },
                            onToggleDirection = { playlistSortAsc = !playlistSortAsc },
                        )
                    }
                }
                !showingSongs && tab == "Playlists" -> {
                    SortControl(
                        value =
                            when (playlistsTabSort) {
                                "Default order" -> "Default Order"
                                "Recently updated" -> "Recently Updated"
                                else -> playlistsTabSort
                            },
                        ascending = playlistsTabSortAsc,
                        options = listOf("Default Order", "Name", "Songs", "Duration", "Recently Updated"),
                        onPick = { picked ->
                            if (picked != playlistsTabSort) {
                                playlistsTabSort = picked
                                playlistsTabSortAsc = picked == "Default Order" || picked == "Name"
                            }
                        },
                        onToggleDirection = { playlistsTabSortAsc = !playlistsTabSortAsc },
                    )
                }
                !showingSongs && tab == "Artists" -> {
                    SortControl(
                        value = artistSort,
                        ascending = artistSortAsc,
                        options = listOf("Name", "Songs"),
                        onPick = { picked ->
                            if (picked != artistSort) {
                                artistSort = picked
                                artistSortAsc = picked == "Name"
                            }
                        },
                        onToggleDirection = { artistSortAsc = !artistSortAsc },
                    )
                }
            }
        }
        if (showingSongs) {
            if (selecting) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 2.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconAction("x", tr("music.exitSelection")) { closeSelection() }
                        Text(
                            tr("common.selectedCount", "count" to chosen.size),
                            Modifier.weight(1f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Action(
                            if (all) tr("common.deselectAll") else tr("common.selectAll"),
                            enabled = rows.isNotEmpty(),
                        ) {
                            selected = if (all) emptyList() else rows.map { it.key }
                        }
                        Box {
                            IconAction(
                                "ellipsis",
                                tr("common.actions"),
                                enabled = chosen.isNotEmpty(),
                            ) {
                                moreSelectionMenu = true
                            }
                            DropdownMenu(moreSelectionMenu, { moreSelectionMenu = false }) {
                                ActionMenuItem("music.bulk.playNext") {
                                    moreSelectionMenu = false
                                    g.engine.value?.addQueue(chosen.map { it.track }, true)
                                    g.message.value = "${chosen.size} queued"
                                    closeSelection()
                                }
                                ActionMenuItem("music.bulk.addToQueue") {
                                    moreSelectionMenu = false
                                    g.engine.value?.addQueue(chosen.map { it.track }, false)
                                    g.message.value = "${chosen.size} queued"
                                    closeSelection()
                                }
                                ActionMenuItem("music.bulk.addToPlaylist") {
                                    moreSelectionMenu = false
                                    addTo = true
                                }
                                ActionMenuItem("music.bulk.editTags") {
                                    moreSelectionMenu = false
                                    batchArtist = ""
                                    batchAlbum = ""
                                    batchAlbumArtist = ""
                                    batchCover = ""
                                    batchEdit = true
                                }
                                ActionMenuItem("music.bulk.cleanTitles") {
                                    moreSelectionMenu = false
                                    val preview =
                                        chosen
                                            .distinctBy { it.track.id }
                                            .mapNotNull { row ->
                                                val cleaned = cleanSongTitle(row.track.title)
                                                if (cleaned != row.track.title)
                                                    Triple(row.track.id, row.track.title, cleaned)
                                                else null
                                            }
                                    if (preview.isEmpty()) {
                                        g.message.value = "All selected titles are already clean"
                                    } else {
                                        cleanPreview = preview
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                if (collectionId == "liked" && chosen.isNotEmpty()) {
                                    ActionMenuItem("player.likeRemove") {
                                        moreSelectionMenu = false
                                        val idsToUnlike = chosen.map { it.track.id }.distinct()
                                        g.task {
                                            val removed = g.library.unlikeAll(idsToUnlike)
                                            g.message.value = "Removed $removed from Liked Songs"
                                        }
                                        closeSelection()
                                    }
                                }
                                if (collectionId.isNotBlank() && chosen.any { it.member != null }) {
                                    val removeBulkLabel =
                                        if (collectionById[collectionId]?.kind == "custom") "music.removeFromAlbum"
                                        else "music.removeFromPlaylist"
                                    ActionMenuItem(removeBulkLabel) {
                                        moreSelectionMenu = false
                                        g.task {
                                            chosen
                                                .mapNotNull { it.member }
                                                .forEach { g.library.removeMember(it.id) }
                                        }
                                        closeSelection()
                                    }
                                }
                                ActionMenuItem("music.bulk.moveToTrash") {
                                    moreSelectionMenu = false
                                    trash = true
                                }
                            }
                        }
                    }
                }
            }
            val canDragReorder = editing && query.isBlank() && (playlistSort == "Playlist Order" || playlistSort == "Playlist order") && playlistSortAsc && collectionId.isNotBlank() && collections.any { it.id == collectionId }
            // fresh list state per sort key keeps the view at the top instead of following item 0 to the bottom
            val songListState = rememberSaveable(tab, collectionId, rowsState.first, saver = LazyListState.Saver) { LazyListState() }
            // keep a single MutableState per reorderState so drag callbacks never mutate a stale closure
            val liveOrderState = remember(songListState, scope, collectionId) { mutableStateOf(rows) }
            val liveOrder = liveOrderState.value
            val displayedRows = if (canDragReorder) liveOrder else rows
            val reorderState =
                remember(songListState, scope, collectionId) {
                    DragReorderState(
                        listState = songListState,
                        scope = scope,
                        canSwapTo = { idx -> idx in liveOrderState.value.indices && liveOrderState.value[idx].member != null },
                        onMove = { from, to ->
                            val currentOrder = liveOrderState.value
                            if (from in currentOrder.indices && to in currentOrder.indices && from != to) {
                                liveOrderState.value = currentOrder.toMutableList().apply { add(to, removeAt(from)) }
                            }
                        },
                        onDragEnd = {
                            val updatedMembers = liveOrderState.value.mapNotNull { it.member }
                            if (updatedMembers.isNotEmpty()) {
                                g.task { g.library.reorder(updatedMembers) }
                            }
                        },
                    )
                }
            LaunchedEffect(rows, canDragReorder, reorderState) {
                if (reorderState.draggedKey == null) liveOrderState.value = rows
            }
            val latestDisplayedRows by rememberUpdatedState(displayedRows)
            val latestSelectedList by rememberUpdatedState(selected)
            val latestSelecting by rememberUpdatedState(selecting)
            val haptic = LocalHapticFeedback.current
            val railWidthPx = with(LocalDensity.current) { 56.dp.toPx() }
            val edgeScrollPx = with(LocalDensity.current) { 64.dp.toPx() }
            LazyColumn(
                Modifier.weight(1f)
                    .pointerInput(rowsState.first, editing) {
                        if (editing) return@pointerInput
                        coroutineScope {
                            // run on Initial pass and eat the final UP so LazyColumn scroll and row clicks dont fight drag-select
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                fun rowIndexAt(y: Float): Int? {
                                    val visible = songListState.layoutInfo.visibleItemsInfo.filter { it.index in latestDisplayedRows.indices }
                                    if (visible.isEmpty()) return null
                                    return visible.firstOrNull { y >= it.offset && y <= it.offset + it.size }?.index
                                        ?: if (y < visible.first().offset) visible.first().index else visible.last().index
                                }
                                val startIdx = rowIndexAt(down.position.y) ?: return@awaitEachGesture
                                val slop = viewConfiguration.touchSlop
                                val engagedByRail = latestSelecting && down.position.x <= railWidthPx
                                var pointerY = down.position.y
                                val triggered =
                                    if (engagedByRail) {
                                        var started = false
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            val dx = change.position.x - down.position.x
                                            val dy = change.position.y - down.position.y
                                            if (abs(dy) >= slop && abs(dy) >= abs(dx)) {
                                                change.consume()
                                                pointerY = change.position.y
                                                started = true
                                                break
                                            }
                                            if (abs(dx) >= slop) break
                                        }
                                        started
                                    } else {
                                        var held = false
                                        val cancelled =
                                            withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                                while (true) {
                                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                                                    if (!change.pressed) return@withTimeoutOrNull true
                                                    val dist = hypot(
                                                        (change.position.x - down.position.x).toDouble(),
                                                        (change.position.y - down.position.y).toDouble(),
                                                    )
                                                    if (dist > slop) return@withTimeoutOrNull true
                                                }
                                            }
                                        if (cancelled == null) {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            held = true
                                        }
                                        held
                                    }
                                if (!triggered) return@awaitEachGesture
                                val startRow = latestDisplayedRows.getOrNull(startIdx) ?: return@awaitEachGesture
                                selecting = true
                                val base = latestSelectedList.toHashSet()
                                val fillMode = startRow.key !in base
                                var lastEndIdx = -1
                                fun applyRange(endIdx: Int) {
                                    // skip redundant allocations at 60-120Hz when pointer stays on the same row
                                    if (endIdx == lastEndIdx) return
                                    lastEndIdx = endIdx
                                    val lo = minOf(startIdx, endIdx).coerceAtLeast(0)
                                    val hi = maxOf(startIdx, endIdx).coerceAtMost(latestDisplayedRows.lastIndex)
                                    val next = LinkedHashSet(base)
                                    for (i in lo..hi) {
                                        val k = latestDisplayedRows[i].key
                                        if (fillMode) next += k else next -= k
                                    }
                                    selected = next.toList()
                                }
                                applyRange(startIdx)
                                rowIndexAt(pointerY)?.let(::applyRange)
                                val autoScrollJob =
                                    launch {
                                        while (isActive) {
                                            val info = songListState.layoutInfo
                                            val topEdge = info.viewportStartOffset + edgeScrollPx
                                            val bottomEdge = info.viewportEndOffset - edgeScrollPx
                                            val speed =
                                                when {
                                                    pointerY < topEdge -> -((topEdge - pointerY) / edgeScrollPx).coerceIn(0.2f, 1.5f) * 26f
                                                    pointerY > bottomEdge -> ((pointerY - bottomEdge) / edgeScrollPx).coerceIn(0.2f, 1.5f) * 26f
                                                    else -> 0f
                                                }
                                            if (speed != 0f) {
                                                songListState.scrollBy(speed)
                                                rowIndexAt(pointerY)?.let(::applyRange)
                                            }
                                            delay(16)
                                        }
                                    }
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        change.consume()
                                        if (!change.pressed) break
                                        pointerY = change.position.y
                                        rowIndexAt(pointerY)?.let(::applyRange)
                                    }
                                } finally {
                                    autoScrollJob.cancel()
                                }
                            }
                        }
                    },
                state = songListState,
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                itemsIndexed(displayedRows, key = { _, row -> row.key }) { index, row ->
                    val dragging = canDragReorder && reorderState.draggedKey == row.key
                    val removeKey =
                        if (collectionById[collectionId]?.kind == "custom") "music.removeFromAlbum"
                        else "music.removeFromPlaylist"
                    val removeAction: (() -> Unit)? =
                        when {
                            row.member != null -> {
                                val memberId = row.member.id
                                {
                                    g.task {
                                        g.library.removeMember(memberId)
                                        g.message.value =
                                            if (collectionById[collectionId]?.kind == "custom") "Removed from album"
                                            else "Removed from playlist"
                                    }
                                }
                            }
                            else -> null
                        }
                    TrackListRow(
                        row.track,
                        g,
                        row.key in selectedKeys,
                        selecting,
                        canDragReorder && row.member != null,
                        modifier =
                            if (canDragReorder)
                                Modifier.draggableRow(reorderState, row.key)
                                    .background(
                                        if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh
                                        else androidx.compose.ui.graphics.Color.Transparent
                                    )
                            else Modifier,
                        dragHandle =
                            if (canDragReorder && row.member != null) {
                                { DragReorderHandle(reorderState, row.key, index) }
                            } else null,
                        enableLongClick = false,
                        onSelect = { toggleRowSelection(row.key) },
                        onLong = {},
                        onPlay = {
                            g.engine.value?.playTrack(
                                row.track,
                                displayedRows.map { it.track },
                                playbackContext,
                                index,
                            )
                        },
                        onExpand = {
                            g.engine.value?.playTrack(
                                row.track,
                                displayedRows.map { it.track },
                                playbackContext,
                                index,
                            )
                            onExpand()
                        },
                        onAction = { onAction(row.track, it) },
                        removeFromCollectionKey = removeKey,
                        onRemoveFromCollection = removeAction,
                    )
                }
                if (rows.isEmpty())
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            when {
                                query.isNotBlank() -> Hint(tr("music.empty.noMatchSongs"))
                                collectionId.isNotBlank() -> Hint(tr("music.empty.noneHere"))
                                else -> {
                                    Hint(tr("music.empty.library"))
                                    Action(tr("music.addFolder"), "folder") { pickers.folder("root") }
                                }
                            }
                        }
                    }
            }
        } else if (tab == "Folders") {
            val folderData by produceState(
                FolderViewData(), tracks, roots, folderPath,
            ) {
                value = withContext(Dispatchers.Default) {
                    buildAndroidFolderView(tracks, roots, folderPath)
                }
            }
            val visibleSubfolders = remember(folderData.folders, query) {
                if (query.isBlank()) folderData.folders
                else folderData.folders.filter { it.name.contains(query, true) }
            }
            val visibleFolderTracks = remember(folderData.tracks, query) {
                if (query.isBlank()) folderData.tracks
                else folderData.tracks.filter {
                    it.title.contains(query, true) || it.artist.contains(query, true) || it.album.contains(query, true)
                }
            }
            val folderListState = rememberSaveable(folderPath, saver = LazyListState.Saver) { LazyListState() }
            if (folderPath.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 2.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconAction("arrow-left", "Up One Folder") {
                        folderPath = folderData.parentPath
                        query = ""
                    }
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for ((idx, crumb) in folderData.breadcrumbs.withIndex()) {
                            if (idx > 0) {
                                Glyph("chevron-right", modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val currentCrumb = idx == folderData.breadcrumbs.lastIndex
                            Text(
                                crumb.name,
                                fontSize = 13.sp,
                                fontWeight = if (currentCrumb) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (currentCrumb) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        folderPath = crumb.path
                                        query = ""
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                maxLines = 1,
                            )
                        }
                    }
                    if (folderData.allTracks.isNotEmpty()) {
                        ToolPillButton("Play All", "play") {
                            g.engine.value?.playTrack(
                                folderData.allTracks.first(),
                                folderData.allTracks,
                                "Folder: ${folderData.name}",
                                0,
                            )
                        }
                    }
                }
            }
            LazyColumn(
                Modifier.weight(1f),
                state = folderListState,
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(visibleSubfolders, key = { "folder:${it.path}" }, contentType = { "folder" }) { sub ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                folderPath = sub.path
                                query = ""
                            }
                            .libraryRowPadding(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(LibraryCoverSize.dp)
                                .clip(MaterialTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Glyph("folder", tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                sub.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            val subLabel =
                                buildString {
                                    if (sub.subfolderCount > 0) {
                                        append(if (sub.subfolderCount == 1) "1 folder · " else "${sub.subfolderCount} folders · ")
                                    }
                                    append(if (sub.trackCount == 1) "1 song" else "${sub.trackCount} songs")
                                }
                            Text(
                                subLabel,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Glyph("chevron-right", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                itemsIndexed(visibleFolderTracks, key = { _, t -> "ftrack:${t.id}" }, contentType = { _, _ -> "track" }) { index, track ->
                    TrackListRow(
                        track = track,
                        g = g,
                        onPlay = {
                            g.engine.value?.playTrack(
                                track,
                                visibleFolderTracks,
                                "Folder: ${folderData.name}",
                                index,
                            )
                        },
                        onExpand = {
                            g.engine.value?.playTrack(
                                track,
                                visibleFolderTracks,
                                "Folder: ${folderData.name}",
                                index,
                            )
                            onExpand()
                        },
                        onAction = { onAction(track, it) },
                    )
                }
                if (visibleSubfolders.isEmpty() && visibleFolderTracks.isEmpty()) {
                    item(contentType = "empty") {
                        Hint(
                            if (query.isNotBlank()) "No matching folders or songs"
                            else "Add a music folder in Settings to browse by directory."
                        )
                    }
                }
            }
        } else {
            val groupsState by produceState<Pair<String, List<GroupRow>>>(
                "" to emptyList(), tab, albumType, tracks, membersByCollection, collections, likes, recent, artistSort, artistSortAsc, playlistsTabSort, playlistsTabSortAsc, pinnedPlaylists, pinnedArtists,
            ) {
                value = withContext(Dispatchers.Default) {
                val byId = if (tab == "Playlists" || (tab == "Albums" && albumType == "Custom")) tracks.associateBy { it.id } else emptyMap()
                val computed: List<GroupRow> = when (tab) {
                    "Artists" -> {
                        val buckets = LinkedHashMap<String, Triple<String, Int, String>>()
                        for (track in tracks) {
                            for (artistName in splitArtists(track.artist)) {
                                val key = artistName.lowercase(Locale.ROOT)
                                val prev = buckets[key]
                                val cover = prev?.third?.ifBlank { track.art } ?: track.art
                                buckets[key] = Triple(prev?.first ?: artistName, (prev?.second ?: 0) + 1, cover)
                            }
                        }
                        val listItems =
                            buckets.map { (key, entry) ->
                                GroupRow("artist:$key", entry.first, entry.second, entry.third)
                            }
                        val baseComp: Comparator<GroupRow> =
                            when (artistSort) {
                                "Songs" ->
                                    if (artistSortAsc) compareBy<GroupRow> { it.count }.thenBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending<GroupRow> { it.count }.thenBy { it.title.lowercase(Locale.ROOT) }
                                else ->
                                    if (artistSortAsc) compareBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending { it.title.lowercase(Locale.ROOT) }
                            }
                        listItems.sortedWith(
                            compareByDescending<GroupRow> { it.id in pinnedArtists }
                                .then(baseComp)
                        )
                    }
                    "Albums" ->
                        if (albumType == "Custom")
                            collections
                                .filter { it.kind == "custom" }
                                .map { c ->
                                    val memberTracks = (membersByCollection[c.id] ?: emptyList()).mapNotNull { byId[it.track] }
                                    val cover = c.art.ifBlank { memberTracks.firstOrNull { it.art.isNotBlank() }?.art ?: "" }
                                    GroupRow(c.id, c.name, memberTracks.size, cover)
                                }
                        else
                            // group generated albums by album title so featuring artists dont create duplicate albums
                            tracks
                                .filter { it.album.isNotBlank() }
                                .groupBy { it.album.trim().lowercase(Locale.ROOT) }
                                .map { (key, values) ->
                                    GroupRow(
                                        "album:$key",
                                        values.first().album.trim(),
                                        values.size,
                                        values.firstOrNull { it.art.isNotBlank() }?.art ?: "",
                                    )
                                }
                                .sortedBy { it.title.lowercase(Locale.ROOT) }
                    else -> {
                        // pinned playlists sit above utility actions and unpinned playlists below them
                        val playlistRows =
                            collections
                                .filter { it.kind == "playlist" }
                                .mapIndexed { idx, c ->
                                    val memberTracks = (membersByCollection[c.id] ?: emptyList()).mapNotNull { byId[it.track] }
                                    val cover = c.art.ifBlank { memberTracks.firstOrNull { it.art.isNotBlank() }?.art ?: "" }
                                    val totalDur = memberTracks.sumOf { it.duration }
                                    val latest = memberTracks.maxOfOrNull { it.added } ?: 0L
                                    GroupRow(c.id, c.name, memberTracks.size, cover, totalDur, latest, idx)
                                }
                        val baseComp: Comparator<GroupRow> =
                            when (playlistsTabSort) {
                                "Name" ->
                                    if (playlistsTabSortAsc) compareBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending { it.title.lowercase(Locale.ROOT) }
                                "Songs" ->
                                    if (playlistsTabSortAsc) compareBy<GroupRow> { it.count }.thenBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending<GroupRow> { it.count }.thenBy { it.title.lowercase(Locale.ROOT) }
                                "Duration" ->
                                    if (playlistsTabSortAsc) compareBy<GroupRow> { it.totalDuration }.thenBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending<GroupRow> { it.totalDuration }.thenBy { it.title.lowercase(Locale.ROOT) }
                                "Recently Updated", "Recently updated" ->
                                    if (playlistsTabSortAsc) compareBy<GroupRow> { it.latestAdded }.thenBy { it.title.lowercase(Locale.ROOT) }
                                    else compareByDescending<GroupRow> { it.latestAdded }.thenBy { it.title.lowercase(Locale.ROOT) }
                                else ->
                                    if (playlistsTabSortAsc) compareBy { it.sortOrder }
                                    else compareByDescending { it.sortOrder }
                            }
                        playlistRows.sortedWith(
                            compareByDescending<GroupRow> { it.id in pinnedPlaylists }
                                .then(baseComp)
                        )
                    }
                }
                "$tab|$albumType|$artistSort|$artistSortAsc|$playlistsTabSort|$playlistsTabSortAsc" to computed
                }
            }
            val groups = groupsState.second
            val systemGroups by produceState<List<GroupRow>>(emptyList(), tab, tracks, likes, recent, trackById, query) {
                if (tab != "Playlists") {
                    value = emptyList()
                    return@produceState
                }
                value = withContext(Dispatchers.Default) {
                    val likedTracks = tracks.filter { it.id in likes }
                    val recentTracks = recent.mapNotNull { trackById[it] }
                    listOf(
                        GroupRow("liked", "Liked Songs", likedTracks.size, likedTracks.firstOrNull { it.art.isNotBlank() }?.art ?: ""),
                        GroupRow("recent", "Recently Played", recentTracks.size, recentTracks.firstOrNull { it.art.isNotBlank() }?.art ?: ""),
                    ).filter { query.isBlank() || it.title.contains(query, true) }
                }
            }
            val pinnedItems =
                remember(tab, groups, pinnedPlaylists, query) {
                    if (tab != "Playlists") emptyList()
                    else groups.filter { it.id in pinnedPlaylists && (query.isBlank() || it.title.contains(query, true)) }
                }
            val visibleGroups =
                remember(tab, groups, pinnedPlaylists, query) {
                    groups.filter {
                        (tab != "Playlists" || it.id !in pinnedPlaylists) &&
                            (query.isBlank() || it.title.contains(query, true))
                    }
                }
            val hasPlaylistMatches =
                tab == "Playlists" && (pinnedItems.isNotEmpty() || systemGroups.isNotEmpty() || visibleGroups.isNotEmpty())
            val collectionListState = rememberSaveable(tab, albumType, groupsState.first, saver = LazyListState.Saver) { LazyListState() }
            LazyColumn(Modifier.weight(1f), state = collectionListState) {
                if (tab == "Playlists") {
                    items(pinnedItems, key = { "pinned:${it.id}" }, contentType = { "group" }) { group ->
                        val collection = collectionById[group.id]
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { open(group.id, group.title) }
                                .libraryRowPadding(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(group.cover, LibraryCoverSize, fallbackGlyph = "list-music")
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(
                                        group.title,
                                        Modifier.weight(1f, fill = false),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 14.sp,
                                    )
                                    Glyph("pin", tr("common.pinned"), Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                                Text(
                                    tr(if (group.count == 1) "common.songs.one" else "common.songs.other", "count" to group.count),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (collection != null) {
                                IconAction("ellipsis", tr("music.collectionActions")) {
                                    collectionMenu = collection
                                }
                            }
                        }
                    }
                }
                if (tab == "Playlists") {
                    items(systemGroups, key = { "sys:${it.id}" }, contentType = { "system" }) { group ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { open(group.id, group.title) }
                                .libraryRowPadding(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(
                                group.cover, LibraryCoverSize,
                                fallbackGlyph = if (group.id == "liked") "heart" else "history",
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (group.id == "liked") tr("music.likedSongs") else if (group.id == "recent") tr("music.recentlyPlayed") else group.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                )
                                Text(
                                    tr(if (group.count == 1) "common.songs.one" else "common.songs.other", "count" to group.count),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                items(
                    visibleGroups,
                    key = { it.id },
                    contentType = { "group" },
                ) { group ->
                    val collection = collectionById[group.id]
                    val isPinned =
                        (collection?.kind == "playlist" && group.id in pinnedPlaylists) ||
                            (group.id.startsWith("artist:") && group.id in pinnedArtists)
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { open(group.id, group.title) }
                            .libraryRowPadding(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Artwork(
                            group.cover, LibraryCoverSize,
                            fallbackGlyph = when {
                                group.id.startsWith("artist:") -> "user-round"
                                collection?.kind == "playlist" -> "list-music"
                                else -> "music-2"
                            },
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    group.title,
                                    Modifier.weight(1f, fill = false),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                )
                                if (isPinned) {
                                    Glyph("pin", tr("common.pinned"), Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                            Text(
                                tr(if (group.count == 1) "common.songs.one" else "common.songs.other", "count" to group.count),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (collection != null)
                            IconAction("ellipsis", tr("music.collectionActions")) {
                                collectionMenu = collection
                            }
                        else if (group.id.startsWith("artist:"))
                            IconAction("ellipsis", tr("music.artistActions")) {
                                artistMenu = group.id to group.title
                            }
                    }
                }
                if (query.isNotBlank() && ((tab == "Playlists" && !hasPlaylistMatches) || (tab != "Playlists" && visibleGroups.isEmpty()))) {
                    item(contentType = "empty") {
                        Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                            Hint(
                                when (tab) {
                                    "Playlists" -> tr("music.empty.noMatchPlaylists")
                                    "Artists" -> tr("music.empty.noMatchArtists")
                                    else -> tr("music.empty.noMatchAlbums")
                                }
                            )
                        }
                    }
                }
            }
        }
    }
    if (create || rename != null)
        AppModalDialog(
            onDismissRequest = {
                create = false
                rename = null
            },
            title =
                if (rename != null) tr("music.renameCollection")
                else if (tab == "Playlists") tr("music.newPlaylist") else tr("music.newAlbum"),
            icon = if (rename != null) "pencil" else "plus",
            actions = {
                ModalTonalButton(tr("common.cancel")) {
                    create = false
                    rename = null
                }
                ModalPrimaryButton(tr("common.save"), icon = "check", enabled = name.isNotBlank()) {
                    val old = rename
                    val targetName = name.trim()
                    val targetKind = old?.kind ?: if (tab == "Playlists") "playlist" else "custom"
                    val targetId = old?.id ?: uuid()
                    val targetArt = old?.art ?: ""
                    if (old != null && collectionId == old.id) collectionName = targetName
                    g.task {
                        g.library.collection(
                            targetName,
                            targetKind,
                            targetId,
                            targetArt,
                        )
                    }
                    create = false
                    rename = null
                }
            },
        ) {
            Input(name, { name = it }, tr("common.name"))
        }
    collectionMenu?.let { c ->
        val isCustom = c.kind == "custom"
        val pinned = !isCustom && c.id in pinnedPlaylists
        val cMembers = membersByCollection[c.id].orEmpty()
        val dupCount =
            remember(cMembers) {
                val seen = HashSet<String>()
                cMembers.count { !seen.add(it.track) }
            }
        AppModalDialog(
            onDismissRequest = { collectionMenu = null },
            title = c.name,
            subtitle = tr(if (cMembers.size == 1) "common.songs.one" else "common.songs.other", "count" to cMembers.size),
            icon = if (isCustom) "music-2" else "list-music",
            actions = {
                ModalTonalButton(tr("common.close")) { collectionMenu = null }
            },
        ) {
            if (!isCustom) {
                CollectionAction(
                    key = if (pinned) "music.unpinPlaylist" else "music.pinPlaylist",
                    subtitle = if (pinned) tr("music.unpinPlaylist.desc") else tr("music.pinPlaylist.desc"),
                    selected = pinned,
                ) {
                    togglePinPlaylist(c.id)
                    collectionMenu = null
                }
            }
            CollectionAction(
                key = if (isCustom) "music.editAlbum" else "music.editPlaylist",
            ) {
                name = c.name
                rename = c
                collectionMenu = null
            }
            CollectionAction(
                key = "music.changeCover",
            ) {
                collectionMenu = null
                pickers.image { uri ->
                    g.task { g.library.collection(c.name, c.kind, c.id, uri) }
                }
            }
            CollectionAction(
                key = if (isCustom) "music.exportAlbum" else "music.exportPlaylist",
            ) {
                collectionMenu = null
                pickers.exportPlaylist(c.id, c.name)
            }
            CollectionAction(
                key = "music.removeDuplicates",
                subtitle =
                    if (dupCount > 0) tr(if (dupCount == 1) "music.removeDuplicates.found.one" else "music.removeDuplicates.found.other", "count" to dupCount)
                    else if (isCustom) tr("music.removeDuplicates.noneAlbum") else tr("music.removeDuplicates.nonePlaylist"),
            ) {
                collectionMenu = null
                if (dupCount > 0) removeDuplicatesTarget = c to dupCount
                else g.message.value = "No duplicate songs in ${c.name}"
            }
            CollectionAction(
                key = if (isCustom) "music.deleteAlbum" else "music.deletePlaylist",
                subtitle = tr("music.deleteCollection.desc"),
                danger = true,
            ) {
                delete = c
                collectionMenu = null
            }
        }
    }
    removeDuplicatesTarget?.let { (c, count) ->
        Confirmation(
            tr("music.removeDuplicates.title"),
            tr(if (count == 1) "music.removeDuplicates.confirm.one" else "music.removeDuplicates.confirm.other", "count" to count, "name" to c.name) + " " + tr("music.removeDuplicates.keepOrder"),
            tr("music.removeDuplicates"),
            { removeDuplicatesTarget = null },
            danger = true,
            icon = "files",
        ) {
            g.task {
                val removed = g.library.removeDuplicates(c.id)
                g.message.value = "Removed $removed duplicate ${if (removed == 1) "song" else "songs"}"
            }
        }
    }
    artistMenu?.let { (artistId, artistName) ->
        val pinned = artistId in pinnedArtists
        AppModalDialog(
            onDismissRequest = { artistMenu = null },
            title = artistName,
            subtitle = tr("music.artistActions"),
            icon = "user-round",
            actions = { ModalTonalButton(tr("common.close")) { artistMenu = null } },
        ) {
            CollectionAction(
                key = if (pinned) "music.unpinArtist" else "music.pinArtist",
                subtitle = if (pinned) tr("music.unpinArtist.desc") else tr("music.pinArtist.desc"),
                selected = pinned,
            ) {
                togglePinArtist(artistId)
                artistMenu = null
            }
        }
    }
    delete?.let { c ->
        Confirmation(tr("music.deleteNamed", "name" to c.name), tr("music.deleteCollection.desc"), tr("common.delete"), { delete = null }) {
            g.task {
                g.library.deleteCollection(c.id)
                if (c.id in pinnedPlaylists) {
                    g.prefs.update { it.copy(pinnedPlaylists = it.pinnedPlaylists - c.id) }
                }
            }
            if (collectionId == c.id) open("", "")
        }
    }
    if (addTo) {
        val snapshotIds = remember(addTo) { actualIds.toList() }
        PlaylistChooser(g, snapshotIds, { addTo = false }) { collection ->
            val idsToAdd = snapshotIds
            addTo = false
            closeSelection()
            g.task {
                val res = g.library.addToCollection(collection, idsToAdd)
                val target = if (collection == "liked") "Liked Songs" else "playlist"
                g.message.value =
                    when {
                        res.added > 0 && res.skipped > 0 -> "Added ${res.added} · ${res.skipped} already in $target"
                        res.added > 0 -> "Added ${res.added} ${if (res.added == 1) "song" else "songs"} to $target"
                        res.skipped > 0 -> "Already in $target (${res.skipped} skipped)"
                        else -> "No songs added"
                    }
            }
        }
    }
    if (showSongPicker && collections.any { it.id == collectionId && it.kind in listOf("playlist", "custom") })
        PlaylistSongPicker(tracks, { showSongPicker = false }) { ids ->
            val target = collectionId
            showSongPicker = false
            g.task {
                val res = g.library.addToCollection(target, ids)
                g.message.value =
                    when {
                        res.added > 0 && res.skipped > 0 -> "Added ${res.added} · ${res.skipped} already in playlist"
                        res.added > 0 -> "Added ${res.added} ${if (res.added == 1) "song" else "songs"}"
                        res.skipped > 0 -> "Already in this playlist (${res.skipped} skipped)"
                        else -> "No songs added"
                    }
            }
        }
    if (trash) {
        val trashCount = actualIds.distinct().size
        Confirmation(
            tr(if (trashCount == 1) "music.bulk.trashMobileTitle.one" else "music.bulk.trashMobileTitle.other", "count" to trashCount),
            tr("music.bulk.trashMobileNote"),
            tr("music.bulk.moveToTrash"),
            { trash = false },
        ) {
            val idsToTrash = actualIds.distinct()
            closeSelection()
            g.task { g.library.trash(idsToTrash) }
        }
    }
    if (batchEdit)
        AppModalDialog(
            onDismissRequest = { batchEdit = false },
            title = tr("music.bulk.editTags"),
            subtitle = tr("music.bulk.editTagsHint", "count" to actualIds.distinct().size),
            icon = "pencil",
            actions = {
                ModalTonalButton(tr("common.cancel")) { batchEdit = false }
                ModalPrimaryButton(
                    tr("common.apply"),
                    icon = "check",
                    enabled =
                        batchArtist.isNotBlank() ||
                            batchAlbum.isNotBlank() ||
                            batchAlbumArtist.isNotBlank() ||
                            batchCover.isNotBlank(),
                ) {
                    val ids = actualIds.distinct()
                    val a = batchArtist.trim().takeIf { it.isNotEmpty() }
                    val al = batchAlbum.trim().takeIf { it.isNotEmpty() }
                    val aa = batchAlbumArtist.trim().takeIf { it.isNotEmpty() }
                    val cv = batchCover.takeIf { it.isNotBlank() }
                    batchEdit = false
                    closeSelection()
                    g.task { g.message.value = g.library.batchEditTags(ids, a, al, aa, cv) }
                }
            },
        ) {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Input(batchArtist, { batchArtist = it }, tr("common.artistCreator"))
                Input(batchAlbum, { batchAlbum = it }, tr("common.album"))
                Input(batchAlbumArtist, { batchAlbumArtist = it }, tr("common.albumArtist"))
                ModalOptionRow(
                    title = if (batchCover.isNotBlank()) tr("music.bulk.artworkSelected") else tr("music.bulk.setSharedArtwork"),
                    subtitle = if (batchCover.isNotBlank()) tr("music.bulk.artworkReplaceHint") else tr("music.bulk.artworkSharedHint"),
                    icon = "image",
                    selected = batchCover.isNotBlank(),
                ) {
                    pickers.image { batchCover = it }
                }
            }
        }
    cleanPreview?.let { changes ->
        AppModalDialog(
            onDismissRequest = { cleanPreview = null },
            title = tr(if (changes.size == 1) "music.bulk.cleanTitlesTitleCount.one" else "music.bulk.cleanTitlesTitleCount.other", "count" to changes.size),
            subtitle = tr("music.bulk.cleanTitlesHint"),
            icon = "sparkles",
            actions = {
                ModalTonalButton(tr("common.cancel")) { cleanPreview = null }
                ModalPrimaryButton(tr(if (changes.size == 1) "music.bulk.cleanButton.one" else "music.bulk.cleanButton.other", "count" to changes.size), icon = "sparkles") {
                    val ids = changes.map { it.first }
                    cleanPreview = null
                    closeSelection()
                    g.task { g.message.value = g.library.cleanTitles(ids) }
                }
            },
        ) {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((_, before, after) in changes.take(20)) {
                    ModalSectionCard {
                        Text(before, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("→ $after", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionAction(
    key: String,
    subtitle: String = "",
    selected: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    ModalOptionRow(tr(key), subtitle, menuIcon(key), selected, danger, onClick = onClick)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrackListRow(
    track: Track,
    g: Graph,
    selected: Boolean = false,
    selecting: Boolean = false,
    reordering: Boolean = false,
    modifier: Modifier = Modifier,
    dragHandle: (@Composable () -> Unit)? = null,
    enableLongClick: Boolean = true,
    onSelect: () -> Unit = {},
    onLong: () -> Unit = {},
    onPlay: () -> Unit,
    onExpand: () -> Unit,
    onAction: (String) -> Unit,
    onStep: (Int) -> Unit = {},
    removeFromCollectionKey: String = "music.removeFromPlaylist",
    onRemoveFromCollection: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        modifier
            .fillMaxWidth()
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = .1f)
                else androidx.compose.ui.graphics.Color.Transparent
            )
            .combinedClickable(
                onClick = { if (selecting) onSelect() else onPlay() },
                onLongClick = if (enableLongClick) onLong else null,
            )
            .libraryRowPadding(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) Checkbox(selected, if (enableLongClick) ({ onSelect() }) else null, Modifier.size(32.dp))
        if (reordering) {
            if (dragHandle != null) dragHandle() else DragGrip(onStep)
        }
        Artwork(track.art, LibraryCoverSize, Modifier.clickable { if (selecting) onSelect() else onExpand() })
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                track.title.ifBlank { tr("common.unknownTitle") },
                fontSize = 14.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                track.artist.ifBlank { tr("common.unknownArtist") } +
                    if (!track.available) " · " + tr("common.unavailable") else "",
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val modifier = modifierLabel(track)
            if (modifier.isNotBlank())
                Text(
                    modifier,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
        }
        Text(
            time((track.duration * 1000).toLong()),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box {
            IconAction("ellipsis", tr("player.songActions")) { menu = true }
            if (menu) {
                val liked by remember(track.id) { g.dao.observeLiked(track.id) }.collectAsStateWithLifecycle(false)
                val prefs by g.prefs.state.collectAsStateWithLifecycle()
                val artist = remember(track.artist) { splitArtists(track.artist).firstOrNull()?.trim().orEmpty() }
                fun runAction(action: String) {
                    menu = false
                    onAction(action)
                }
                DropdownMenu(true, { menu = false }) {
                    ActionMenuItem("music.bulk.playNext") { runAction("next") }
                    ActionMenuItem("music.bulk.addToPlaylist") { runAction("add") }
                    ActionMenuItem("player.speed") { runAction("speed") }
                    ActionMenuItem("player.songVolume") { runAction("volume") }
                    ActionMenuItem("player.eq") { runAction("eq") }
                    ActionMenuItem(if (liked) "player.likeRemove" else "player.likeAdd") { runAction("like") }
                    val excluded = track.id in prefs.excludedShuffleTracks
                    ActionMenuItem(if (excluded) "player.shuffle.includeSong" else "player.shuffle.excludeSong") {
                        runAction("excludeTrack")
                    }
                    if (artist.isNotEmpty() && !artist.equals("Unknown artist", true)) {
                        val artistExcluded = prefs.excludedShuffleArtists.any { it.equals(artist, true) }
                        ActionMenuItem(if (artistExcluded) "player.shuffle.includeArtist" else "player.shuffle.excludeArtist") {
                            runAction("excludeArtist")
                        }
                    }
                    if (onRemoveFromCollection != null) {
                        ActionMenuItem(removeFromCollectionKey) {
                            menu = false
                            onRemoveFromCollection()
                        }
                    }
                    ActionMenuItem("player.metadata.title") { runAction("metadata") }
                    ActionMenuItem("player.songInfo") { runAction("info") }
                    ActionMenuItem("player.sourceLink") { runAction("link") }
                    ActionMenuItem("music.bulk.moveToTrash") { runAction("trash") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaylistChooser(
    g: Graph,
    ids: List<String>,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val collections by g.library.collections.collectAsStateWithLifecycle()
    val playlistMembers by g.library.members.collectAsStateWithLifecycle()
    val libraryTracks by g.library.tracks.collectAsStateWithLifecycle()
    val likes by g.library.likes.collectAsStateWithLifecycle(emptySet())
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val pinnedPlaylists = remember(prefs.pinnedPlaylists) { prefs.pinnedPlaylists.toSet() }
    val covers = remember(libraryTracks) { libraryTracks.associate { it.id to it.art } }
    val membersByCollection = remember(playlistMembers) { playlistMembers.groupBy { it.collection } }
    var search by rememberSaveable { mutableStateOf("") }
    var confirmName by remember { mutableStateOf("") }
    var enteringCustomName by remember { mutableStateOf(false) }
    var customName by remember { mutableStateOf("") }
    val pinnedEditable =
        remember(collections, pinnedPlaylists, search) {
            collections
                .filter { it.kind in listOf("playlist", "custom") && it.id in pinnedPlaylists && (search.isBlank() || it.name.contains(search, true)) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
        }
    val unpinnedEditable =
        remember(collections, pinnedPlaylists, search) {
            collections
                .filter { it.kind in listOf("playlist", "custom") && it.id !in pinnedPlaylists && (search.isBlank() || it.name.contains(search, true)) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
        }
    val showLiked = search.isBlank() || "liked songs".contains(search, true)
    val singleTrackId = ids.singleOrNull()
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("music.bulk.addToPlaylist"),
        subtitle = tr(if (ids.size == 1) "common.songsSelected.one" else "common.songsSelected.other", "count" to ids.size),
        icon = menuIcon("music.bulk.addToPlaylist"),
        actions = { ModalTonalButton(tr("common.close"), onClick = onDismiss) },
    ) {
        SearchBarField(
            value = search,
            onChange = {
                search = it
                if (confirmName.isNotEmpty()) confirmName = ""
            },
            placeholder = tr("music.bulk.findOrNamePlaylist"),
        )
        when {
            confirmName.isNotBlank() -> {
                ModalSectionCard(highlighted = true) {
                    Text(
                        tr(if (ids.size == 1) "music.bulk.createPlaylistConfirm.one" else "music.bulk.createPlaylistConfirm.other", "name" to confirmName, "count" to ids.size),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ModalTonalButton(tr("music.bulk.editName")) {
                            customName = confirmName
                            confirmName = ""
                            enteringCustomName = true
                        }
                        ModalTonalButton(tr("common.cancel")) { confirmName = "" }
                        ModalPrimaryButton(tr("music.bulk.createAndAdd"), icon = "check") {
                            val target = confirmName
                            confirmName = ""
                            g.task {
                                val id = g.library.collection(target)
                                withContext(Dispatchers.Main) { onPick(id) }
                            }
                        }
                    }
                }
            }
            enteringCustomName -> {
                ModalSectionCard {
                    Input(customName, { customName = it }, tr("music.bulk.newPlaylistName"))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        ModalTonalButton(tr("common.cancel")) { enteringCustomName = false }
                        ModalPrimaryButton(tr("music.bulk.createAndAdd"), icon = "check", enabled = customName.isNotBlank()) {
                            val target = customName.trim()
                            enteringCustomName = false
                            g.task {
                                val id = g.library.collection(target)
                                withContext(Dispatchers.Main) { onPick(id) }
                            }
                        }
                    }
                }
            }
            else -> {
                val typed = search.trim()
                ModalOptionRow(
                    title = if (typed.isNotEmpty()) tr("music.bulk.createPlaylistNamed", "name" to typed) else tr("music.bulk.createPlaylist"),
                    subtitle = if (typed.isNotEmpty()) tr("music.bulk.createPlaylistUseName") else tr("music.bulk.createPlaylistHintMobile"),
                    icon = "plus",
                    selected = typed.isNotEmpty(),
                ) {
                    if (typed.isNotEmpty()) confirmName = typed
                    else {
                        customName = ""
                        enteringCustomName = true
                    }
                }
            }
        }
        LazyColumn(
            Modifier.heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            @Composable
            fun PlaylistRow(c: dev.sillyplayer.data.Collection, pinned: Boolean) {
                val entries = membersByCollection[c.id].orEmpty()
                val already = singleTrackId != null && entries.any { it.track == singleTrackId }
                val cover = c.art.ifBlank { entries.firstNotNullOfOrNull { covers[it.track]?.takeIf(String::isNotBlank) }.orEmpty() }
                Surface(
                    onClick = { onPick(c.id) },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Artwork(cover, 40, fallbackGlyph = "list-music")
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(c.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                if (pinned) Glyph("pin", tr("common.pinned"), Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                            Text(
                                tr(if (entries.size == 1) "common.songs.one" else "common.songs.other", "count" to entries.size) + if (already) " · " + tr("music.alreadyAdded") else "",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Glyph("chevron-right", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(pinnedEditable, key = { "pin:${it.id}" }, contentType = { "playlist" }) { c ->
                PlaylistRow(c, true)
            }
            if (showLiked) {
                item(key = "liked", contentType = "liked") {
                    val alreadyLiked = singleTrackId != null && singleTrackId in likes
                    ModalOptionRow(
                        title = tr("music.likedSongs"),
                        subtitle = tr(if (likes.size == 1) "common.songs.one" else "common.songs.other", "count" to likes.size) + if (alreadyLiked) " · " + tr("music.alreadyAdded") else "",
                        icon = "heart",
                        trailingIcon = "chevron-right",
                    ) {
                        onPick("liked")
                    }
                }
            }
            items(unpinnedEditable, key = { it.id }, contentType = { "playlist" }) { c ->
                PlaylistRow(c, false)
            }
            if (pinnedEditable.isEmpty() && unpinnedEditable.isEmpty() && !showLiked) {
                item(contentType = "empty") { Hint(tr("music.empty.noMatchPlaylists")) }
            }
        }
    }
}


@Composable
private fun PlaylistSongPicker(tracks: List<Track>, onDismiss: () -> Unit, onAdd: (List<String>) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    val selectedIds = remember(selected) { selected.toHashSet() }
    val filtered = remember(tracks, query) {
        tracks.filter { track ->
            query.isBlank() || track.title.contains(query, true) ||
                track.artist.contains(query, true) || track.album.contains(query, true)
        }
    }
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("music.addSongs"),
        compact = true,
        icon = "list-plus",
        actions = {
            ModalTonalButton(tr("common.cancel"), onClick = onDismiss)
            ModalPrimaryButton(tr("music.addCount", "count" to selected.size), icon = "list-plus", enabled = selected.isNotEmpty()) {
                onAdd(tracks.asSequence().filter { it.id in selectedIds }.map { it.id }.toList())
            }
        },
    ) {
        SearchBarField(query, { query = it }, tr("music.search.library"))
        if (filtered.isEmpty()) Hint(if (tracks.isEmpty()) tr("music.empty.library") else tr("music.empty.noMatchSongs"))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
            items(filtered, key = { it.id }) { track ->
                val checked = track.id in selectedIds
                val detail = track.artist + if (!track.available) " · " + tr("common.unavailable") else ""
                MusicPickerRow(track.title, detail, track.art, checked) {
                    selected = if (checked) selected - track.id else selected + track.id
                }
            }
        }
    }
}

@Composable
internal fun MusicPickerRow(title: String, subtitle: String, art: String, checked: Boolean, toggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
            .toggleable(checked, role = androidx.compose.ui.semantics.Role.Checkbox) { toggle() }
            .libraryRowPadding(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Artwork(art, 40)
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            if (subtitle.isNotBlank())
                Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
