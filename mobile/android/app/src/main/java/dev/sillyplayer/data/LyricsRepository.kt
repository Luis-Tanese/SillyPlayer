package dev.sillyplayer.data

import dev.sillyplayer.BuildConfig
import dev.sillyplayer.Graph
import dev.sillyplayer.media.NativeMedia
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

data class LyricLine(val timeMs: Int, val text: String)

data class ParsedLyrics(
    val lines: List<LyricLine> = emptyList(),
    val synced: Boolean = false,
    val tagOffsetMs: Int = 0,
    val lengthMs: Int = 0,
    val plainText: String = "",
)

data class LyricsSearchItem(
    val id: Int,
    val trackName: String,
    val artistName: String,
    val albumName: String,
    val duration: Double,
    val synced: Boolean,
    val syncedLyrics: String,
    val plainLyrics: String,
)

data class LyricsUiState(
    val trackId: String = "",
    val lines: List<LyricLine> = emptyList(),
    val rawText: String = "",
    val synced: Boolean = false,
    val tagOffsetMs: Int = 0,
    val offsetMs: Int = 0,
    val source: String = "",
    val picked: Boolean = false,
    val suppressed: Boolean = false,
    val loading: Boolean = false,
    val status: String = "",
    val error: String = "",
    val searchResults: List<LyricsSearchItem> = emptyList(),
    val searching: Boolean = false,
    val searchError: String = "",
) {
    val hasLyrics: Boolean get() = lines.isNotEmpty()
}

object LyricsParser {
    private const val MIN_OFFSET_MS = -30000
    private const val MAX_OFFSET_MS = 30000
    private val lineStampRx = Regex("""^\s*\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")
    private val offsetRx = Regex("""^\s*\[offset:\s*([+-]?\d+)\s*]\s*$""", RegexOption.IGNORE_CASE)
    private val lengthRx = Regex("""^\s*\[length:\s*(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\s*]\s*$""", RegexOption.IGNORE_CASE)
    private val metaRx = Regex("""^\s*\[[a-z]{2,12}:[^\]]*]\s*$""", RegexOption.IGNORE_CASE)
    private val stampRx = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val wordStampRx = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
    private val creditRx = Regex(
        """^(?:synced|lyrics|composed|written|produced|arranged|translated|timed)\s+by\b|^作词\s*[:：]|^作曲\s*[:：]|^编曲\s*[:：]""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseTimeMs(m: String, s: String, f: String): Int {
        val ms =
            when (f.length) {
                0 -> 0
                1 -> (f.toIntOrNull() ?: 0) * 100
                2 -> (f.toIntOrNull() ?: 0) * 10
                else -> f.take(3).toIntOrNull() ?: 0
            }
        return (m.toIntOrNull() ?: 0) * 60000 + (s.toIntOrNull() ?: 0) * 1000 + ms
    }

    fun looksSynced(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val lines = trimmed.split('\n')
        var matched = 0
        for (l in lines) {
            if (lineStampRx.containsMatchIn(l)) {
                if (++matched >= 2) return true
            }
        }
        return matched == 1 && lines.size <= 3
    }

    fun parse(text: String, trackDurationSec: Double = 0.0): ParsedLyrics {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ParsedLyrics()

        val synced = looksSynced(normalized)
        val plainParts = mutableListOf<String>()
        if (!synced) {
            val lines =
                normalized.split('\n').mapNotNull { raw ->
                    val body = raw.trim()
                    if (creditRx.containsMatchIn(body)) null
                    else {
                        if (body.isNotEmpty()) plainParts += body
                        LyricLine(0, body)
                    }
                }
            return ParsedLyrics(lines = lines, synced = false, plainText = plainParts.joinToString("\n"))
        }

        var tagOffset = 0
        var lengthMs = 0
        val out = mutableListOf<LyricLine>()
        for (raw in normalized.split('\n')) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            offsetRx.matchEntire(trimmed)?.let {
                tagOffset = (it.groupValues[1].toIntOrNull() ?: 0).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
                continue
            }
            lengthRx.matchEntire(trimmed)?.let {
                lengthMs = parseTimeMs(it.groupValues[1], it.groupValues[2], it.groupValues[3])
                continue
            }
            val times = mutableListOf<Int>()
            var lastEnd = 0
            for (m in stampRx.findAll(trimmed)) {
                if (m.range.first > lastEnd && trimmed.substring(lastEnd, m.range.first).isNotBlank()) break
                times += parseTimeMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                lastEnd = m.range.last + 1
            }
            if (times.isEmpty()) {
                if (metaRx.matches(trimmed)) continue
                continue
            }
            val body = trimmed.substring(lastEnd).replace(wordStampRx, "").trim()
            if (creditRx.containsMatchIn(body)) continue
            for (t in times) out += LyricLine(t, body)
            if (body.isNotEmpty()) plainParts += body
        }
        out.sortBy { it.timeMs }
        // scale timestamps proportionally when lrc [length:] differs >3% for sped-up/nightcore tracks
        val fitted =
            if (lengthMs > 10000 && trackDurationSec > 10.0) {
                val ratio = (trackDurationSec * 1000.0) / lengthMs.toDouble()
                if (abs(ratio - 1.0) > 0.03 && ratio in 0.4..2.5) {
                    out.map { it.copy(timeMs = (it.timeMs * ratio).roundToInt()) }
                } else out
            } else out

        return ParsedLyrics(
            lines = fitted,
            synced = true,
            tagOffsetMs = tagOffset,
            lengthMs = lengthMs,
            plainText = plainParts.joinToString("\n"),
        )
    }

