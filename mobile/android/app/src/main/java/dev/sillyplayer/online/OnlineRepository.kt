package dev.sillyplayer.online

import android.net.Uri
import androidx.room.withTransaction
import androidx.work.*
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

private val audioExtensions = setOf("mp3", "flac", "ogg", "opus", "wav", "m4a", "aac", "webm")

private fun audioSuffix(url: String) =
    Uri.parse(url).lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase()

fun provider(url: String): String {
    val trimmed = url.trim()
    if (trimmed.startsWith("spotify:", ignoreCase = true)) return "spotify"
    val u = Uri.parse(trimmed)
    if (u.scheme?.lowercase() !in listOf("http", "https") || u.host.isNullOrBlank() || u.userInfo != null) return "invalid"
    return when (u.host?.lowercase()) {
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtu.be" -> "youtube"
        "soundcloud.com",
        "www.soundcloud.com",
        "m.soundcloud.com",
        "on.soundcloud.com" -> "soundcloud"
        "open.spotify.com",
        "play.spotify.com",
        "spotify.link",
        "spoti.fi" -> "spotify"
        else -> "direct"
    }
}

private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
private val youtubeVideoIdRegex = Regex("^[A-Za-z0-9_-]{11}$")
private val youtubeListIdRegex = Regex("^[A-Za-z0-9_-]{2,200}$")

// canonicalize youtube music and share links so tracking params dont interfere with playlist extraction
internal fun normalizeYoutubeCollectionUrl(raw: String): String {
    val parsed = raw.trim().toHttpUrlOrNull() ?: return raw.trim()
    val host = parsed.host.lowercase()
    if (host !in youtubeHosts) return raw.trim()
    val list = parsed.queryParameter("list")?.trim().orEmpty()
    if (!youtubeListIdRegex.matches(list)) return raw.trim()
    val path = parsed.encodedPath.trimEnd('/').ifEmpty { "/" }
    if (host != "youtu.be" && path != "/watch" && path != "/playlist") return raw.trim()
    val video = if (host == "youtu.be") parsed.pathSegments.firstOrNull().orEmpty() else parsed.queryParameter("v").orEmpty()
    val isSeedMix = youtubeVideoIdRegex.matches(video) && list.startsWith("RD")
    return if (isSeedMix) {
        "https://www.youtube.com/watch".toHttpUrl().newBuilder()
            .addQueryParameter("v", video)
            .addQueryParameter("list", list)
            .build()
            .toString()
    } else {
        "https://www.youtube.com/playlist".toHttpUrl().newBuilder()
            .addQueryParameter("list", list)
            .build()
            .toString()
    }
}

