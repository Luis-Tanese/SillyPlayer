package dev.sillyplayer.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sillyplayer.Graph
import dev.sillyplayer.R
import dev.sillyplayer.data.*
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable
private fun SettingsCard(
    title: String = "",
    subtitle: String = "",
    help: String = "",
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (title.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                        if (subtitle.isNotBlank())
                            Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (help.isNotBlank()) HelpButton(help)
                }
            }
            content()
        }
    }
}

@Composable
private fun SettingsAction(
    label: String,
    icon: String = "",
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    if (primary) {
        Button(onClick = onClick, enabled = enabled, contentPadding = padding) {
            if (icon.isNotBlank()) {
                Glyph(icon, modifier = Modifier.size(16.dp), tint = LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
            }
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            contentPadding = padding,
            colors =
                if (danger)
                    ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                else ButtonDefaults.filledTonalButtonColors(),
        ) {
            if (icon.isNotBlank()) {
                Glyph(icon, modifier = Modifier.size(16.dp), tint = LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
            }
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(g: Graph, pickers: Pickers) {
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(category != null) { category = null }
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val roots by g.library.roots.collectAsStateWithLifecycle()
    val status by g.library.status.collectAsStateWithLifecycle()
    val backup by g.backup.state.collectAsStateWithLifecycle()
    val syncBusy by g.sync.busy.collectAsStateWithLifecycle()
    val resetting by g.resetting.collectAsStateWithLifecycle()
    val trash by g.library.trash.collectAsStateWithLifecycle()
    val playbackError by g.playbackError.collectAsStateWithLifecycle()
    var showPlaybackError by remember { mutableStateOf(false) }
    var clearFolder by remember { mutableStateOf(false) }
    var clearWatchedRoot by remember { mutableStateOf<Root?>(null) }
    if (showPlaybackError)
        AppModalDialog(
            onDismissRequest = { showPlaybackError = false },
            title = "Playback Error Details",
            icon = "info",
            danger = true,
            actions = { ModalPrimaryButton("Close") { showPlaybackError = false } },
        ) {
            ModalSectionCard {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        playbackError,
                        Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        fontSize = 12.sp,
                    )
                }
            }
        }
    var sleep by remember { mutableStateOf(false) }
    var eq by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf<List<Track>?>(null) }
    var duplicates by remember { mutableStateOf<List<List<Track>>?>(null) }
    var checking by remember { mutableStateOf(false) }
    var emptyTrash by remember { mutableStateOf(false) }
    var exportPreview by remember { mutableStateOf<Pair<Int, List<String>>?>(null) }
    var restoreInfo by remember { mutableStateOf(false) }
    var licenses by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (category == null) 2.dp else 12.dp),
    ) {
        val categories =
            mapOf(
                "Appearance" to "settings.category.appearance",
                "Playback" to "settings.category.playback",
                "Library and storage" to "settings.category.library",
                "Phone sync" to "settings.category.sync",
                "Backup and restore" to "settings.category.backup",
                "Permissions" to "settings.category.permissions",
                "About" to "settings.category.about",
            )
        if (category == null) {
            for ((name, key) in categories) {
                val icon = menuIcon(key)
                val label = tr(key)
                Surface(
                    onClick = { category = name },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Glyph(icon, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(label, Modifier.weight(1f), fontSize = 15.sp)
                        Glyph("chevron-right", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconAction("arrow-left", tr("settings.back")) { category = null }
                Text(tr(categories[category] ?: "settings.title"), fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurface)
            }
        }
        if (category == "Permissions") {
            SettingsCard {
                PermissionNotice(pickers)
            }
        }
        if (category == "Appearance") {
            val localeRev by g.localeRevision.collectAsStateWithLifecycle()
            val languages = remember(localeRev) { I18nCatalog.languages(g.context) }
            val systemLabel = tr("settings.appearance.language.system")
            val langLabels = remember(languages, systemLabel) {
                languages.map { opt ->
                    if (opt.code == "system") systemLabel
                    else if (opt.nativeName == opt.name) opt.name
                    else "${opt.nativeName} (${opt.name})"
                }
            }
            val activeLangIndex =
                languages.indexOfFirst { it.code.equals(prefs.language, ignoreCase = true) }.coerceAtLeast(0)
            SettingsCard {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("settings.appearance.palette"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PickMenu(canonicalPalette(prefs.palette), Palettes.keys.toList()) { p ->
                            g.task { g.prefs.update { it.copy(palette = p) } }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("settings.appearance.mode"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val darkLabel = tr("settings.appearance.mode.dark")
                        val lightLabel = tr("settings.appearance.mode.light")
                        PickMenu(if (prefs.light) lightLabel else darkLabel, listOf(darkLabel, lightLabel)) { mode ->
                            g.task { g.prefs.update { it.copy(light = mode == lightLabel) } }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr("settings.appearance.language.label"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HelpButton(tr("settings.appearance.language.customHint"))
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PickMenu(langLabels.getOrElse(activeLangIndex) { systemLabel }, langLabels) { picked ->
                        val chosen = languages.getOrNull(langLabels.indexOf(picked)) ?: return@PickMenu
                        g.task { g.prefs.update { it.copy(language = chosen.code) } }
                    }
                    SettingsAction(tr("settings.appearance.language.import"), "plus") { pickers.importLocale() }
                }
                Choice(tr("settings.appearance.cropArtwork"), prefs.cropArtwork, tr("settings.appearance.cropArtwork.desc")) { on ->
                    g.task { g.prefs.update { it.copy(cropArtwork = on) } }
                }
                val systemFontPct = kotlin.math.round(LocalConfiguration.current.fontScale.coerceIn(0.75f, 2.0f) * 100f).toInt()
                Choice(
                    if (prefs.followSystemFontSize) "${tr("settings.appearance.followSystemFontSize")} ($systemFontPct%)"
                    else tr("settings.appearance.followSystemFontSize"),
                    prefs.followSystemFontSize,
                    tr("settings.appearance.followSystemFontSize.desc"),
                ) { on ->
                    g.task { g.prefs.update { it.copy(followSystemFontSize = on) } }
                }
            }
        }
        if (category == "Playback") {
            SettingsCard(tr("settings.playback.audioTransitions")) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("player.eq"), menuIcon("player.eq")) { eq = true }
                    SettingsAction(
                        if (prefs.sleepEnd > 0) tr("settings.playback.sleepTimerActive") else tr("player.sleepTimer"),
                        "clock",
                        primary = prefs.sleepEnd > 0,
                    ) {
                        sleep = true
                    }
                    if (playbackError.isNotBlank())
                        SettingsAction(tr("settings.playback.lastError"), "info", danger = true) { showPlaybackError = true }
                }
                val modes = mapOf(
                    "off" to tr("settings.playback.replayGainOff"),
                    "track" to tr("settings.playback.replayGainTrack"),
                    "album" to tr("settings.playback.replayGainAlbum"),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("settings.playback.replayGain"), Modifier.weight(1f), fontSize = 14.sp)
                    PickMenu(prefs.replayGainMode, modes.keys.toList(), label = { modes[it].orEmpty() }) { mode ->
                        g.task { g.prefs.update { it.copy(replayGainMode = mode) } }
                    }
                    HelpButton(tr("settings.playback.replayGainHelp"))
                }
            }
            SettingsCard(tr("settings.lyrics.title")) {
                Choice(tr("settings.lyrics.autoFetch"), prefs.autoFetchLyrics, tr("settings.lyrics.autoFetchHelp")) { on ->
                    g.task { g.prefs.update { it.copy(autoFetchLyrics = on) } }
                }
                if (prefs.autoFetchLyrics && !prefs.privateMode) Hint(tr("settings.lyrics.privacy"))
                Choice(tr("settings.lyrics.embed"), prefs.embedLyricsInTags, tr("settings.lyrics.embedHelp")) { on ->
                    g.task { g.prefs.update { it.copy(embedLyricsInTags = on) } }
                }
            }
            SettingsCard(tr("settings.playback.focusFades")) {
                Choice(tr("settings.playback.smartShuffle"), prefs.smartShuffle, tr("settings.playback.smartShuffle.desc")) { on ->
                    g.task { g.prefs.update { it.copy(smartShuffle = on) } }
                }
                if (prefs.smartShuffle) {
                    var editingArtists by rememberSaveable { mutableStateOf<Boolean?>(null) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsAction("${tr("settings.shuffle.songs")} (${prefs.excludedShuffleTracks.size})") { editingArtists = false }
                        SettingsAction("${tr("settings.shuffle.artists")} (${prefs.excludedShuffleArtists.size})") { editingArtists = true }
                    }
                    editingArtists?.let { artists ->
                        val saved = if (artists) prefs.excludedShuffleArtists else prefs.excludedShuffleTracks
                        ShuffleBlacklist(g, artists, saved, { editingArtists = null }) { selected ->
                            g.task {
                                g.prefs.update {
                                    if (artists) it.withShuffleBlacklist(artists = selected)
                                    else it.withShuffleBlacklist(tracks = selected)
                                }
                            }
                            editingArtists = null
                        }
                    }
                }
                Choice(tr("settings.playback.duckVolume"), prefs.duckAudio, tr("settings.playback.duckVolume.desc")) { on ->
                    g.task { g.prefs.update { it.copy(duckAudio = on) } }
                }
                Choice(tr("settings.playback.pauseFade"), prefs.pauseFade, tr("settings.playback.pauseFade.desc")) { on ->
                    g.task { g.prefs.update { it.copy(pauseFade = on) } }
                }
                if (prefs.pauseFade) {
                    var ms by remember(prefs.fadeMs) { mutableFloatStateOf(prefs.fadeMs.toFloat()) }
                    Text(tr("settings.playback.fadeDurationValue", "seconds" to "%.2f".format(ms / 1000)), fontSize = 13.sp)
                    Slider(
                        ms,
                        { ms = it },
                        valueRange = 50f..5000f,
                        steps = 98,
                        onValueChangeFinished = {
                            g.task { g.prefs.update { it.copy(fadeMs = ms.toInt()) } }
                        },
                    )
                }
                Choice(tr("settings.playback.crossfade"), prefs.crossfadeMs > 0, tr("settings.playback.crossfade.desc")) { on ->
                    g.task { g.prefs.update { it.copy(crossfadeMs = if (on) 3000 else 0) } }
                }
                if (prefs.crossfadeMs > 0) {
                    var cf by remember(prefs.crossfadeMs) { mutableFloatStateOf(prefs.crossfadeMs.toFloat()) }
                    Text(tr("settings.playback.transitionFadeValue", "seconds" to "%.1f".format(cf / 1000)), fontSize = 13.sp)
                    Slider(
                        cf,
                        { cf = it },
                        valueRange = 1000f..8000f,
                        steps = 13,
                        onValueChangeFinished = {
                            g.task { g.prefs.update { it.copy(crossfadeMs = cf.toInt()) } }
                        },
                    )
                }
            }
            val lbStatus by g.scrobbler.lbStatus.collectAsStateWithLifecycle()
            val lbError by g.scrobbler.lbError.collectAsStateWithLifecycle()
            val lbBusy by g.scrobbler.lbBusy.collectAsStateWithLifecycle()
            val lfmStatus by g.scrobbler.lfmStatus.collectAsStateWithLifecycle()
            val lfmError by g.scrobbler.lfmError.collectAsStateWithLifecycle()
            val lfmBusy by g.scrobbler.lfmBusy.collectAsStateWithLifecycle()
            val scrobbleQueued by g.scrobbler.queuedCount.collectAsStateWithLifecycle()
            SettingsCard(tr("settings.scrobble.title")) {
                @Composable fun Field(
                    value: String,
                    labelKey: String,
                    secret: Boolean = false,
                    onBlur: (() -> Unit)? = null,
                    onChange: (String) -> Unit,
                ) {
                    var wasFocused by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = value, onValueChange = onChange, label = { Text(tr(labelKey)) }, singleLine = true,
                        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                        modifier = Modifier.fillMaxWidth().onFocusChanged { state ->
                            if (wasFocused && !state.isFocused) onBlur?.invoke()
                            wasFocused = state.isFocused
                        },
                    )
                }
                Choice(tr("settings.scrobble.privateMode"), prefs.privateMode, tr("settings.scrobble.privatePhone")) { on -> g.task { g.prefs.update { it.copy(privateMode = on) } } }
                Choice(tr("settings.scrobble.listenBrainz"), prefs.listenBrainzEnabled, tr("settings.scrobble.listenBrainzHelp")) { on -> g.task { g.prefs.update { it.copy(listenBrainzEnabled = on) } } }
                var lbToken by remember(prefs.listenBrainzToken) { mutableStateOf(prefs.listenBrainzToken) }
                var lbUrl by remember(prefs.listenBrainzUrl) { mutableStateOf(prefs.listenBrainzUrl) }
                fun persistListenBrainz() {
                    val token = lbToken.trim()
                    val url = lbUrl.trim().ifBlank { "https://api.listenbrainz.org" }
                    if (token != prefs.listenBrainzToken || url != prefs.listenBrainzUrl) {
                        g.task { g.prefs.update { it.copy(listenBrainzToken = token, listenBrainzUrl = url) } }
                    }
                }
                val latestPersistListenBrainz by rememberUpdatedState(::persistListenBrainz)
                DisposableEffect(Unit) { onDispose { latestPersistListenBrainz() } }
                if (prefs.listenBrainzEnabled) {
                    Field(lbToken, "settings.scrobble.listenBrainzToken", secret = true, onBlur = ::persistListenBrainz) { lbToken = it }
                    Field(lbUrl, "settings.scrobble.listenBrainzUrl", onBlur = ::persistListenBrainz) { lbUrl = it }
                    SettingsAction(tr("settings.scrobble.verify"), enabled = !lbBusy, primary = true) {
                        val token = lbToken.trim()
                        val url = lbUrl.trim().ifBlank { "https://api.listenbrainz.org" }
                        g.task {
                            g.prefs.update { it.copy(listenBrainzToken = token, listenBrainzUrl = url) }
                            g.scrobbler.testListenBrainz(token, url)
                        }
                    }
                    if (lbStatus.isNotBlank()) {
                        Text(
                            lbStatus,
                            fontSize = 12.sp,
                            color = when {
                                lbError -> MaterialTheme.colorScheme.error
                                lbBusy -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                }
                Choice(tr("settings.scrobble.lastFm"), prefs.lastFmEnabled, tr("settings.scrobble.lastFm.desc")) { on -> g.task { g.prefs.update { it.copy(lastFmEnabled = on) } } }
                var lfmKey by remember(prefs.lastFmApiKey) { mutableStateOf(prefs.lastFmApiKey) }
                var lfmSecret by remember(prefs.lastFmApiSecret) { mutableStateOf(prefs.lastFmApiSecret) }
                var lfmUser by remember(prefs.lastFmUsername) { mutableStateOf(prefs.lastFmUsername) }
                var lfmPass by remember { mutableStateOf("") }
                fun persistLastFmKeys() {
                    val k = lfmKey.trim()
                    val s = lfmSecret.trim()
                    if (k != prefs.lastFmApiKey || s != prefs.lastFmApiSecret) {
                        g.task { g.prefs.update { it.copy(lastFmApiKey = k, lastFmApiSecret = s) } }
                    }
                }
                val latestPersistLastFmKeys by rememberUpdatedState(::persistLastFmKeys)
                DisposableEffect(Unit) { onDispose { latestPersistLastFmKeys() } }
                if (prefs.lastFmSessionKey.isNotBlank()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("settings.scrobble.lastFmConnected", "user" to prefs.lastFmUsername.ifBlank { "Last.fm" }), fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                        SettingsAction(tr("settings.scrobble.disconnect"), danger = true) {
                            g.task { g.scrobbler.disconnectLastFm() }
                        }
                    }
                } else if (prefs.lastFmEnabled) {
                    Field(lfmKey, "settings.scrobble.lastFmApiKey", onBlur = ::persistLastFmKeys) { lfmKey = it }
                    Field(lfmSecret, "settings.scrobble.lastFmApiSecret", secret = true, onBlur = ::persistLastFmKeys) { lfmSecret = it }
                    Field(lfmUser, "settings.scrobble.lastFmUser") { lfmUser = it }
                    Field(lfmPass, "settings.scrobble.lastFmPass", secret = true) { lfmPass = it }
                    SettingsAction(tr("settings.scrobble.connect"), enabled = !lfmBusy, primary = true) {
                        val k = lfmKey.trim(); val s = lfmSecret.trim(); val u = lfmUser.trim(); val p = lfmPass
                        g.task {
                            if (g.scrobbler.authenticateLastFm(k, s, u, p)) {
                                withContext(kotlinx.coroutines.Dispatchers.Main) { lfmPass = "" }
                            }
                        }
                    }
                }
                if ((prefs.lastFmEnabled || prefs.lastFmSessionKey.isNotBlank()) && lfmStatus.isNotBlank()) {
                    Text(
                        lfmStatus,
                        fontSize = 12.sp,
                        color = when {
                            lfmError -> MaterialTheme.colorScheme.error
                            lfmBusy -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.primary
                        },
                    )
                }
                if (scrobbleQueued > 0) {
                    SettingsAction("${tr("settings.scrobble.flush")} ($scrobbleQueued)") { g.task { g.scrobbler.flushQueue() } }
                }
            }
        }
        if (category == "Library and storage") {
            SettingsCard(tr("settings.library.folders"), status) {
                for (root in roots) Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            root.name + if (!root.available) " · " + tr("common.unavailable") else "",
                            Modifier.weight(1f),
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconAction("folder", tr("settings.library.locateFolder")) { pickers.folder("replace:" + root.id) }
                        IconAction(
                            "trash-2",
                            tr("settings.library.trashFolder"),
                            enabled = root.available && !syncBusy && !backup.busy && !resetting,
                        ) { clearWatchedRoot = root }
                        IconAction("x", tr("settings.library.removeWatchedFolder")) { g.task { g.library.removeRoot(root.id) } }
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("settings.library.addFolder"), "folder") { pickers.folder("root") }
                    SettingsAction(tr("settings.library.addFiles"), "plus") { pickers.files() }
                    SettingsAction(tr("settings.library.rescan"), "refresh-cw", !backup.busy) { g.task { g.library.reconcile(true) } }
                }
            }
            val selectedFolderName =
                roots.firstOrNull { it.uri == prefs.musicDir }?.name
                    ?: if (prefs.musicDir.isBlank()) tr("settings.library.chooseFolder")
                    else tr("settings.library.folderSelected")
            val recoveryStatus by g.library.recovery.status.collectAsStateWithLifecycle()
            val lastSavedAt by g.library.recovery.lastSavedAt.collectAsStateWithLifecycle()
            val savingDb by g.library.recovery.saving.collectAsStateWithLifecycle()
            val lastSavedLabel = if (lastSavedAt > 0L) {
                val date = remember(lastSavedAt) {
                    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(java.util.Date(lastSavedAt))
                }
                tr("settings.library.dbLastSaved", "date" to date)
            } else tr("settings.library.dbNotSaved")
            val copyingMusic by g.library.copyingMusic.collectAsStateWithLifecycle()
            val copyMusicStatus by g.library.copyMusicStatus.collectAsStateWithLifecycle()
            val clearingFolder by g.library.clearingFolder.collectAsStateWithLifecycle()
            val clearFolderStatus by g.library.clearFolderStatus.collectAsStateWithLifecycle()
            val songs by g.library.tracks.collectAsStateWithLifecycle()
            SettingsCard(tr("settings.library.downloadFolder"), selectedFolderName,
                tr("settings.library.downloadFolderDesc") + "\n" + lastSavedLabel) {
                Hint(recoveryStatus)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("settings.library.changeFolder"), "folder", !clearingFolder) { pickers.folder("destination") }
                    SettingsAction(
                        if (savingDb) tr("settings.library.savingDb") else tr("settings.library.saveDbNow"),
                        "save",
                        prefs.musicDir.isNotBlank() && !savingDb && !clearingFolder && !resetting,
                    ) {
                        g.task { g.library.recovery.saveNow(allowEmpty = false) }
                    }
                    SettingsAction(
                        tr("settings.library.clearFolder"),
                        "trash-2",
                        prefs.musicDir.isNotBlank() && !syncBusy && !backup.busy && !copyingMusic && !clearingFolder && !resetting,
                        danger = true,
                    ) {
                        clearFolder = true
                    }
                }
                if (clearingFolder) Progress(clearFolderStatus)
                else Hint(clearFolderStatus)
                if (remember(songs) { songs.any { it.uri.startsWith("file:") && "/music/Synced/" in it.uri && !it.deleted } })
                    SettingsAction(
                        tr("settings.library.copySynced"),
                        "copy",
                        prefs.musicDir.isNotBlank() && !copyingMusic && !clearingFolder && !backup.busy,
                    ) {
                        g.task { g.library.copyAppStoredMusic() }
                    }
                Hint(copyMusicStatus)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Choice(tr("settings.library.useUploaderAsArtist"), prefs.useUploaderAsArtist, tr("settings.library.useUploaderAsArtistDesc")) { on ->
                    g.task { g.prefs.update { it.copy(useUploaderAsArtist = on) } }
                }
                Choice(tr("settings.library.allowDuplicates"), prefs.allowPlaylistDuplicates, tr("settings.library.allowDuplicatesDesc")) { on ->
                    g.task { g.prefs.update { it.copy(allowPlaylistDuplicates = on) } }
                }
            }
            SettingsCard {
                var expanded by rememberSaveable { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ expanded = !expanded }) {
                        Glyph(if (expanded) "chevron-up" else "chevron-down", modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr("settings.library.tools"))
                    }
                    Spacer(Modifier.weight(1f))
                    HelpButton(tr("settings.library.toolsHelp"))
                }
                if (expanded) FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("settings.library.findMissing"), "folder-search", !checking) {
                        checking = true
                        g.task {
                            try {
                                val trashIds = g.dao.trash().mapTo(HashSet()) { it.track }
                                // only inspect live tracks so permanently deleted or sync-deleted songs dont haunt missing files
                                missing =
                                    g.dao
                                        .tracks()
                                        .filter { it.id !in trashIds }
                                        .filter {
                                            !it.available ||
                                                runCatching {
                                                        g.input(it.uri).use { stream -> stream.read() }
                                                    }
                                                    .isFailure
                                        }
                            } finally {
                                checking = false
                            }
                        }
                    }
                    SettingsAction(tr("settings.library.findDuplicates"), "files", !checking) {
                        checking = true
                        g.task {
                            try {
                                duplicates = g.library.duplicates()
                            } finally {
                                checking = false
                            }
                        }
                    }
                    SettingsAction(tr("settings.library.repairDownloads"), "wrench", !checking) {
                        checking = true
                        g.task { try { g.online.repairDownloadedSongs() } finally { checking = false } }
                    }
                    SettingsAction(tr("settings.library.reinstateFolder"), "folder", !checking && !resetting) {
                        pickers.folder("reinstate")
                    }
                }
                if (checking) Progress("Checking Library…")
            }
            SettingsCard("Trash", "${trash.size} ${if (trash.size == 1) "file" else "files"} · kept until you empty Trash") {
                for (entry in trash.take(30)) Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        entry.name,
                        Modifier.weight(1f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Action("Restore", "rotate-ccw") { g.task { g.library.restoreTrash(entry) } }
                }
                SettingsAction(tr("settings.library.emptyTrash"), "trash-2", trash.isNotEmpty(), danger = true) { emptyTrash = true }
            }
        }
        if (category == "Backup and restore") {
            SettingsCard(tr("settings.backup.zipArchive"), help = tr("settings.backup.desc")) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("settings.backup.backupLibrary"), "archive", !backup.busy, primary = true) {
                        g.task { exportPreview = g.backup.preview() }
                    }
                    SettingsAction(tr("settings.backup.restoreLibrary"), "archive-restore", !backup.busy) { restoreInfo = true }
                }
                if (backup.busy) {
                    Progress(backup.stage, backup.progress)
                    SettingsAction(tr("common.cancel"), "x", danger = true) { g.backup.cancel() }
                }
                Hint(backup.message)
                if (backup.omissions.isNotEmpty()) Hint("Omitted: " + backup.omissions.joinToString(", "))
            }
        }
        if (category == "Phone sync") SyncSettings(g, pickers)
        if (category == "About") {
            val update by g.updates.state.collectAsStateWithLifecycle()
            val haptics = LocalHapticFeedback.current
            var logoTaps by remember { mutableIntStateOf(0) }
            var devHint by remember { mutableStateOf("") }
            val devUnlockedLabel = tr("settings.about.devUnlockedPhone")
            val logSaved = tr("settings.about.logSaved")
            val logFailed = tr("settings.about.logFailed")
            val exportLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
                if (uri != null) g.task {
                    runCatching {
                        val diag = g.exportDiagnosticsLines()
                        val bytes = g.errorLog.export(android.os.Build.VERSION.SDK_INT, diagnostics = diag)
                        checkNotNull(g.context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                    }.onSuccess { g.message.value = logSaved }
                        .onFailure {
                            g.errorLog.record("log export", it)
                            g.message.value = logFailed
                        }
                }
            }
            SettingsCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Image(
                        painterResource(R.drawable.sillyplayer),
                        contentDescription = "SillyPlayer",
                        modifier = Modifier
                            .size(64.dp)
                            .clickable {
                                if (!prefs.developerModeUnlocked) {
                                    logoTaps += 1
                                    if (logoTaps >= 3) {
                                        logoTaps = 0
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        devHint = devUnlockedLabel
                                        g.task { g.prefs.update { it.copy(developerModeUnlocked = true, developerMode = true) } }
                                    }
                                } else {
                                    val next = !prefs.developerMode
                                    devHint = ""
                                    g.task { g.prefs.update { it.copy(developerMode = next) } }
                                }
                            },
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("SillyPlayer", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text("Silly Cat Productions", fontSize = 13.sp)
                        Text(
                            tr("settings.about.version", "version" to dev.sillyplayer.BuildConfig.VERSION_NAME),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (devHint.isNotBlank()) {
                    Text(devHint, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(tr("settings.about.github"), "external-link") {
                        runCatching {
                            g.context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Luis-Tanese/SillyPlayer"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                    SettingsAction(tr("settings.about.discord"), "external-link") {
                        runCatching {
                            g.context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://discord.gg/Nh6yb6fvrU"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                    SettingsAction(tr("settings.about.thirdParty"), "info") { licenses = true }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Hint(tr("settings.about.logInfo"))
                SettingsAction(tr("settings.about.exportLog"), "download") {
                    exportLog.launch("SillyPlayer-errors.txt")
                }
            }
            SettingsCard(tr("update.title"), help = tr("update.desc")) {
                Choice(tr("update.notify"), prefs.updateNotifications) { enabled ->
                    g.task { g.prefs.update { it.copy(updateNotifications = enabled) } }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsAction(
                        if (update.checking) tr("update.checking") else tr("update.check"),
                        "refresh-cw",
                        !update.checking,
                        primary = !update.updateAvailable,
                    ) {
                        g.task { g.updates.check(manual = true) }
                    }
                    if (update.updateAvailable) {
                        SettingsAction(tr("update.viewVersion", "version" to update.latestVersion), "external-link", primary = true) {
                            g.updates.openReleasePage()
                        }
                    }
                }
                if (update.status.isNotBlank()) Hint(update.status)
            }
            if (prefs.developerMode) {
                SettingsCard(tr("settings.about.devTools")) {
                    DeveloperSettings(g)
                }
            }
        }
    }
    if (licenses) LicensesDialog(g) { licenses = false }
    if (sleep) SleepDialog(g) { sleep = false }
    if (eq) EqualizerDialog(g) { eq = false }
    if (clearFolder) {
        val folderLabel = roots.firstOrNull { it.uri == prefs.musicDir }?.name ?: "selected folder"
        Confirmation(
            "Clear Audio Folder?",
            "Permanently deletes all audio files and SillyPlayer Trash inside \"$folderLabel\" and removes them from this phone's library.\n\nDesktop files are untouched.",
            "Delete All Songs",
            { clearFolder = false },
        ) {
            g.task { g.library.clearMusicFolder() }
        }
    }
    clearWatchedRoot?.let { root ->
        Confirmation(
            "Move Folder Songs to Trash?",
            "Moves all songs from \"${root.name}\" to SillyPlayer Trash until you restore them or empty Trash.",
            "Move to Trash",
            { clearWatchedRoot = null },
        ) {
            g.task {
                val (trashed, failed) = g.library.clearWatchedFolderToTrash(root.id)
                g.message.value =
                    when {
                        trashed == 0 && failed == 0 -> "No songs found in ${root.name}"
                        failed > 0 -> "Moved $trashed ${if (trashed == 1) "song" else "songs"} to Trash · $failed failed"
                        else -> "Moved $trashed ${if (trashed == 1) "song" else "songs"} to Trash"
                    }
            }
        }
    }
    if (emptyTrash)
        Confirmation(
            "Empty Trash?",
            "Permanently deletes all ${trash.size} ${if (trash.size == 1) "file" else "files"} in SillyPlayer Trash.",
            "Delete Permanently",
            { emptyTrash = false },
        ) {
            g.task { g.library.emptyTrash() }
        }
    exportPreview?.let { (count, omissions) ->
        Confirmation(
            "Back Up $count ${if (count == 1) "Song" else "Songs"}?",
            if (omissions.isEmpty()) "Choose where to save the ZIP archive."
            else "Unavailable files will be omitted:\n" + omissions.take(15).joinToString("\n"),
            "Create Backup",
            { exportPreview = null },
        ) {
            pickers.backup()
        }
    }
    if (restoreInfo)
        Confirmation(
            tr("settings.backup.restoreLibrary"),
            tr("settings.backup.restoreHelp"),
            "Choose ZIP",
            { restoreInfo = false },
        ) {
            pickers.restore()
        }
    missing?.let { rows ->
        AppModalDialog(
            onDismissRequest = { missing = null },
            title = tr("settings.tools.missingFiles"),
            subtitle = tr(if (rows.size == 1) "common.songs.one" else "common.songs.other", "count" to rows.size),
            icon = "folder-search",
            actions = { ModalPrimaryButton(tr("common.close")) { missing = null } },
        ) {
            LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (rows.isEmpty()) item { Hint(tr("settings.tools.noMissingFiles")) }
                items(rows, key = { it.id }) { track ->
                    ModalOptionRow(
                        title = track.title,
                        subtitle = tr("settings.tools.tapLocate"),
                        icon = "folder",
                        trailingIcon = "chevron-right",
                    ) {
                        pickers.locate(track.id)
                    }
                }
            }
        }
    }
    duplicates?.let { groups -> DuplicateDialog(g, groups) { duplicates = null } }
}

@Composable
private fun DuplicateDialog(g: Graph, groups: List<List<Track>>, onDismiss: () -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    val group = groups.getOrNull(index)
    val engine by g.engine.collectAsStateWithLifecycle()
    val playback by
        (engine?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(dev.sillyplayer.media.PlaybackState()) })
            .collectAsStateWithLifecycle()
    val current = playback.music?.id
    var keep by
        remember(group) {
            mutableStateOf(
                group?.firstOrNull { it.id == current }?.id ?: group?.firstOrNull()?.id ?: ""
            )
        }
    var confirming by remember { mutableStateOf(false) }
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("settings.tools.exactDuplicates"),
        subtitle = if (group != null) tr("settings.tools.groupProgress", "index" to (index + 1), "total" to groups.size) else tr("settings.tools.complete"),
        icon = "files",
        actions = {
            if (group != null) {
                ModalTonalButton(tr("common.skip")) { index++ }
                ModalPrimaryButton(tr("settings.tools.consolidateShort"), icon = "trash-2", danger = true) { confirming = true }
            } else {
                ModalPrimaryButton(tr("common.close")) { onDismiss() }
            }
        },
    ) {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (group == null) Hint(tr("settings.tools.noRemainingDuplicates"))
            else {
                Hint(tr("settings.tools.chooseCopyToKeep"))
                for (track in group) {
                    ModalOptionRow(
                        title = track.title,
                        subtitle = track.uri,
                        icon = "music-2",
                        selected = keep == track.id,
                    ) {
                        if (current == null || group.none { it.id == current }) keep = track.id
                    }
                }
            }
        }
    }
    if (confirming && group != null) {
        val extras = group.size - 1
        Confirmation(
            "Consolidate Duplicates?",
            "Keep the selected song and move $extras extra ${if (extras == 1) "file" else "files"} to Trash.",
            "Consolidate",
            { confirming = false },
        ) {
            g.task { g.library.consolidate(keep, group.filter { it.id != keep }.map { it.id }) }
            index++
        }
    }
}

@Composable
private fun SyncSettings(g: Graph, pickers: Pickers) {
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    val peers by g.sync.peers.collectAsStateWithLifecycle()
    val sync by g.sync.state.collectAsStateWithLifecycle()
    val conflicts by g.sync.conflicts.collectAsStateWithLifecycle()
    val resolution by g.sync.resolutionSummary.collectAsStateWithLifecycle()
    val songGroups = remember(conflicts) { conflicts.filter { it.entity == "tracks" }.groupBy { it.peer } }
    var conflictPage by remember { mutableIntStateOf(0) }
    val lastConflictPage = (conflicts.size - 1).coerceAtLeast(0) / 20
    val visibleConflictPage = conflictPage.coerceIn(0, lastConflictPage)
    val conflictAnchor = remember { BringIntoViewRequester() }
    val pagerScope = rememberCoroutineScope()
    fun turnConflictPage(target: Int) {
        conflictPage = target.coerceIn(0, lastConflictPage)
        pagerScope.launch {
            withFrameNanos { }
            conflictAnchor.bringIntoView()
        }
    }
    LaunchedEffect(conflicts) { conflictPage = conflictPage.coerceAtMost(lastConflictPage) }
    val pending by g.sync.pendingLink.collectAsStateWithLifecycle()
    var link by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var choosingPeerId by rememberSaveable { mutableStateOf<String?>(null) }
    val choosing = choosingPeerId?.let { id -> peers.firstOrNull { it.id == id } }
    var unpair by remember { mutableStateOf<Peer?>(null) }
    LaunchedEffect(pending) { if (pending.isNotBlank()) link = pending }
    val connected by g.sync.connectedPeer.collectAsStateWithLifecycle()
    SettingsCard(
        tr("sync.pairDesktop"),
        if (connected != null) tr("sync.connected")
        else if (peers.isEmpty()) tr("sync.pairFirstHint")
        else "",
        help = tr("sync.pairPhoneHelp"),
    ) {
        if (scanning)
            PairingQrScanner(
                onDismiss = { scanning = false },
                onScanned = { scanned ->
                    scanning = false
                    link = scanned
                    g.sync.pendingLink.value = scanned
                    if (!sync.busy) {
                        g.task {
                            val paired = g.sync.pair(scanned)
                            link = ""
                            choosingPeerId = paired.id
                        }
                    } else {
                        g.message.value = "Sync is already in progress."
                    }
                },
            )
        Input(link, { link = it }, tr("sync.pairingLink"))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsAction(tr("sync.scanQr"), "qr-code", enabled = !sync.busy, primary = true) {
                if (sync.busy) g.message.value = "Sync is already in progress."
                else scanning = true
            }
            SettingsAction(tr("sync.pairDesktop"), "plus", link.isNotBlank() && !sync.busy) {
                g.task {
                    val paired = g.sync.pair(link)
                    link = ""
                    choosingPeerId = paired.id
                }
            }
        }
        if (sync.busy) {
            val transferInfo =
                if (sync.transferred > 0L) {
                    val mb = sync.transferred / (1024.0 * 1024.0)
                    " · ${String.format(Locale.US, "%.1f", mb)} MiB"
                } else ""
            Progress(sync.stage + transferInfo, sync.progress)
            SettingsAction(tr("sync.cancel"), "x", danger = true) { g.sync.cancel() }
        }
        Hint(sync.message)
        if (resolution.message.isNotBlank() && resolution.message != sync.message) Hint(resolution.message)
    }
    for (peer in peers) {
        val peerScope = remember(peer.allMedia, peer.selected) {
            if (peer.allMedia) "Entire library"
            else {
                val parsed = dev.sillyplayer.sync.parseSelectedScope(peer.selected)
                val parts = mutableListOf<String>()
                if (parsed.collectionIds.isNotEmpty())
                    parts += "${parsed.collectionIds.size} ${if (parsed.collectionIds.size == 1) "playlist" else "playlists"}"
                if (parsed.trackIds.isNotEmpty())
                    parts += "${parsed.trackIds.size} ${if (parsed.trackIds.size == 1) "song" else "songs"}"
                if (parts.isEmpty()) "No music selected" else parts.joinToString(" · ")
            }
        }
        SettingsCard(peer.name, "${peer.host} · $peerScope") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsAction(tr("sync.chooseMusic"), "list-music", !sync.busy) { choosingPeerId = peer.id }
                SettingsAction(
                    if (sync.stage == "Paused") tr("sync.resume") else tr("sync.now"),
                    if (sync.stage == "Paused") "play" else "refresh-cw",
                    !sync.busy,
                    primary = true,
                ) {
                    g.sync.start(peer)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SettingsAction(tr("sync.findWifi"), "wifi", !sync.busy) {
                        g.task { g.message.value = g.sync.rediscover(peer) }
                    }
                    HelpButton(tr("sync.findWifiHelp"))
                }
                SettingsAction(tr("sync.unpair"), "link-2-off", !sync.busy, danger = true) { unpair = peer }
            }
        }
    }
    if (conflicts.isNotEmpty()) {
        for ((peerId, group) in songGroups) {
            if (group.size > 1) {
                val peerName = peers.firstOrNull { it.id == peerId }?.name ?: "Desktop"
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${group.size} Song Conflicts · $peerName", fontSize = 14.sp)
                        Hint(tr("sync.songConflictsDesc", "count" to group.size))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SettingsAction("${tr("sync.conflict.keepDesktopAll")} (${group.size})", enabled = !sync.busy, primary = true) {
                                val snapshot = group.toList()
                                g.task {
                                    val result = g.sync.resolveMany(snapshot, false)
                                    g.message.value = result.message
                                }
                            }
                            SettingsAction("${tr("sync.conflict.keepPhoneAll")} (${group.size})", enabled = !sync.busy) {
                                val snapshot = group.toList()
                                g.task {
                                    val result = g.sync.resolveMany(snapshot, true)
                                    g.message.value = result.message
                                }
                            }
                        }
                    }
                }
            }
        }
        val members by g.library.members.collectAsStateWithLifecycle()
        val trackById by g.library.trackById.collectAsStateWithLifecycle()
        val collectionById by g.library.collectionById.collectAsStateWithLifecycle()
        val memberById = remember(members) { members.associateBy { it.id } }
        val first = visibleConflictPage * 20
        val end = minOf(first + 20, conflicts.size)
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(conflictAnchor)) {
            Hint("Showing ${first + 1}–$end of ${conflicts.size} pending changes")
            if (lastConflictPage > 0) Row {
                Action("Previous", enabled = visibleConflictPage > 0) { turnConflictPage(visibleConflictPage - 1) }
                Action("Next", enabled = visibleConflictPage < lastConflictPage) { turnConflictPage(visibleConflictPage + 1) }
            }
        }
        for (conflict in conflicts.subList(first, end)) key(conflict.id) {
            ConflictView(
                g,
                conflict,
                songGroups[conflict.peer].orEmpty(),
                syncBusy = sync.busy,
                trackById = trackById,
                memberById = memberById,
                collectionById = collectionById,
            )
        }
        if (lastConflictPage > 0) Row {
            Action("Previous", enabled = visibleConflictPage > 0) { turnConflictPage(visibleConflictPage - 1) }
            Action("Next", enabled = visibleConflictPage < lastConflictPage) { turnConflictPage(visibleConflictPage + 1) }
        }
    }
    choosing?.let { peer -> SyncScopeDialog(g, peer, pickers) { choosingPeerId = null } }
    unpair?.let { peer ->
        Confirmation(
            tr("sync.unpairName", "name" to peer.name),
            tr("sync.unpairHelp"),
            tr("sync.unpair"),
            { unpair = null },
            danger = true,
            icon = "link-2-off",
        ) {
            g.task { g.sync.unpair(peer) }
        }
    }
}