    fun timelineMisfit(parsed: ParsedLyrics, trackDurationSec: Double): Double {
        if (!parsed.synced || parsed.lines.isEmpty() || trackDurationSec <= 1.0) return 1.0
        val lastSec = parsed.lines.last().timeMs / 1000.0
        return abs(lastSec - trackDurationSec) / trackDurationSec
    }

    fun isPlausible(parsed: ParsedLyrics, trackDurationSec: Double): Boolean {
        if (parsed.lines.isEmpty()) return false
        if (!parsed.synced || trackDurationSec < 30.0) return true
        val lastSec = parsed.lines.last().timeMs / 1000.0
        return lastSec >= trackDurationSec * 0.40 && lastSec <= trackDurationSec + 15.0
    }

    fun findActiveLine(lines: List<LyricLine>, synced: Boolean, positionMs: Long, totalOffsetMs: Int): Int {
        if (!synced || lines.isEmpty()) return -1
        val effective = positionMs - totalOffsetMs
        var lo = 0
        var hi = lines.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= effective + 35L) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}

class LyricsRepository(private val g: Graph) {
    private val _state = MutableStateFlow(LyricsUiState())
    val state: StateFlow<LyricsUiState> = _state.asStateFlow()

    private val fetchGen = AtomicLong(0)
    private val offsetGen = AtomicLong(0)
    private val offsetSeqByTrack = ConcurrentHashMap<String, Long>()
    private val offsetMutex = Mutex()
    private var fetchJob: Job? = null
    private var searchJob: Job? = null
    @Volatile private var rateLimitedUntilMs = 0L
    @Volatile private var currentTrack: Track? = null

    private val userAgent = "SillyPlayer/${BuildConfig.VERSION_NAME} (https://github.com/Luis-Tanese/SillyPlayer)"
    private val negativeCacheTtlMs = 7L * 24 * 60 * 60 * 1000
    private val maxResponseBytes = 2 * 1024 * 1024

    init {
        g.scope.launch {
            g.prefs.state
                .map { it.privateMode }
                .distinctUntilChanged()
                .collect { enabled ->
                    if (enabled) {
                        fetchGen.incrementAndGet()
                        fetchJob?.cancel()
                        searchJob?.cancel()
                        _state.update {
                            it.copy(
                                loading = false,
                                searching = false,
                                searchResults = emptyList(),
                                status = if (it.loading) "" else it.status,
                                searchError = if (it.searching) "Private mode is enabled" else it.searchError,
                            )
                        }
                    }
                }
        }
    }