internal fun selectAudioOrNull(streams: List<AudioStream>): AudioStream? =
    streams.filter { it.isUrl && it.content.isNotBlank() }
        .maxWithOrNull(compareBy<AudioStream> { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .thenBy { it.averageBitrate })

internal fun selectAudio(streams: List<AudioStream>): AudioStream =
    selectAudioOrNull(streams)
        ?: error("No accessible audio stream is available; the content may require authentication")

data class SearchState(
    val query: String = "",
    val rows: List<Source> = emptyList(),
    val loading: Boolean = false,
    val message: String = "",
    val more: Boolean = false,
)

data class CollectionState(
    val url: String = "",
    val title: String = "",
    val rows: List<Source> = emptyList(),
    val selected: Set<Int> = emptySet(),
    val loading: Boolean = false,
    val more: Boolean = false,
    val message: String = "",
)

class OnlineRepository(private val g: Graph) {
    val http =
        OkHttpClient.Builder()
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 48; maxRequestsPerHost = 16 })
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    val searches =
        MutableStateFlow(
            mapOf(
                "youtube" to SearchState(),
                "soundcloud" to SearchState(),
                "spotify" to SearchState(),
                "direct" to SearchState(),
            )
        )
    val collection = MutableStateFlow<CollectionState?>(null)
    val jobs = g.dao.observeJobs().stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyList())
    val history = g.dao.observeSearches().stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyList())
    val resolving = MutableStateFlow(false)
    val opened = MutableStateFlow<Source?>(null)
    private var lastSource: Source? = null
    private val pages = mutableMapOf<String, Page?>()
    private var collectionPage: Page? = null
    private val requests = mutableMapOf<String, Job>()
    private var playbackRequest: Job? = null
    private var requestedVideo = false
    private var collectionRequest: Job? = null
    private val cache = StreamCache()
    private val transport = ExtractorTransport(http)
    internal val innerTube = YouTubeInnerTube(http)
    private val catalogue = Mutex()
    private val jobDurations = java.util.concurrent.ConcurrentHashMap<String, Double>()

    fun jobDuration(id: String): Double = jobDurations[id] ?: 0.0
    fun clearJobDuration(id: String) { jobDurations.remove(id) }

    @Volatile private var newPipeReady = false

    init {
        g.task {
            val wm = WorkManager.getInstance(g.context)
            for (job in g.dao.jobs()) {
                if (job.state in listOf("Active", "Resolving", "Post-processing")) {
                    g.dao.putJob(
                        job.copy(state = "Interrupted", error = "Interrupted; retry to continue")
                    )
                } else if (job.state == "Queued") {
                    // recover orphaned queued rows when WorkManager has no live work for them
                    val active = withContext(Dispatchers.IO) {
                        runCatching {
                            wm.getWorkInfosForUniqueWork("download:" + job.id).get()
                                .any { !it.state.isFinished }
                        }.getOrDefault(false)
                    }
                    if (!active) schedule(job.id)
                }
            }
        }
    }

    private fun ensureNewPipe() {
        if (newPipeReady) return
        synchronized(this) {
            if (!newPipeReady) {
                NewPipe.init(transport)
                newPipeReady = true
            }
        }
    }

    private fun service(provider: String): StreamingService {
        ensureNewPipe()
        return NewPipe.getService(if (provider == "soundcloud") "SoundCloud" else "YouTube")
    }

    private fun row(item: StreamInfoItem, provider: String) =
        Source(
            provider,
            id = Uri.parse(item.url).getQueryParameter("v") ?: item.url,
            title = item.name,
            uploader = item.uploaderName ?: "",
            url = item.url,
            thumbnail = sourceThumbnail(
                item.thumbnails.filter { it.url.isNotBlank() }
                    .minByOrNull { if (it.width in 240..640) 0 else if (it.width > 0) kotlin.math.abs(it.width - 480) else 10000 }?.url.orEmpty(),
                if (provider == "youtube") (Uri.parse(item.url).getQueryParameter("v") ?: Uri.parse(item.url).lastPathSegment).orEmpty() else "",
            ),
            duration = item.duration.toDouble(),
            playable =
                item.streamType !in listOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM),
            reason =
                if (item.streamType in listOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM))
                    "Live streams are unsupported"
                else "",
        )

    private fun set(provider: String, block: (SearchState) -> SearchState) {
        searches.update { it + (provider to block(it[provider] ?: SearchState())) }
    }

    fun search(provider: String, query: String, more: Boolean = false) {
        requests.remove(provider)?.cancel()
        set(provider) { it.copy(loading = false) }
        requests[provider] =
            g.scope.launch(Dispatchers.Main.immediate) {
                val q = query.trim()
                if (q.isEmpty()) {
                    set(provider) { SearchState() }
                    return@launch
                }
                if (q.startsWith("http://") || q.startsWith("https://") || q.startsWith("spotify:", ignoreCase = true)) {
                    val detected = dev.sillyplayer.online.provider(q)
                    if (detected == "invalid") {
                        g.message.value = "Use an HTTP or HTTPS link"
                        return@launch
                    }
                    if (detected == "spotify") {
                        loadCollection(q)
                        return@launch
                    }
                    if (
                        detected == "youtube" &&
                            !Uri.parse(q).getQueryParameter("list").isNullOrBlank()
                    ) {
                        loadCollection(normalizeYoutubeCollectionUrl(q))
                        return@launch
                    }
                    play(
                        Source(
                            detected,
                            url = q,
                            title = Uri.parse(q).lastPathSegment ?: "Audio",
                        )
                    )
                    return@launch
                }
                if (provider == "spotify") {
                    loadCollection(q)
                    return@launch
                }
                if (provider == "direct") {
                    g.message.value = "Use an HTTP or HTTPS link"
                    return@launch
                }
                if (provider == "youtube") innerTube.warmUp(g.scope)
                val previous = searches.value[provider] ?: SearchState()
                set(provider) {
                    if (more) it.copy(loading = true, message = "")
                    else SearchState(q, loading = true)
                }
                try {
                    val next = pages[provider].takeIf { more && previous.query == q }
                    val page =
                        transport.lookup {
                            val filter = if (provider == "youtube") "videos" else "tracks"
                            val extractor = service(provider).getSearchExtractor(q, listOf(filter), "")
                            if (next != null) extractor.getPage(next)
                            else {
                                extractor.fetchPage()
                                extractor.initialPage
                            }
                        }
                    ensureActive()
                    val rows =
                        page.items.filterIsInstance<StreamInfoItem>().map { row(it, provider) }
                    pages[provider] = page.nextPage
                    g.dao.putSearch(Search(provider, q))
                    set(provider) {
                        SearchState(
                            q,
                            ((if (more) previous.rows else emptyList()) + rows).take(500),
                            false,
                            if (rows.isEmpty()) "No results" else "",
                            Page.isValid(page.nextPage) &&
                                ((if (more) previous.rows.size else 0) + rows.size) < 500,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    g.errorLog.record("search", e)
                    set(provider) {
                        it.copy(loading = false, message = e.message ?: "Search failed")
                    }
                }
            }
    }

    suspend fun resolve(
        source: Source,
        refresh: Boolean = false,
        video: Boolean = false,
        skipInnerTube: Boolean = false,
    ): Stream {
        if (refresh && source.provider == "youtube" && !skipInnerTube) {
            innerTube.invalidateVisitor()
        }
        return cache.resolve(source.url, video, refresh || skipInnerTube) {
            extract(source, video, skipInnerTube)
        }
    }

    private suspend fun extract(source: Source, video: Boolean, skipInnerTube: Boolean = false): Stream =
        transport.lookup {
            require(provider(source.url) != "invalid") { "Use an HTTP or HTTPS link" }
            if (source.provider == "direct") {
                val request = okhttp3.Request.Builder().url(source.url).head().build()
                fun probe(request: okhttp3.Request) = transport.withResponse(request) {
                    it.code to it.header("Content-Type").orEmpty().substringBefore(';')
                }
                val head = probe(request)
                val (code, mime) = if (head.first == 405 || head.first == 501)
                    probe(request.newBuilder().get().header("Range", "bytes=0-0").build())
                else head
                require(code in 200..299) { "HTTP $code" }
                require(
                    mime.startsWith("audio/") ||
                        audioSuffix(source.url) in audioExtensions
                ) {
                    "This link does not identify a supported audio file"
                }
                return@lookup Stream(
                    source,
                    source.url,
                    mime,
                    audioSuffix(source.url).takeIf { it.length in 1..5 } ?: "audio",
                )
            }
            if (source.provider == "youtube" && !video && !skipInnerTube) {
                // try direct innertube first (visionos, ios_producer, hls, ipv4) so playback and downloads resolve fast without js
                innerTube.extractAudio(source, transport)?.let { return@lookup it }
            }
            val extractor = service(source.provider).getStreamExtractor(source.url)
            try {
                extractor.fetchPage()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // newpipe v0.27.1 only queries visionos for youtube, which returns UNPLAYABLE on made-for-kids videos
                if (source.provider == "youtube") {
                    if (video) {
                        innerTube.extractVideoHls(source, transport)?.let { return@lookup it }
                    } else if (skipInnerTube) {
                        innerTube.extractAudio(source, transport, skipVisionOs = true)?.let { return@lookup it }
                    }
                }
                throw e
            }
            require(
                extractor.streamType !in
                    listOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM)
            ) {
                "Live streams are unsupported"
            }
            val actual =
                source.copy(
                    id = extractor.id,
                    title = extractor.name,
                    uploader = extractor.uploaderName,
                    url = extractor.url,
                    thumbnail =
                        sourceThumbnail(extractor.thumbnails.filter { it.url.isNotBlank() }
                            .minByOrNull { kotlin.math.abs(it.width - 480) }?.url ?: source.thumbnail,
                            if (source.provider == "youtube") extractor.id else ""),
                    duration = extractor.length.toDouble(),
                )
            if (video) {
                require(source.provider == "youtube") { "Video playback is available for YouTube" }
                val selected =
                    extractor.videoStreams
                        .filter {
                            it.isUrl &&
                                !it.isVideoOnly &&
                                it.deliveryMethod ==
                                    org.schabi.newpipe.extractor.stream.DeliveryMethod
                                        .PROGRESSIVE_HTTP &&
                                it.format?.suffix == "mp4"
                        }
                        .maxByOrNull {
                            it.resolution.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0
                        }
                if (selected != null) {
                    return@lookup Stream(
                        actual,
                        selected.content,
                        "video/mp4",
                        "mp4",
                        headers = mapOf("User-Agent" to "Mozilla/5.0"),
                        expires = streamExpiry(selected.content),
                    )
                }
                innerTube.extractVideoHls(actual, transport)?.let { return@lookup it }
                error(
                    "No accessible combined MP4 video stream is available. Audio may still be available."
                )
            }
            fun userAgentForYouTubeStream(url: String, isHls: Boolean): String =
                when {
                    url.contains("c=IOS_PRODUCER") -> IOS_PRODUCER_USER_AGENT
                    isHls || url.contains("c=VISIONOS") || url.contains("manifest.googlevideo.com") -> VISIONOS_USER_AGENT
                    url.contains("c=IOS") -> IOS_USER_AGENT
                    else -> EXTRACTOR_USER_AGENT
                }
            fun probePlayableUrl(url: String, userAgent: String): Boolean {
                val family = extractSignedIpFamily(url)
                val probeClient =
                    http.newBuilder()
                        .connectTimeout(4, TimeUnit.SECONDS)
                        .readTimeout(4, TimeUnit.SECONDS)
                        .writeTimeout(4, TimeUnit.SECONDS)
                        .callTimeout(5, TimeUnit.SECONDS)
                        .retryOnConnectionFailure(true)
                        .apply { if (family != 0) dns(GoogleVideoFamilyDns { family }) }
                        .build()
                val headReq =
                    okhttp3.Request.Builder()
                        .url(url)
                        .head()
                        .header("User-Agent", userAgent)
                        .header("Accept-Encoding", "identity")
                        .build()
                val headCode =
                    runCatching { transport.withResponse(headReq, probeClient) { it.code } }.getOrNull()
                if (headCode != null && headCode in 200..299) return true
                if (headCode == 405 || headCode == 501) {
                    val rangeReq =
                        headReq.newBuilder().get().header("Range", "bytes=0-1023").build()
                    val rangeCode =
                        runCatching { transport.withResponse(rangeReq, probeClient) { it.code } }.getOrNull()
                    return rangeCode != null && rangeCode in 200..299
                }
                return false
            }

            val orderedAudio =
                extractor.audioStreams
                    .filter { it.isUrl && it.content.isNotBlank() }
                    .distinctBy { it.content }
                    .sortedWith(
                        compareByDescending<AudioStream> { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                            .thenByDescending { it.averageBitrate }
                    )
            // verify youtube fallback candidates before handing them to exoplayer so 403 streams get skipped cleanly
            var verifiedHlsUrl: String? = null
            val audio =
                if (source.provider == "youtube") {
                    orderedAudio.firstOrNull { candidate ->
                        val isHls = candidate.deliveryMethod == DeliveryMethod.HLS
                        val ua = userAgentForYouTubeStream(candidate.content, isHls)
                        if (isHls) {
                            verifiedHlsUrl = innerTube.resolvePlayableHls(candidate.content, ua, transport, 5_000L)
                            verifiedHlsUrl != null
                        } else {
                            probePlayableUrl(candidate.content, ua)
                        }
                    }
                } else {
                    orderedAudio.firstOrNull()
                }
            if (audio != null) {
                val isHls = audio.deliveryMethod == DeliveryMethod.HLS
                val ua = if (source.provider == "youtube") userAgentForYouTubeStream(audio.content, isHls) else EXTRACTOR_USER_AGENT
                return@lookup Stream(
                    actual,
                    if (isHls) (verifiedHlsUrl ?: audio.content) else audio.content,
                    audio.format?.mimeType?.takeIf { it.isNotBlank() }
                        ?: if (isHls) "application/x-mpegURL" else "",
                    (audio.format?.suffix ?: "m4a").replace("webma", "webm"),
                    audio.averageBitrate,
                    mapOf("User-Agent" to ua),
                    streamExpiry(audio.content),
                    delivery = audio.deliveryMethod.name,
                )
            }
            // fall back to verified audio-only hls playlist or combined progressive stream when standalone audio streams fail
            val hls = runCatching { extractor.hlsUrl.orEmpty() }.getOrDefault("")
            if (hls.startsWith("https://") || hls.startsWith("http://")) {
                val usableHls =
                    if (source.provider == "youtube") innerTube.resolvePlayableHls(hls, VISIONOS_USER_AGENT, transport, 5_000L)
                    else hls
                if (usableHls != null) {
                    return@lookup Stream(
                        actual,
                        usableHls,
                        "application/x-mpegURL",
                        "m4a",
                        0,
                        mapOf("User-Agent" to VISIONOS_USER_AGENT),
                        streamExpiry(usableHls),
                        delivery = "HLS",
                    )
                }
            }
            val combinedCandidates =
                extractor.videoStreams
                    .filter {
                        it.isUrl &&
                            !it.isVideoOnly &&
                            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                            it.content.isNotBlank()
                    }
                    .distinctBy { it.content }
                    .sortedByDescending { it.resolution.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
            val combined =
                if (source.provider == "youtube") {
                    combinedCandidates.firstOrNull {
                        probePlayableUrl(it.content, userAgentForYouTubeStream(it.content, false))
                    }
                } else {
                    combinedCandidates.firstOrNull()
                }
            if (combined != null) {
                val ua = if (source.provider == "youtube") userAgentForYouTubeStream(combined.content, false) else EXTRACTOR_USER_AGENT
                return@lookup Stream(
                    actual,
                    combined.content,
                    combined.format?.mimeType?.takeIf { it.isNotBlank() } ?: "video/mp4",
                    combined.format?.suffix?.takeIf { it.isNotBlank() } ?: "mp4",
                    0,
                    mapOf("User-Agent" to ua),
                    streamExpiry(combined.content),
                    delivery = combined.deliveryMethod.name,
                )
            }
            // when a playback retry skipped innertube and newpipe yielded nothing usable, still try ios_producer before giving up
            if (source.provider == "youtube" && skipInnerTube) {
                innerTube.extractAudio(actual, transport, skipVisionOs = true)?.let { return@lookup it }
            }
            error("No accessible audio stream is available; the content may require authentication")
        }

    private fun streamExpiry(url: String): Long {
        val now = System.currentTimeMillis()
        val seconds = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull() ?: return now + 30_000
        return minOf(now + 300_000, seconds.coerceIn(0, Long.MAX_VALUE / 1000) * 1000 - 60_000)
    }

    fun play(
        source: Source,
        video: Boolean = false,
        refresh: Boolean = false,
        startPosition: Long = 0L,
        openView: Boolean = true,
        skipInnerTube: Boolean = false,
    ) {
        playbackRequest?.cancel()
        if (openView) opened.value = source
        lastSource = source
        requestedVideo = video
        if (startPosition <= 0L) g.engine.value?.leaveBrowse()
        resolving.value = true
        playbackRequest =
            g.scope.launch(Dispatchers.Main.immediate) {
                try {
                    val directSuffix = audioSuffix(source.url)
                    val stream = if (source.provider == "direct" && provider(source.url) == "direct" && directSuffix in audioExtensions)
                        Stream(source, source.url, suffix = directSuffix)
                    else resolve(source, refresh, video, skipInnerTube)
                    ensureActive()
                    if (openView && (opened.value?.url == source.url || opened.value == null)) opened.value = stream.source
                    lastSource = stream.source
                    val engine = withTimeoutOrNull(15_000) { g.engine.filterNotNull().first().also { it.ready.await() } }
                        ?: error("Playback service is unavailable")
                    engine.startOnline(
                        Track(
                            id = "online:" + source.provider + ":" + stream.source.id.ifBlank { stream.source.url },
                            uri = stream.url,
                            title = stream.source.title,
                            artist = dev.sillyplayer.media.onlineTrackSubtitle(
                                stream.source.uploader,
                                stream.source.artist,
                                source.provider,
                            ),
                            art = stream.source.thumbnail,
                            duration = stream.source.duration,
                            sourceUrl = stream.source.url,
                            uploader = stream.source.uploader,
                            sourceProvider = if (video) "youtube-video" else source.provider,
                        ),
                        position = startPosition,
                        headers = stream.headers,
                        mime =
                            if (stream.delivery == "HLS")
                                androidx.media3.common.MimeTypes.APPLICATION_M3U8
                            else stream.mime.takeIf { it.isNotBlank() },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val diag =
                        if (source.provider == "youtube")
                            innerTube.lastDiagnostic.filter { it.isLetterOrDigit() || it in "=_,-" }.take(48)
                        else ""
                    val tag = if (diag.isNotEmpty()) "stream lookup [$diag]" else "stream lookup"
                    g.errorLog.record(tag, e)
                    g.message.value = e.message ?: "Could not load audio"
                } finally {
                    if (isActive) resolving.value = false
                }
            }
    }

    fun refreshActiveStream(resumePositionMs: Long, skipInnerTube: Boolean = false) {
        val source = opened.value ?: lastSource ?: return
        play(
            source,
            video = requestedVideo,
            refresh = true,
            startPosition = resumePositionMs,
            openView = opened.value != null,
            skipInnerTube = skipInnerTube,
        )
    }

    fun retryPlayback() {
        (opened.value ?: lastSource)?.let { play(it, video = requestedVideo, refresh = true) }
    }

    fun dismissPlayerView() {
        opened.value = null
    }

    fun reopenPlayer(activeTrack: Track? = null) {
        if (opened.value != null) return
        val restored =
            lastSource
                ?: activeTrack?.takeIf { it.sourceUrl.isNotBlank() }?.let { t ->
                    Source(
                        provider = if (t.sourceProvider == "youtube-video") "youtube" else t.sourceProvider,
                        id = t.id.substringAfterLast(':'),
                        title = t.title,
                        uploader = t.uploader,
                        artist = t.artist,
                        url = t.sourceUrl,
                        thumbnail = t.art,
                        duration = t.duration,
                    )
                }
        if (restored != null) opened.value = restored
    }

    fun closePlayer() {
        opened.value = null
        lastSource = null
        cancelPlayback()
        g.engine.value?.exitOnline()
    }

    fun cancelPlayback() {
        playbackRequest?.cancel()
        playbackRequest = null
        resolving.value = false
    }

    fun loadCollection(url: String, more: Boolean = false) {
        val trimmed = url.trim()
        val isSpotify = !more && provider(trimmed) == "spotify"
        val targetUrl = if (more || isSpotify) trimmed else normalizeYoutubeCollectionUrl(trimmed)
        collectionRequest?.cancel()
        collectionRequest =
            g.scope.launch {
                val old = collection.value ?: CollectionState()
                collection.value =
                    if (more) old.copy(loading = true, message = "")
                    else CollectionState(url = targetUrl, loading = true)
                try {
                    if (isSpotify) {
                        innerTube.warmUp(g.scope)
                        val fetched = SpotifyFetcher.fetch(http, targetUrl)
                        ensureActive()
                        val existingIds =
                            g.dao.tracks()
                                .filter { !it.deleted && (it.sourceProvider == "spotify" || it.sourceUrl.contains("open.spotify.com/track/")) }
                                .mapNotNull { t ->
                                    if (t.sourceProvider == "spotify" && t.sourceItemId.isNotBlank()) t.sourceItemId
                                    else t.sourceUrl.substringAfter("open.spotify.com/track/", "").take(22).takeIf { it.length == 22 }
                                }
                                .toSet()
                        val preselected =
                            fetched.rows.indices.filter { idx ->
                                val r = fetched.rows[idx]
                                r.playable && r.id !in existingIds
                            }.toSet().ifEmpty { fetched.rows.indices.filter { fetched.rows[it].playable }.toSet() }
                        collectionPage = null
                        collection.value =
                            CollectionState(
                                url = targetUrl,
                                title = fetched.title,
                                rows = fetched.rows,
                                selected = preselected,
                                loading = false,
                                more = false,
                                message = if (fetched.rows.isEmpty()) "No accessible tracks found" else "",
                            )
                        return@launch
                    }
                    require(provider(targetUrl) == "youtube") { "Use a YouTube or Spotify playlist link" }
                    innerTube.warmUp(g.scope)
                    val svc = service("youtube")
                    val info = if (!more) transport.lookup { PlaylistInfo.getInfo(svc, targetUrl) } else null
                    val page =
                        if (more) transport.lookup { PlaylistInfo.getMoreItems(svc, targetUrl, collectionPage) } else null
                    val rows = (page?.items ?: info!!.relatedItems).map { row(it, "youtube") }
                    ensureActive()
                    val start = if (more) old.rows.size else 0
                    val combined = (if (more) old.rows else emptyList()) + rows
                    collectionPage = page?.nextPage ?: info?.nextPage
                    collection.value =
                        CollectionState(
                            targetUrl,
                            info?.name ?: old.title,
                            combined,
                            if (more) old.selected
                            else rows.indices.filter { rows[it].playable }.toSet(),
                            false,
                            Page.isValid(collectionPage),
                            if (Uri.parse(targetUrl).getQueryParameter("list")?.startsWith("RD") == true)
                                "Mix snapshot: YouTube may change its contents"
                            else "",
                        )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    g.errorLog.record("playlist lookup", e)
                    collection.value =
                        collection.value?.copy(
                            loading = false,
                            message = e.message ?: "Playlist lookup failed",
                        )
                }
            }
    }

    fun cancelCollectionLoading() {
        collectionRequest?.cancel()
        collection.update {
            it?.copy(loading = false, message = "Loading canceled; retry to continue")
        }
    }

    fun dismissCollection() {
        collectionRequest?.cancel()
        collection.value = null
        collectionPage = null
    }

    fun select(index: Int) {
        collection.update {
            it?.copy(
                selected = if (index in it.selected) it.selected - index else it.selected + index
            )
        }
    }

    fun selectAll() {
        collection.update { c ->
            c?.let {
                val all = it.rows.indices.filter { i -> it.rows[i].playable }.toSet()
                it.copy(selected = if (it.selected == all) emptySet() else all)
            }
        }
    }

    fun overrideCollectionUrl(index: Int, audioUrl: String) {
        collection.update { c ->
            if (c == null || index !in c.rows.indices) c
            else c.copy(rows = c.rows.toMutableList().apply { this[index] = this[index].copy(overrideUrl = audioUrl.trim()) })
        }
    }

    suspend fun matchSpotifyTrack(title: String, artist: String, durationSec: Double): Pair<String, String> {
        val query = if (artist.isBlank() || artist.equals("Unknown artist", true)) title else "$artist - $title"
        val target =
            SpotifyMatcher.Target(
                title = title,
                artist = artist,
                artists = artist.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                durationSec = durationSec,
            )
        for (prov in listOf("youtube", "soundcloud")) {
            val svc = service(prov)
            val items =
                try {
                    transport.lookup {
                        val extractor = svc.getSearchExtractor(query, emptyList(), "")
                        extractor.fetchPage()
                        extractor.initialPage.items.filterIsInstance<StreamInfoItem>().take(10)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            val cands =
                items.filter { it.streamType !in listOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM) }
                    .map { item ->
                        SpotifyMatcher.Candidate(
                            id = Uri.parse(item.url).getQueryParameter("v") ?: item.url,
                            title = item.name.orEmpty(),
                            uploader = item.uploaderName.orEmpty(),
                            url = item.url,
                            durationSec = item.duration.toDouble(),
                            viewCount = item.viewCount.coerceAtLeast(0L),
                            verified = prov == "youtube" && item.uploaderName.orEmpty().endsWith("- Topic", ignoreCase = true),
                        )
                    }
            val best = SpotifyMatcher.pickBest(target, cands, false)
            if (best >= 0) return prov to cands[best].url
        }
        error("No accurate audio match found on YouTube or SoundCloud")
    }

    private fun isOutputReadable(output: String): Boolean =
        output.isNotBlank() && runCatching { g.input(output).use { f -> f.read() } }.isSuccess

    suspend fun enqueue(
        source: Source,
        kind: String = "Original",
        again: Boolean = false,
        scheduleNow: Boolean = true,
        verifiedReadableOutputs: Set<String>? = null,
    ): String {
        require(kind in listOf("Original", "MP3")) { "Only audio downloads are supported" }
        require(source.provider != "direct" || kind == "Original") {
            "Direct links preserve original audio"
        }
        require(g.prefs.state.value.musicDir.isNotBlank()) {
            "Choose a download folder in Settings"
        }
        val existing =
            g.dao.jobs().firstOrNull {
                it.url == source.url &&
                    it.kind == kind &&
                    it.state !in listOf("Failed", "Cancelled", "Interrupted") &&
                    (it.state != "Completed" ||
                        (verifiedReadableOutputs?.contains(it.output) ?: isOutputReadable(it.output)))
            }
        if (existing != null && (!again || existing.state != "Completed")) {
            if (source.duration > 0.0) jobDurations.putIfAbsent(existing.id, source.duration)
            if (existing.state == "Paused" && scheduleNow) {
                g.dao.putJob(
                    existing.copy(state = "Queued", error = "", stage = "", activityAt = System.currentTimeMillis())
                )
                schedule(existing.id)
            }
            return existing.id
        }
        val job =
            DownloadJob(
                provider = source.provider,
                sourceId = source.id,
                url = source.url,
                title = source.title,
                uploader = source.uploader,
                artist = source.artist,
                album = source.album,
                year = source.year,
                trackNumber = source.trackNumber,
                overrideUrl = source.overrideUrl,
                art = source.thumbnail,
                kind = kind,
                destination = g.prefs.state.value.musicDir,
            )
        if (source.duration > 0.0) jobDurations[job.id] = source.duration
        g.dao.putJob(job)
        if (scheduleNow) schedule(job.id)
        return job.id
    }

    suspend fun enqueueCollection(kind: String, name: String?, again: Boolean = false) {
        val c = collection.value ?: return
        val ids = c.selected.sorted()
        require(ids.isNotEmpty()) { "Select at least one song" }
        // verify completed output readability before opening the SQLite write transaction
        val readableOutputs =
            if (again) emptySet()
            else {
                val urls = ids.map { c.rows[it].url }.toSet()
                withContext(Dispatchers.IO) {
                    g.dao.jobs()
                        .filter { it.state == "Completed" && it.kind == kind && it.url in urls && isOutputReadable(it.output) }
                        .mapTo(HashSet()) { it.output }
                }
            }
        var playlist: String? = null
        val queued = mutableListOf<String>()
        g.db.withTransaction {
            playlist = if (name != null && kind != "Video") g.library.collection(name) else null
            for ((position, index) in ids.withIndex()) {
                val job = enqueue(c.rows[index], kind, again, false, verifiedReadableOutputs = readableOutputs)
                queued += job
                playlist?.let {
                    g.dao.putDownloadMember(
                        DownloadMember(collection = it, job = job, position = position)
                    )
                }
            }
        }
        for (id in queued.distinct()) {
            val job = g.dao.job(id) ?: continue
            if (job.state == "Completed") attach(job)
            else if (job.state == "Paused") {
                g.dao.putJob(job.copy(state = "Queued", error = "", stage = "", activityAt = System.currentTimeMillis()))
                schedule(id)
            } else if (job.state == "Queued") schedule(id)
        }
        collection.value =
            c.copy(
                selected = emptySet(),
                message =
                    if (playlist != null) "Created $name; songs are added as downloads finish"
                    else "Selected downloads queued",
            )
    }

    private fun schedule(id: String) {
        val request =
            OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(workDataOf("job" to id))
                .addTag("download:" + id)
                .build()
        // replace any unwinding worker so rapid pause then resume never strands the row in Queued
        WorkManager.getInstance(g.context)
            .beginUniqueWork("download:" + id, ExistingWorkPolicy.REPLACE, request)
            .enqueue()
    }

    suspend fun repairDownloadedSongs() = g.withExclusiveDownloads {
        var repaired = 0
        val failures = mutableListOf<String>()
        for (job in g.dao.jobs().filter { it.state == "Completed" && it.kind != "Video" && it.output.isNotBlank() }) {
            try {
                val existing = g.dao.byUri(job.output) ?: continue
                if (existing.deleted) continue
                val source = job.toSource()
                var track = g.library.index(job.output, source, force = true)
                if (track.art.isBlank() && job.art.isNotBlank()) {
                    val directory = File(g.context.cacheDir, "cover-repair").also { it.mkdirs() }
                    try {
                        downloadCover(http, job.art, directory, job.sourceId.takeIf { job.provider == "youtube" }.orEmpty())?.let { cover ->
                            val target = File(g.context.filesDir, "art/downloads/${track.id}.jpg")
                            target.parentFile?.mkdirs(); cover.copyTo(target, overwrite = true)
                            track = track.copy(art = target.toURI().toString())
                            g.library.saveTrack(track)
                        }
                    } finally { directory.deleteRecursively() }
                }
                repaired++
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures += "${job.title}: ${e.message}" }
        }
        g.message.value = "Repaired $repaired downloaded ${if (repaired == 1) "song" else "songs"}" + if (failures.isEmpty()) "" else "\n" + failures.joinToString("\n")
    }

    suspend fun attach(job: DownloadJob, indexed: Track? = null) {
        if (job.output.isBlank()) return
        val track = indexed ?: g.library.index(job.output, job.toSource())
        g.db.withTransaction {
            val changed = mutableSetOf<String>()
            for (p in g.dao.attachments(job.id)) {
                if (g.dao.collection(p.collection) != null) {
                    val member = Member(p.id, p.collection, track.id, p.position)
                    g.dao.putMember(member)
                    g.library.journal("members", member.id, JsonCodec.encodeToJsonElement(member))
                    changed += p.collection
                }
                g.dao.deleteAttachment(p.id)
            }
            for (collection in changed) g.library.order(collection)
        }
    }

    suspend fun stop(id: String, pause: Boolean) {
        val stopped = g.db.withTransaction {
            val job = g.dao.job(id) ?: return@withTransaction false
            if (job.state in listOf("Completed", "Failed", "Cancelled")) return@withTransaction false
            g.dao.putJob(job.copy(state = if (pause) "Paused" else "Cancelled", activityAt = System.currentTimeMillis()))
            true
        }
        if (!stopped) return
        WorkManager.getInstance(g.context).cancelAllWorkByTag("download:" + id)
        if (!pause) {
            jobDurations.remove(id)
            File(g.context.filesDir, "downloads/" + id).deleteRecursively()
        }
    }

    suspend fun retry(id: String) {
        val job = g.dao.job(id) ?: return
        g.dao.putJob(job.copy(state = "Queued", error = "", stage = "", progress = -1f, activityAt = System.currentTimeMillis()))
        schedule(id)
    }

    suspend fun remove(id: String) {
        val job = g.dao.job(id) ?: return
        require(job.state !in listOf("Queued", "Active", "Resolving", "Post-processing")) {
            "Cancel this job first"
        }
        for (p in g.dao.attachments(id)) g.dao.deleteAttachment(p.id)
        jobDurations.remove(id)
        File(g.context.filesDir, "downloads/" + id).deleteRecursively()
        g.dao.deleteJob(id)
    }

    suspend fun clearHistory(failed: Boolean) {
        for (job in g.dao.jobs()) if (
            job.state in
                if (failed) listOf("Failed", "Cancelled", "Interrupted") else listOf("Completed")
        )
            remove(job.id)
    }

    suspend fun lookupMetadata(title: String, artist: String): List<Pair<String, String>> =
        catalogue.withLock {
            delay(1000)
            val query =
                "recording:\"${title.replace("\"","")}\" AND artist:\"${artist.replace("\"","")}\""
            val url =
                "https://musicbrainz.org/ws/2/recording/"
                    .toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("query", query)
                    .addQueryParameter("fmt", "json")
                    .addQueryParameter("limit", "8")
                    .build()
            http
                .newCall(
                    okhttp3.Request.Builder()
                        .url(url)
                        .header("User-Agent", "SillyPlayer/0.1 (local-first music player)")
                        .build()
                )
                .execute()
                .use { r ->
                    require(r.isSuccessful) { "Metadata lookup HTTP ${r.code}" }
                    val json = JsonCodec.parseToJsonElement(r.body!!.string()).jsonObject
                    json["recordings"]?.jsonArray?.map { v ->
                        val o = v.jsonObject
                        val credits =
                            o["artist-credit"]?.jsonArray?.joinToString("") {
                                it.jsonObject["name"]?.jsonPrimitive?.content ?: ""
                            } ?: ""
                        (o["title"]?.jsonPrimitive?.content ?: "") to credits
                    } ?: emptyList()
                }
        }
}