@Composable
private fun SyncScopeDialog(g: Graph, peer: Peer, pickers: Pickers, onDismiss: () -> Unit) {
    val localTracks by g.library.tracks.collectAsStateWithLifecycle()
    val localCollections by g.library.collections.collectAsStateWithLifecycle()
    val localMembersByCol by g.library.membersByCollection.collectAsStateWithLifecycle()
    val prefs by g.prefs.state.collectAsStateWithLifecycle()
    var all by rememberSaveable(peer.id) { mutableStateOf(peer.allMedia) }
    var syncBlacklist by rememberSaveable(peer.id) { mutableStateOf(prefs.syncShuffleBlacklist) }
    var selected by rememberSaveable(
        peer.id,
        stateSaver = listSaver(save = { it.toList() }, restore = { it.toSet() }),
    ) {
        mutableStateOf(
            runCatching {
                JsonCodec.parseToJsonElement(peer.selected)
                    .jsonArray
                    .map { it.jsonPrimitive.content }
                    .toSet()
            }.getOrDefault(emptySet())
        )
    }
    var query by remember { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf("") }
    var scopeTab by remember { mutableStateOf("All") }
    var catalog by remember { mutableStateOf<dev.sillyplayer.sync.RemoteCatalog?>(null) }
    var loadingCatalog by remember { mutableStateOf(true) }
    var catalogError by remember { mutableStateOf("") }

    LaunchedEffect(peer.id, peer.host) {
        loadingCatalog = true
        catalogError = ""
        try {
            catalog = g.sync.fetchCatalog(peer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            catalogError = e.message ?: "Could not load desktop library"
        } finally {
            loadingCatalog = false
        }
    }
    LaunchedEffect(query) {
        kotlinx.coroutines.delay(140)
        debouncedQuery = query.trim()
    }

    data class ScopeItem(
        val key: String,
        val title: String,
        val subtitle: String,
        val isCollection: Boolean,
        val sourceTag: String,
    )

    val mergedItems by produceState<List<ScopeItem>>(
        emptyList(), localTracks, localCollections, localMembersByCol, catalog, debouncedQuery, scopeTab,
    ) {
        value = withContext(kotlinx.coroutines.Dispatchers.Default) {
            val remote = catalog
            val localColById = localCollections.associateBy { it.id }
            val remoteColById = remote?.collections?.associateBy { it.id }.orEmpty()
            val colIds = LinkedHashSet<String>().apply {
                addAll(remoteColById.keys)
                addAll(localColById.keys)
            }
            val collectionRows = mutableListOf<ScopeItem>()
            if (scopeTab == "All" || scopeTab == "Playlists") {
                for (id in colIds) {
                    val rc = remoteColById[id]
                    val lc = localColById[id]
                    val name = rc?.name ?: lc?.name ?: continue
                    if (debouncedQuery.isNotBlank() && !name.contains(debouncedQuery, true)) continue
                    val count = rc?.trackIds?.size ?: localMembersByCol[id]?.size ?: 0
                    val tag = when {
                        rc != null && lc != null -> "Both"
                        rc != null -> "Desktop"
                        else -> "Phone"
                    }
                    collectionRows += ScopeItem(
                        key = "collection:$id",
                        title = name,
                        subtitle = "$count ${if (count == 1) "song" else "songs"} · $tag",
                        isCollection = true,
                        sourceTag = tag,
                    )
                }
                collectionRows.sortBy { it.title.lowercase(Locale.ROOT) }
            }

            val localTrackById = localTracks.associateBy { it.id }
            val remoteTrackById = remote?.tracks?.associateBy { it.id }.orEmpty()
            val trackIds = LinkedHashSet<String>().apply {
                addAll(remoteTrackById.keys)
                addAll(localTrackById.keys)
            }
            val trackRows = mutableListOf<ScopeItem>()
            if (scopeTab == "All" || scopeTab == "Songs") {
                for (id in trackIds) {
                    val rt = remoteTrackById[id]
                    val lt = localTrackById[id]
                    val title = rt?.title ?: lt?.title ?: continue
                    val artist = rt?.artist ?: lt?.artist ?: ""
                    if (debouncedQuery.isNotBlank() &&
                        !title.contains(debouncedQuery, true) &&
                        !artist.contains(debouncedQuery, true)) continue
                    val tag = when {
                        rt != null && lt != null && lt.available -> "Both"
                        rt != null -> "Desktop"
                        else -> "Phone"
                    }
                    trackRows += ScopeItem(
                        key = "track:$id",
                        title = title,
                        subtitle = if (artist.isNotBlank()) "$artist · $tag" else tag,
                        isCollection = false,
                        sourceTag = tag,
                    )
                }
            }
            collectionRows + trackRows
        }
    }

    val selectedCount = selected.size
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("sync.musicToSync"),
        subtitle = tr("sync.musicToSyncDesc"),
        icon = "refresh-cw",
        actions = {
            ModalTonalButton(tr("common.cancel"), onClick = onDismiss)
            ModalPrimaryButton(tr("sync.saveAndSync"), icon = "check", enabled = all || selected.isNotEmpty()) {
                g.task {
                    g.prefs.update { it.copy(syncShuffleBlacklist = syncBlacklist) }
                    g.sync.scope(peer, all, selected)
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        onDismiss()
                        if (g.prefs.state.value.musicDir.isBlank())
                            pickers.folder("sync:" + peer.id)
                        else g.sync.start(peer)
                    }
                }
            }
        },
    ) {
        ModalSectionCard {
            Choice(tr("sync.entireLibrary"), all) { all = it }
            Hint(tr("sync.entireLibraryHint"))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Choice(tr("sync.shuffleBlacklist"), syncBlacklist, tr("sync.shuffleBlacklistHelp")) { syncBlacklist = it }
        }
        if (!all) {
            if (loadingCatalog) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Hint(tr("sync.loadingLibrary", "name" to peer.name))
                }
            } else if (catalogError.isNotBlank()) {
                Hint(tr("sync.phoneOnly", "error" to catalogError))
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (tabName in listOf("All", "Playlists", "Songs")) {
                    FilterChip(
                        selected = scopeTab == tabName,
                        onClick = { scopeTab = tabName },
                        label = { Text(tabName, fontSize = 12.sp) },
                    )
                }
                Spacer(Modifier.weight(1f))
                if (selectedCount > 0) {
                    TextButton(onClick = { selected = emptySet() }) {
                        Text("Clear ($selectedCount)", fontSize = 12.sp)
                    }
                }
            }
            SearchBarField(query, { query = it }, tr("sync.searchSongsOrPlaylists"))
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                if (!loadingCatalog && mergedItems.isEmpty()) {
                    item { Hint(tr("sync.noMatches")) }
                }
                items(
                    mergedItems,
                    key = { it.key },
                    contentType = { if (it.isCollection) "collection" else "track" },
                ) { item ->
                    val checked = item.key in selected
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                selected = if (checked) selected - item.key else selected + item.key
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { on ->
                                selected = if (on) selected + item.key else selected - item.key
                            },
                        )
                        Glyph(
                            if (item.isCollection) "list-music" else "music-2",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                            Text(
                                item.subtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BackupRestorePrompt(g: Graph) {
    val restorePreview by g.backup.approval.collectAsStateWithLifecycle()
    restorePreview?.let { preview ->
        Confirmation(
            "Restore ${preview.first} ${if (preview.first == 1) "Song" else "Songs"}?",
            "Verified archive · ${preview.second/(1024*1024)} MiB. Merges into your music folder without replacing existing edits.",
            "Merge Library",
            { g.backup.confirmRestore(false) },
        ) {
            g.backup.confirmRestore(true)
        }
    }
}

@Composable
fun SyncReviewPrompt(g: Graph) {
    val conflicts by g.sync.conflicts.collectAsStateWithLifecycle()
    val syncBusy by g.sync.busy.collectAsStateWithLifecycle()
    val resolvingChoices by g.sync.resolvingChoices.collectAsStateWithLifecycle()
    val deferred = remember { mutableStateListOf<String>() }
    val songGroups = remember(conflicts) { conflicts.filter { it.entity == "tracks" }.groupBy { it.peer } }
    val conflict = conflicts.firstOrNull { it.id !in deferred }
    if (resolvingChoices) {
        val sync by g.sync.state.collectAsStateWithLifecycle()
        AppModalDialog(
            onDismissRequest = {},
            title = tr("sync.applyingChoices"),
            icon = "refresh-cw",
            dismissible = false,
            actions = { ModalTonalButton(tr("common.cancel"), "x") { g.sync.cancel() } },
        ) {
            ModalSectionCard { Progress(sync.stage, sync.progress) }
        }
    }
    if (conflict != null && !syncBusy) {
        val sameDesktopSongs = songGroups[conflict.peer].orEmpty()
        var bulk by remember(conflict.id, conflict.revision) { mutableStateOf<List<SyncConflict>?>(null) }
        var applying by remember(conflict.id, conflict.revision) { mutableStateOf(false) }
        fun choose(usePhone: Boolean) {
            if (applying) return
            applying = true
            val snapshot = bulk
            bulk = null
            g.task {
                try {
                    if (snapshot != null) {
                        val result = g.sync.resolveMany(snapshot, usePhone)
                        g.message.value = result.message
                    } else g.sync.resolve(conflict, usePhone)
                } finally {
                    applying = false
                }
            }
        }
        val countSuffix = bulk?.size?.let { " ($it)" }.orEmpty()
        // keep choice buttons pinned in the fixed modal footer so users never have to scroll to pick a version
        AppModalDialog(
            onDismissRequest = { deferred.add(conflict.id) },
            title = tr("sync.conflict.title"),
            subtitle = if (conflicts.size > 1) tr("sync.remaining", "count" to conflicts.size) else tr("sync.conflictReview"),
            icon = "refresh-cw",
            actions = {
                TextButton(
                    onClick = { deferred.add(conflict.id) },
                    enabled = !syncBusy && !applying,
                ) {
                    Text(tr("common.later"), maxLines = 1)
                }
                ModalTonalButton(
                    "${tr("sync.conflict.keepPhone")}$countSuffix",
                    enabled = !syncBusy && !applying,
                ) { choose(true) }
                ModalPrimaryButton(
                    "${tr("sync.conflict.keepDesktop")}$countSuffix",
                    enabled = !syncBusy && !applying,
                ) { choose(false) }
            },
        ) {
            val members by g.library.members.collectAsStateWithLifecycle()
            val trackById by g.library.trackById.collectAsStateWithLifecycle()
            val collectionById by g.library.collectionById.collectAsStateWithLifecycle()
            val memberById = remember(members) { members.associateBy { it.id } }
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ConflictView(
                    g,
                    conflict,
                    sameDesktopSongs,
                    syncBusy = syncBusy || applying,
                    trackById = trackById,
                    memberById = memberById,
                    collectionById = collectionById,
                    showActions = false,
                    externalBulk = bulk,
                    onExternalBulkChange = { bulk = it },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConflictView(
    g: Graph,
    conflict: SyncConflict,
    sameDesktopSongs: List<SyncConflict>,
    syncBusy: Boolean,
    trackById: Map<String, Track>,
    memberById: Map<String, Member>,
    collectionById: Map<String, dev.sillyplayer.data.Collection>,
    showActions: Boolean = true,
    externalBulk: List<SyncConflict>? = null,
    onExternalBulkChange: ((List<SyncConflict>?) -> Unit)? = null,
) {
    var localBulk by remember(conflict.id, conflict.revision) { mutableStateOf<List<SyncConflict>?>(null) }
    val bulk = if (onExternalBulkChange != null) externalBulk else localBulk
    val setBulk: (List<SyncConflict>?) -> Unit = onExternalBulkChange ?: { localBulk = it }
    var applying by remember(conflict.id, conflict.revision) { mutableStateOf(false) }
    fun choose(usePhone: Boolean) {
        if (applying) return
        applying = true
        val snapshot = bulk
        setBulk(null)
        g.task {
            try {
                if (snapshot != null) {
                    val result = g.sync.resolveMany(snapshot, usePhone)
                    g.message.value = result.message
                } else g.sync.resolve(conflict, usePhone)
            } finally {
                applying = false
            }
        }
    }
    // memoize conflict json parsing so sync progress updates dont reparse json on the main thread
    val parsed =
        remember(conflict.id, conflict.revision, conflict.local, conflict.remote, conflict.fields) {
            val desktop = runCatching { conflict.local?.let { JsonCodec.parseToJsonElement(it) } }.getOrNull()
            val phone = runCatching { conflict.remote?.let { JsonCodec.parseToJsonElement(it) } }.getOrNull()
            val fields =
                runCatching {
                        JsonCodec.parseToJsonElement(conflict.fields).jsonArray.map { it.jsonPrimitive.content }
                    }
                    .getOrDefault(emptyList())
            val fallbackTitle =
                runCatching {
                        (phone as? JsonObject ?: desktop as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull
                    }
                    .getOrNull()
            Triple(desktop, phone, fields to fallbackTitle)
        }
    val desktop = parsed.first
    val phone = parsed.second
    val fields = parsed.third.first
    val title =
        trackById[conflict.key]?.title
            ?: collectionById[conflict.key]?.name
            ?: parsed.third.second
            ?: "Library change"
    val body: @Composable ColumnScope.() -> Unit = {
        Text(
            title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (showActions) {
            val count = bulk?.size?.let { " ($it)" }.orEmpty()
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsAction("${tr("sync.conflict.keepDesktop")}$count", enabled = !syncBusy && !applying, primary = true) { choose(false) }
                SettingsAction("${tr("sync.conflict.keepPhone")}$count", enabled = !syncBusy && !applying) { choose(true) }
            }
        }
        if (conflict.entity == "tracks" && (sameDesktopSongs.size > 1 || bulk != null)) {
            Choice("Apply to All ${bulk?.size ?: sameDesktopSongs.size} Songs", bulk != null) { checked ->
                setBulk(if (checked) sameDesktopSongs.toList() else null)
            }
        }
        for (field in fields) {
            val label =
                mapOf(
                    "volumePercent" to "Song Volume",
                    "audioHash" to "Audio File",
                    "artHash" to "Artwork",
                    "position" to "Playlist Order",
                    "entries" to "Playlist Order",
                    "deletion" to "Removal",
                    "speed" to "Playback Speed",
                    "nightcore" to "Nightcore / Daycore",
                )[field] ?: field.replaceFirstChar { it.uppercase() }
            fun display(value: JsonElement?): String {
                if (value == null || value == JsonNull) return "Removed"
                val obj = value as? JsonObject ?: return value.toString().trim('"')
                if (field == "entries")
                    return (obj[field] as? JsonArray)?.joinToString(" → ") { id ->
                        (id as? JsonPrimitive)?.contentOrNull?.let { memberById[it]?.track }?.let { trackById[it]?.title }
                            ?: "Removed song"
                    } ?: "Unchanged"
                if (field in listOf("audioHash", "artHash")) return "Changed"
                return obj[field]?.toString()?.trim('"') ?: "Unchanged"
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(8.dp)) {
                        Text(
                            "$label · Desktop",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(display(desktop), fontSize = 12.sp)
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(8.dp)) {
                        Text(
                            "$label · Phone",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(display(phone), fontSize = 12.sp)
                    }
                }
            }
        }
        Hint(tr("sync.conflict.note"))
    }
    if (showActions) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = body)
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), content = body)
    }
}

private data class ArtistPlayGroup(
    val key: String,
    val name: String,
    val tracks: List<Track>,
    val totalPlays: Long,
    val cover: String,
)

private data class StatisticsSnapshot(
    val counts: Map<String, Long> = emptyMap(),
    val ordered: List<Track> = emptyList(),
    val artistGroups: List<ArtistPlayGroup> = emptyList(),
)

@Composable
fun StatisticsScreen(g: Graph, onPlay: (Track, List<Track>) -> Unit) {
    val tracks by g.library.tracks.collectAsStateWithLifecycle()
    val counters by g.dao.observeCounters().collectAsStateWithLifecycle(emptyList())
    val plays by g.dao.observePlays().collectAsStateWithLifecycle(emptyList())
    var period by remember { mutableStateOf("week") }
    var artists by remember { mutableStateOf(false) }
    var insightsOpen by remember { mutableStateOf(false) }
    var exact by remember { mutableStateOf(false) }
    val milliseconds = remember(counters) { counters.sumOf { it.milliseconds } }
    val minutes = milliseconds / 60000
    val compact =
        when {
            minutes >= 1440 -> "${minutes / 1440}d ${minutes / 60 % 24}h"
            minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
            else -> "${minutes}m"
        }
    // compute insights off the main thread and only when the section is expanded
    val insightsState by
        produceState<ListeningInsights?>(null, insightsOpen, period, plays, counters, tracks) {
            if (!insightsOpen) return@produceState
            value =
                withContext(kotlinx.coroutines.Dispatchers.Default) {
                    computeListeningInsights(period, plays, counters, tracks)
                }
        }
    val stats by
        produceState(StatisticsSnapshot(), tracks, counters, plays, period) {
            value =
                withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val counts =
                        if (period == "all")
                            counters.groupBy { it.track }.mapValues { it.value.sumOf { c -> c.plays } }
                        else {
                            val cal = java.util.Calendar.getInstance().apply {
                                set(java.util.Calendar.HOUR_OF_DAY, 0)
                                set(java.util.Calendar.MINUTE, 0)
                                set(java.util.Calendar.SECOND, 0)
                                set(java.util.Calendar.MILLISECOND, 0)
                            }
                            // use calendar days instead of raw 86400s math so DST switches match insights buckets
                            val cutoff =
                                when (period) {
                                    "day" -> cal.timeInMillis
                                    "week" -> {
                                        cal.add(java.util.Calendar.DAY_OF_YEAR, -6)
                                        cal.timeInMillis
                                    }
                                    else -> {
                                        cal.add(java.util.Calendar.DAY_OF_YEAR, -29)
                                        cal.timeInMillis
                                    }
                                }
                            plays
                                .filter { it.playedAt >= cutoff }
                                .groupingBy { it.track }
                                .eachCount()
                                .mapValues { it.value.toLong() }
                        }
                    val ordered =
                        tracks.filter { (counts[it.id] ?: 0L) > 0L }.sortedByDescending { counts[it.id] ?: 0L }
                    val buckets = LinkedHashMap<String, Pair<String, MutableList<Track>>>()
                    for (track in ordered) {
                        for (artistName in splitArtists(track.artist)) {
                            val key = artistName.lowercase(Locale.ROOT)
                            val entry = buckets.getOrPut(key) { artistName to mutableListOf() }
                            entry.second += track
                        }
                    }
                    val artistGroups =
                        buckets.entries
                            .map { (key, entry) ->
                                val list = entry.second.toList()
                                ArtistPlayGroup(
                                    key = key,
                                    name = entry.first,
                                    tracks = list,
                                    totalPlays = list.sumOf { counts[it.id] ?: 0L },
                                    cover = list.firstOrNull { it.art.isNotBlank() }?.art ?: "",
                                )
                            }
                            .sortedByDescending { it.totalPlays }
                    StatisticsSnapshot(counts, ordered, artistGroups)
                }
        }
    val counts = stats.counts
    val ordered = stats.ordered
    val artistGroups = stats.artistGroups
    val insights = insightsState
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item(contentType = "header") {
            val dayLabel = tr("me.period.day")
            val weekLabel = tr("me.period.week")
            val monthLabel = tr("me.period.month")
            val allLabel = tr("me.period.all")
            val songsLabel = tr("music.tab.songs")
            val artistsLabel = tr("music.tab.artists")
            Section(tr("nav.me"))
            Text(
                tr("me.listened", "time" to compact),
                Modifier.clickable { exact = true }.padding(vertical = 8.dp),
                fontSize = 28.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                PickMenu(
                    period,
                    listOf("day", "week", "month", "all"),
                    label = {
                        when (it) {
                            "day" -> dayLabel
                            "week" -> weekLabel
                            "month" -> monthLabel
                            else -> allLabel
                        }
                    },
                ) {
                    period = it
                }
                PickMenu(
                    if (artists) "Artists" else "Songs",
                    listOf("Songs", "Artists"),
                    label = { if (it == "Artists") artistsLabel else songsLabel },
                ) {
                    artists = it == "Artists"
                }
                Spacer(Modifier.weight(1f))
                Action(
                    if (insightsOpen) tr("me.hideInsights") else tr("me.insights"),
                    if (insightsOpen) "chevron-up" else "chevron-down",
                ) {
                    insightsOpen = !insightsOpen
                }
            }
            if (insightsOpen && insights != null) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InsightCard(
                    label = tr("me.mostHeardArtist"),
                    value = insights.topArtistName,
                    sub =
                        if (insights.topArtistPlays > 0)
                            tr(if (insights.topArtistPlays == 1L) "common.plays.one" else "common.plays.other", "count" to insights.topArtistPlays)
                        else tr("me.noPlays"),
                    modifier = Modifier.weight(1f),
                )
                InsightCard(
                    label = tr("me.playsActivity"),
                    value = tr(if (insights.totalPlays == 1L) "common.plays.one" else "common.plays.other", "count" to insights.totalPlays),
                    sub =
                        if (period == "day")
                            tr(if (insights.uniqueArtists == 1) "me.dayStreak.one" else "me.dayStreak.other", "count" to insights.uniqueArtists, "streak" to insights.streakDays)
                        else
                            tr(if (insights.activeDays == 1) "me.activeDaysStreak.one" else "me.activeDaysStreak.other", "count" to insights.activeDays, "streak" to insights.streakDays),
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InsightCard(
                    label = tr("me.topSong"),
                    value = insights.topTrackTitle,
                    sub =
                        if (insights.topTrackPlays > 0)
                            tr(if (insights.topTrackPlays == 1L) "common.plays.one" else "common.plays.other", "count" to insights.topTrackPlays)
                        else tr("me.noPlays"),
                    modifier = Modifier.weight(1f),
                )
                InsightCard(
                    label = tr("me.peakListening"),
                    value = insights.peakSummary,
                    sub = tr(if (insights.uniqueSongs == 1) "me.uniqueSongs.one" else "me.uniqueSongs.other", "count" to insights.uniqueSongs),
                    modifier = Modifier.weight(1f),
                )
            }
            if (insights.buckets.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                insights.chartTitle,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (insights.maxBucket > 0)
                                    tr("me.peak", "plays" to tr(if (insights.maxBucket == 1) "common.plays.one" else "common.plays.other", "count" to insights.maxBucket))
                                else tr("me.noPlays"),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        val chartFontScale = LocalDensity.current.fontScale
                        Row(
                            Modifier.fillMaxWidth().height((76f + (chartFontScale - 1f).coerceAtLeast(0f) * 28f).dp),
                            horizontalArrangement =
                                Arrangement.spacedBy(if (insights.buckets.size > 10) 2.dp else 6.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            for (bucket in insights.buckets) {
                                val fraction =
                                    if (insights.maxBucket > 0)
                                        bucket.count.toFloat() / insights.maxBucket.toFloat()
                                    else 0f
                                Column(
                                    Modifier.weight(1f).fillMaxHeight(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Bottom,
                                ) {
                                    Box(
                                        Modifier.weight(1f).fillMaxWidth(),
                                        contentAlignment = Alignment.BottomCenter,
                                    ) {
                                        Box(
                                            Modifier.fillMaxWidth(
                                                    if (insights.buckets.size > 10) 0.85f else 0.55f
                                                )
                                                .fillMaxHeight(
                                                    if (bucket.count > 0) fraction.coerceAtLeast(0.08f)
                                                    else 0.04f
                                                )
                                                .background(
                                                    if (bucket.count > 0) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.outlineVariant,
                                                    MaterialTheme.shapes.extraSmall,
                                                )
                                        )
                                    }
                                    if (insights.buckets.size <= 10 || bucket.label.isNotEmpty()) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            bucket.label,
                                            fontSize = 9.sp,
                                            maxLines = 1,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (artists) {
            items(artistGroups, key = { it.key }, contentType = { "artist" }) { group ->
                val count = group.totalPlays
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { onPlay(group.tracks.first(), group.tracks) }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(group.cover)
                    Spacer(Modifier.width(12.dp))
                    Text(group.name, Modifier.weight(1f))
                    Hint(tr(if (count == 1L) "common.plays.one" else "common.plays.other", "count" to count))
                }
            }
        } else {
            items(ordered, key = { it.id }, contentType = { "track" }) { track ->
                val count = counts[track.id] ?: 0L
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { onPlay(track, ordered) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(track.art)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 14.sp,
                        )
                        Hint(track.artist)
                    }
                    Hint(tr(if (count == 1L) "common.plays.one" else "common.plays.other", "count" to count))
                }
            }
        }
        if (ordered.isEmpty())
            item(contentType = "empty") { Hint(tr("me.empty")) }
    }
    if (exact)
        AppModalDialog(
            onDismissRequest = { exact = false },
            title = tr("me.exactListeningTime"),
            icon = "clock",
            actions = { ModalPrimaryButton(tr("common.close")) { exact = false } },
        ) {
            ModalSectionCard {
                Text("${minutes / 60}h ${minutes % 60}m", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
}

@Composable
private fun InsightCard(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier,
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                sub,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LicensesDialog(g: Graph, onDismiss: () -> Unit) {
    var selected by remember { mutableStateOf("NOTICE.md") }
    val names = remember { g.context.assets.list("licenses").orEmpty().sorted() }
    val text by
        produceState("", selected) {
            value =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    g.context.assets.open("licenses/$selected").bufferedReader().use {
                        it.readText()
                    }
                }
        }
    AppModalDialog(
        onDismissRequest = onDismiss,
        title = tr("settings.about.thirdParty"),
        icon = "info",
        actions = { ModalPrimaryButton(tr("common.close")) { onDismiss() } },
    ) {
        PickMenu(selected, names) { selected = it }
        ModalSectionCard {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(text, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeveloperSettings(g: Graph) {
    val resetting by g.resetting.collectAsStateWithLifecycle()
    val syncBusy by g.sync.busy.collectAsStateWithLifecycle()
    val backup by g.backup.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var confirming by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var removeFiles by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    val diag by produceState<Map<String, String>>(emptyMap(), refreshTick) {
        value = g.diagnosticsSnapshot()
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("settings.about.devDiagnostics"), Modifier.weight(1f), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                IconAction("refresh-cw", tr("common.refresh")) { refreshTick++ }
            }
            if (diag.isNotEmpty()) {
                Text("${diag["version"]} · ${diag["os"]}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("RAM: ${diag["memory"]}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Library: ${diag["library"]}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Audio: ${diag["audio"]}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Sync: ${diag["sync"]}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val scan = diag["scanDetail"].orEmpty()
                if (scan.isNotBlank()) Text("Last scan: $scan", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    val copiedLabel = tr("settings.about.diagnosticsCopied")
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsAction(tr("settings.about.copyDiagnostics"), "copy") {
            val report = buildString {
                appendLine("SillyPlayer Android Diagnostics (tokens redacted)")
                appendLine("Version: ${diag["version"].orEmpty()}")
                appendLine("OS: ${diag["os"].orEmpty()}")
                appendLine("Memory: ${diag["memory"].orEmpty()}")
                appendLine("Library: ${diag["library"].orEmpty()}")
                appendLine("Audio: ${diag["audio"].orEmpty()}")
                appendLine("Sync: ${diag["sync"].orEmpty()}")
                appendLine("Last Scan: ${diag["scanDetail"].orEmpty().ifBlank { "none" }}")
            }
            clipboard.setText(AnnotatedString(report))
            g.message.value = copiedLabel
        }
        SettingsAction(tr("settings.about.trimMemory"), "sparkles") {
            g.trimMemory()
            refreshTick++
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Hint(tr("settings.about.resetPhoneDesc"))
    SettingsAction(tr("settings.about.resetPhone"), "trash-2", !resetting && !syncBusy && !backup.busy, danger = true) {
        text = ""
        removeFiles = false
        confirming = true
    }
    if (confirming)
        AppModalDialog(
            onDismissRequest = { confirming = false },
            title = tr("settings.about.resetPhoneTitle"),
            icon = "trash-2",
            danger = true,
            actions = {
                ModalTonalButton(tr("common.cancel")) { confirming = false }
                ModalPrimaryButton(tr("settings.about.resetPhone"), "trash-2", text == "RESET", danger = true) {
                    confirming = false
                    g.task { g.developer.reset(removeFiles) }
                }
            },
        ) {
            Text(
                tr("settings.about.resetPhoneConfirmDesc"),
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Choice(tr("settings.about.resetDesktopCache"), removeFiles) {
                removeFiles = it
            }
            Input(text, { text = it }, tr("settings.about.typeReset"))
        }
    if (resetting)
        AppModalDialog(
            onDismissRequest = {},
            title = tr("settings.about.resettingPhone"),
            icon = "rotate-ccw",
            dismissible = false,
        ) {
            ModalSectionCard { Progress(tr("settings.about.clearingLocalRecords")) }
        }
}

private data class ShuffleEntry(val value: String, val title: String, val detail: String, val art: String)

@Composable
private fun ShuffleBlacklist(
    g: Graph,
    artists: Boolean,
    saved: List<String>,
    dismiss: () -> Unit,
    save: (List<String>) -> Unit,
) {
    val tracks by g.library.tracks.collectAsStateWithLifecycle()
    val unavailable = tr("common.unavailable")
    fun key(value: String) = if (artists) value.lowercase() else value
    var selected by rememberSaveable(artists) { mutableStateOf<List<String>>(ArrayList(saved)) }
    val checked = remember(selected) { selected.associateBy(::key) }
    var query by rememberSaveable(artists) { mutableStateOf("") }
    val entries by produceState<List<ShuffleEntry>>(emptyList(), artists, tracks, saved, unavailable) {
        val snapshot = tracks
        value = withContext(kotlinx.coroutines.Dispatchers.Default) {
            val pool = linkedMapOf<String, ShuffleEntry>()
            for (track in snapshot) {
                if (artists) {
                    for (name in splitArtists(track.artist)) {
                        if (!name.equals("Unknown artist", true))
                            pool.putIfAbsent(key(name), ShuffleEntry(name, name, "", track.art))
                    }
                } else pool[track.id] = ShuffleEntry(track.id, track.title, track.artist, track.art)
            }
            val first = saved.distinctBy(::key).map { pool.remove(key(it)) ?: ShuffleEntry(it, it, unavailable, "") }
            first + if (artists) pool.values.sortedBy { key(it.title) } else pool.values
        }
    }
    val filtered = remember(query, entries) {
        if (query.isBlank()) entries
        else entries.filter { it.title.contains(query, true) || it.detail.contains(query, true) }
    }
    AppModalDialog(
        onDismissRequest = dismiss,
        title = tr(if (artists) "settings.shuffle.artists" else "settings.shuffle.songs"),
        compact = true,
        actions = {
            ModalTonalButton(tr("common.cancel"), onClick = dismiss)
            ModalPrimaryButton(tr("common.save")) { save(selected) }
        },
    ) {
        SearchBarField(query, { query = it }, tr(if (artists) "music.search.artists" else "music.search.library"))
        if (filtered.isEmpty()) Hint(tr("settings.shuffle.empty"))
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 280.dp)) {
            items(filtered, key = { key(it.value) }) { entry ->
                val existing = checked[key(entry.value)]
                MusicPickerRow(entry.title, entry.detail, entry.art, existing != null) {
                    selected = ArrayList(if (existing != null) selected - existing else selected + entry.value)
                }
            }
        }
        TextButton({ selected = ArrayList() }, enabled = selected.isNotEmpty()) {
            Text("${tr("common.clearAll")} (${selected.size})")
        }
    }
}