    fun loadForTrack(track: Track?, forceOnline: Boolean = false) {
        val gen = fetchGen.incrementAndGet()
        currentTrack = track
        fetchJob?.cancel()
        if (track == null || track.id.isBlank()) {
            _state.value = LyricsUiState()
            return
        }
        val trackChanged = _state.value.trackId != track.id
        if (trackChanged) {
            // reset synchronously so nudgeOffset never reads the previous track's offset
            _state.value = LyricsUiState(trackId = track.id)
        }
        val startOffsetGen = offsetGen.get()
        fetchJob =
            g.scope.launch {
                val existing = g.dao.lyrics(track.id)
                if (gen != fetchGen.get() || currentTrack?.id != track.id) return@launch
                if (trackChanged) {
                    val offsetUnchanged = offsetGen.get() == startOffsetGen
                    _state.update {
                        if (it.trackId != track.id) it
                        else it.copy(
                            offsetMs = if (offsetUnchanged) (existing?.offsetMs ?: 0) else it.offsetMs,
                            picked = existing?.picked ?: false,
                            suppressed = existing?.suppressed ?: false,
                        )
                    }
                }

                if (!forceOnline) {
                    if (existing != null && existing.lyrics.isNotBlank()) {
                        val offset = if (offsetGen.get() == startOffsetGen) existing.offsetMs else _state.value.offsetMs
                        applyLoaded(track, existing.lyrics, existing.source, offset, existing.picked, existing.suppressed, gen)
                        return@launch
                    }
                    // check embedded tags on demand if local uri is available
                    val embedded = readEmbedded(track)
                    if (gen != fetchGen.get() || currentTrack?.id != track.id) return@launch
                    if (embedded.isNotBlank()) {
                        val parsed = LyricsParser.parse(embedded, track.duration)
                        val offset = if (offsetGen.get() == startOffsetGen) (existing?.offsetMs ?: 0) else _state.value.offsetMs
                        val row =
                            TrackLyrics(
                                track = track.id,
                                lyrics = embedded,
                                isSynced = parsed.synced,
                                source = "embedded",
                                offsetMs = offset,
                                picked = existing?.picked ?: false,
                                suppressed = existing?.suppressed ?: false,
                                fetchedAt = System.currentTimeMillis(),
                                updatedAt = System.currentTimeMillis(),
                            )
                        persist(row)
                        applyLoaded(track, row.lyrics, row.source, row.offsetMs, row.picked, row.suppressed, gen)
                        return@launch
                    }
                    if (existing?.suppressed == true || existing?.picked == true) return@launch
                    val prefs = g.prefs.state.value
                    if (!prefs.autoFetchLyrics || prefs.privateMode) return@launch
                    val now = System.currentTimeMillis()
                    if (existing != null && existing.fetchedAt > 0L && (now - existing.fetchedAt) < negativeCacheTtlMs) {
                        _state.update {
                            if (it.trackId != track.id) it
                            else it.copy(loading = false, status = "No lyrics found", error = "")
                        }
                        return@launch
                    }
                } else {
                    if (g.prefs.state.value.privateMode) {
                        _state.update {
                            if (it.trackId != track.id) it
                            else it.copy(loading = false, error = "Private mode is enabled")
                        }
                        return@launch
                    }
                }

                fetchOnline(track, forceOnline, gen, existing)
            }
    }

    fun reloadCurrent() {
        val track = currentTrack ?: return
        val gen = fetchGen.get()
        g.scope.launch {
            val row = g.dao.lyrics(track.id)
            if (gen != fetchGen.get() || currentTrack?.id != track.id) return@launch
            if (row == null) _state.update {
                if (it.trackId != track.id) it
                else it.copy(lines = emptyList(), rawText = "", synced = false, source = "", picked = false, suppressed = false, offsetMs = 0)
            }
            else applyLoaded(track, row.lyrics, row.source, row.offsetMs, row.picked, row.suppressed, gen)
        }
    }

    fun refresh() {
        val track = currentTrack ?: return
        loadForTrack(track, forceOnline = true)
    }

    fun setOffsetMs(ms: Int) {
        val track = currentTrack ?: return
        val clamped = ms.coerceIn(-30000, 30000)
        val seq = offsetGen.incrementAndGet()
        offsetSeqByTrack[track.id] = seq
        _state.update { if (it.trackId != track.id) it else it.copy(offsetMs = clamped) }
        g.scope.launch {
            offsetMutex.withLock {
                if (offsetSeqByTrack[track.id] != seq) return@withLock
                val cur = g.dao.lyrics(track.id) ?: TrackLyrics(track = track.id)
                persist(cur.copy(offsetMs = clamped, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    fun nudgeOffset(deltaMs: Int) {
        val track = currentTrack ?: return
        val base = if (_state.value.trackId == track.id) _state.value.offsetMs else 0
        setOffsetMs(base + deltaMs)
    }

    fun calibrateLineNow(index: Int, positionMs: Long) {
        val st = _state.value
        val line = st.lines.getOrNull(index) ?: return
        if (!st.synced) return
        setOffsetMs((positionMs - (line.timeMs + st.tagOffsetMs)).toInt())
    }

    fun searchOnline(query: String, artist: String = "") {
        if (g.prefs.state.value.privateMode) {
            _state.update { it.copy(searching = false, searchError = "Private mode is enabled") }
            return
        }
        val q = query.trim()
        val a = artist.trim()
        if (q.isEmpty() && a.isEmpty()) return
        searchJob?.cancel()
        searchJob =
            g.scope.launch {
                _state.update { it.copy(searching = true, searchError = "", searchResults = emptyList()) }
                try {
                    val builder = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
                    if (a.isNotEmpty()) {
                        builder.addQueryParameter("track_name", q)
                        builder.addQueryParameter("artist_name", a)
                    } else {
                        builder.addQueryParameter("q", q)
                    }
                    val body = getJson(builder.build().toString())
                    if (g.prefs.state.value.privateMode) {
                        _state.update { it.copy(searching = false, searchResults = emptyList(), searchError = "Private mode is enabled") }
                        return@launch
                    }
                    val arr = JsonCodec.parseToJsonElement(body).jsonArray
                    val items =
                        arr.mapNotNull { el ->
                            val o = el.jsonObject
                            val synced = o["syncedLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            val plain = o["plainLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            if (synced.isEmpty() && plain.isEmpty()) null
                            else LyricsSearchItem(
                                id = o["id"]?.jsonPrimitive?.intOrNull ?: 0,
                                trackName = o["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                artistName = o["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                albumName = o["albumName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                duration = o["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                                synced = synced.isNotEmpty(),
                                syncedLyrics = synced,
                                plainLyrics = plain,
                            )
                        }
                    _state.update {
                        it.copy(
                            searching = false,
                            searchResults = items,
                            searchError = if (items.isEmpty()) "No matching lyrics found" else "",
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update { it.copy(searching = false, searchError = e.message ?: "Search failed") }
                }
            }
    }

    fun clearSearch() {
        searchJob?.cancel()
        _state.update { it.copy(searching = false, searchError = "", searchResults = emptyList()) }
    }

    fun pickSearchResult(index: Int) {
        val track = currentTrack ?: return
        val item = _state.value.searchResults.getOrNull(index) ?: return
        val text = item.syncedLyrics.ifBlank { item.plainLyrics }
        if (text.isBlank()) return
        val gen = fetchGen.incrementAndGet()
        offsetSeqByTrack[track.id] = offsetGen.incrementAndGet()
        fetchJob?.cancel()
        g.scope.launch {
            val parsed = LyricsParser.parse(text, track.duration)
            val now = System.currentTimeMillis()
            val row =
                TrackLyrics(
                    track = track.id,
                    lyrics = text,
                    isSynced = parsed.synced,
                    source = "lrclib",
                    offsetMs = 0,
                    picked = true,
                    suppressed = false,
                    fetchedAt = now,
                    updatedAt = now,
                )
            offsetMutex.withLock { persist(row) }
            applyLoaded(track, text, "lrclib", 0, true, false, gen)
        }
    }

    fun saveManualLyrics(text: String) {
        val track = currentTrack ?: return
        val trimmed = text.trim()
        val gen = fetchGen.incrementAndGet()
        fetchJob?.cancel()
        val initialOffset = if (_state.value.trackId == track.id) _state.value.offsetMs else 0
        offsetSeqByTrack[track.id] = offsetGen.incrementAndGet()
        g.scope.launch {
            val parsed = LyricsParser.parse(trimmed, track.duration)
            val now = System.currentTimeMillis()
            val row =
                TrackLyrics(
                    track = track.id,
                    lyrics = trimmed,
                    isSynced = parsed.synced,
                    source = if (trimmed.isEmpty()) "" else "manual",
                    offsetMs = initialOffset,
                    picked = trimmed.isNotEmpty(),
                    suppressed = false,
                    fetchedAt = now,
                    updatedAt = now,
                )
            offsetMutex.withLock { persist(row) }
            applyLoaded(track, row.lyrics, row.source, row.offsetMs, row.picked, false, gen)
        }
    }

    fun clearLyrics(suppressAuto: Boolean = false) {
        val track = currentTrack ?: return
        val gen = fetchGen.incrementAndGet()
        offsetSeqByTrack[track.id] = offsetGen.incrementAndGet()
        fetchJob?.cancel()
        g.scope.launch {
            val now = System.currentTimeMillis()
            val row =
                TrackLyrics(
                    track = track.id,
                    lyrics = "",
                    isSynced = false,
                    source = "",
                    offsetMs = 0,
                    picked = false,
                    suppressed = suppressAuto,
                    fetchedAt = now,
                    updatedAt = now,
                )
            offsetMutex.withLock { persist(row) }
            applyLoaded(track, "", "", 0, false, suppressAuto, gen)
        }
    }

    fun setSuppressed(suppress: Boolean) {
        val track = currentTrack ?: return
        fetchGen.incrementAndGet()
        fetchJob?.cancel()
        _state.update {
            if (it.trackId != track.id) it
            else it.copy(suppressed = suppress, loading = false, status = if (it.loading) "" else it.status)
        }
        g.scope.launch {
            offsetMutex.withLock {
                val cur = g.dao.lyrics(track.id) ?: TrackLyrics(track = track.id)
                persist(cur.copy(suppressed = suppress, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    private suspend fun persist(row: TrackLyrics) {
        g.dao.putLyrics(row)
        g.library.journal("lyrics", row.track, JsonCodec.encodeToJsonElement(row))
    }

    private fun applyLoaded(
        track: Track,
        text: String,
        source: String,
        offsetMs: Int,
        picked: Boolean,
        suppressed: Boolean,
        expectedGen: Long,
    ) {
        if (expectedGen != fetchGen.get() || currentTrack?.id != track.id) return
        val parsed = LyricsParser.parse(text, track.duration)
        _state.update {
            if (it.trackId != track.id) it
            else it.copy(
                trackId = track.id,
                lines = parsed.lines,
                rawText = text,
                synced = parsed.synced,
                tagOffsetMs = parsed.tagOffsetMs,
                offsetMs = offsetMs.coerceIn(-30000, 30000),
                source = source,
                picked = picked,
                suppressed = suppressed,
                loading = false,
                status = "",
                error = "",
            )
        }
    }

    private fun readEmbedded(track: Track): String {
        if (track.uri.isBlank()) return ""
        return runCatching {
            g.context.contentResolver.openFileDescriptor(android.net.Uri.parse(track.uri), "r")?.use { pfd ->
                val raw = NativeMedia.tags(pfd.fd, track.fileName.ifBlank { "audio" })
                val obj = JsonCodec.parseToJsonElement(raw).jsonObject
                obj["lyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            }.orEmpty()
        }.getOrDefault("")
    }

    private suspend fun fetchOnline(track: Track, force: Boolean, gen: Long, existing: TrackLyrics?) {
        try {
            if (gen != fetchGen.get() || currentTrack?.id != track.id) return
            val now = System.currentTimeMillis()
            if (!force && rateLimitedUntilMs > now) {
                _state.update {
                    if (it.trackId != track.id) it
                    else it.copy(loading = false, status = "Lyrics lookup paused briefly (rate limit)")
                }
                return
            }
            val title = cleanSongTitle(track.title).trim()
            if (title.isEmpty()) return
            val artist =
                track.artist.trim()
                    .takeUnless { it.equals("Unknown artist", true) }
                    ?.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
                    ?.trim()
                    .orEmpty()

            _state.update {
                if (it.trackId != track.id) it
                else it.copy(loading = true, status = "Looking up lyrics…", error = "")
            }

            var chosen = ""
            if (artist.isNotEmpty()) {
                val b =
                    "https://lrclib.net/api/get".toHttpUrl().newBuilder()
                        .addQueryParameter("track_name", title)
                        .addQueryParameter("artist_name", artist)
                if (track.album.isNotBlank()) b.addQueryParameter("album_name", track.album.trim())
                if (track.duration > 1.0) b.addQueryParameter("duration", track.duration.roundToInt().toString())
                runCatching { getJson(b.build().toString()) }
                    .onFailure { if (it is CancellationException) throw it }
                    .onSuccess { body ->
                        val o = JsonCodec.parseToJsonElement(body).jsonObject
                        val synced = o["syncedLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val plain = o["plainLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val candidate = synced.ifBlank { plain }
                        if (candidate.isNotBlank() && LyricsParser.isPlausible(LyricsParser.parse(candidate, track.duration), track.duration))
                            chosen = candidate
                    }
            }

            currentCoroutineContext().ensureActive()
            val prefsBeforeSearch = g.prefs.state.value
            if (gen != fetchGen.get() || currentTrack?.id != track.id) return
            if (prefsBeforeSearch.privateMode || (!force && !prefsBeforeSearch.autoFetchLyrics)) {
                _state.update {
                    if (it.trackId != track.id) it
                    else it.copy(
                        loading = false,
                        status = "",
                        error = if (prefsBeforeSearch.privateMode) "Private mode is enabled" else "",
                    )
                }
                return
            }

            if (chosen.isBlank() && System.currentTimeMillis() >= rateLimitedUntilMs) {
                val b = "https://lrclib.net/api/search".toHttpUrl().newBuilder().addQueryParameter("track_name", title)
                if (artist.isNotEmpty()) b.addQueryParameter("artist_name", artist)
                val body = getJson(b.build().toString())
                val arr = JsonCodec.parseToJsonElement(body).jsonArray
                var bestSynced = ""
                var bestSyncedScore = Double.MAX_VALUE
                var bestPlain = ""
                var bestPlainDiff = Double.MAX_VALUE
                val normTarget = normalizeTitle(title)

                for (el in arr) {
                    val o = el.jsonObject
                    val candTitle = o["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (!roughlyMatches(normTarget, normalizeTitle(candTitle))) continue
                    val candDur = o["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    val durDiff = if (track.duration > 1.0 && candDur > 1.0) abs(candDur - track.duration) else 0.0
                    if (track.duration >= 30.0 && candDur >= 30.0 && durDiff > 15.0) continue

                    val synced = o["syncedLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (synced.isNotEmpty()) {
                        val parsed = LyricsParser.parse(synced, track.duration)
                        if (LyricsParser.isPlausible(parsed, track.duration)) {
                            val score = LyricsParser.timelineMisfit(parsed, track.duration) + durDiff * 0.01
                            if (score < bestSyncedScore) {
                                bestSyncedScore = score
                                bestSynced = synced
                            }
                        }
                    }
                    val plain = o["plainLyrics"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (plain.isNotEmpty() && durDiff < bestPlainDiff) {
                        bestPlainDiff = durDiff
                        bestPlain = plain
                    }
                }
                chosen = bestSynced.ifBlank { bestPlain }
            }

            currentCoroutineContext().ensureActive()
            val prefsBeforePersist = g.prefs.state.value
            if (gen != fetchGen.get() || currentTrack?.id != track.id) return
            if (prefsBeforePersist.privateMode || (!force && !prefsBeforePersist.autoFetchLyrics)) {
                _state.update {
                    if (it.trackId != track.id) it
                    else it.copy(
                        loading = false,
                        status = "",
                        error = if (prefsBeforePersist.privateMode) "Private mode is enabled" else "",
                    )
                }
                return
            }

            val ts = System.currentTimeMillis()
            if (chosen.isNotBlank()) {
                val parsed = LyricsParser.parse(chosen, track.duration)
                val savedRow =
                    offsetMutex.withLock {
                        if (gen != fetchGen.get() || currentTrack?.id != track.id) return@withLock null
                        val currentOffset =
                            if (_state.value.trackId == track.id) _state.value.offsetMs
                            else (g.dao.lyrics(track.id)?.offsetMs ?: existing?.offsetMs ?: 0)
                        val row =
                            TrackLyrics(
                                track = track.id,
                                lyrics = chosen,
                                isSynced = parsed.synced,
                                source = "lrclib",
                                offsetMs = currentOffset,
                                picked = false,
                                suppressed = false,
                                fetchedAt = ts,
                                updatedAt = ts,
                            )
                        persist(row)
                        row
                    } ?: return
                applyLoaded(track, chosen, "lrclib", savedRow.offsetMs, false, false, gen)
            } else {
                // never wipe existing or user-picked lyrics when an online lookup misses
                val latest =
                    offsetMutex.withLock {
                        if (gen != fetchGen.get() || currentTrack?.id != track.id) return@withLock null
                        val dbRow = g.dao.lyrics(track.id) ?: existing
                        val hasExisting = dbRow != null && (dbRow.lyrics.isNotBlank() || dbRow.picked)
                        if (hasExisting) {
                            true
                        } else {
                            val currentOffset =
                                if (_state.value.trackId == track.id) _state.value.offsetMs
                                else (dbRow?.offsetMs ?: 0)
                            val row = TrackLyrics(track = track.id, offsetMs = currentOffset, fetchedAt = ts, updatedAt = ts)
                            persist(row)
                            false
                        }
                    } ?: return
                _state.update {
                    if (it.trackId != track.id) it
                    else it.copy(
                        loading = false,
                        status = if (latest) "No newer lyrics found" else "No lyrics found",
                        error = "",
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == fetchGen.get() && currentTrack?.id == track.id)
                _state.update {
                    if (it.trackId != track.id) it
                    else it.copy(loading = false, status = "", error = e.message ?: "Could not fetch lyrics")
                }
        }
    }

    private fun getJson(url: String): String {
        val req =
            Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .build()
        g.online.http.newCall(req).execute().use { resp ->
            if (resp.code == 429) {
                val retrySec = resp.header("Retry-After")?.trim()?.toIntOrNull()?.coerceIn(5, 300) ?: 30
                rateLimitedUntilMs = System.currentTimeMillis() + retrySec * 1000L
                error("LRCLIB rate limit hit; try again shortly")
            }
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            require(bytes.size <= maxResponseBytes) { "Lyrics response too large" }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun normalizeTitle(raw: String): String =
        cleanSongTitle(raw).lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    private fun roughlyMatches(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b || a.contains(b) || b.contains(a)) return true
        val wa = a.split(' ').filter { it.isNotEmpty() }
        val wb = b.split(' ').filter { it.isNotEmpty() }.toSet()
        val common = wa.count { it in wb }
        return common > 0 && (common * 2.0) / (wa.size + wb.size) >= 0.5
    }
}
