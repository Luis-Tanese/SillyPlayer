package dev.sillyplayer.online

import dev.sillyplayer.data.Source
import dev.sillyplayer.data.Stream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal const val VISIONOS_USER_AGENT =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
        "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"

internal const val IOS_PRODUCER_USER_AGENT =
    "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

internal const val IOS_USER_AGENT =
    "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private const val VISITOR_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
private const val VISITOR_TTL_MS = 45L * 60L * 1000L
private const val MAX_VISITOR_ATTEMPTS = 5
private const val MAX_IOS_PRODUCER_ATTEMPTS = 3
private const val MAX_IOS_ATTEMPTS = 2
private val PATH_IP_REGEX = Regex("""/ip/([^/]+)""")

// detect whether a googlevideo url is signed for ipv4 or ipv6 so dual-stack phones dont trigger ip mismatch 403s
internal fun extractSignedIpFamily(rawUrl: String): Int {
    val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return 0
    val host = parsed.host.lowercase()
    if (host != "googlevideo.com" && !host.endsWith(".googlevideo.com")) return 0
    val ip =
        parsed.queryParameter("ip")?.takeIf { it.isNotBlank() }
            ?: PATH_IP_REGEX.find(parsed.encodedPath)?.groupValues?.getOrNull(1)?.let {
                java.net.URLDecoder.decode(it, "UTF-8")
            }
            ?: return 0
    return when {
        ip.contains(':') -> 6
        ip.contains('.') -> 4
        else -> 0
    }
}

internal class GoogleVideoFamilyDns(
    private val includeYouTubeApi: Boolean = false,
    private val familyProvider: () -> Int,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val all = Dns.SYSTEM.lookup(hostname)
        val family = familyProvider()
        if (family != 4 && family != 6) return all
        val lower = hostname.lowercase()
        val isGoogleVideo = lower == "googlevideo.com" || lower.endsWith(".googlevideo.com")
        val isYouTube = includeYouTubeApi && (lower == "youtube.com" || lower.endsWith(".youtube.com"))
        if (!isGoogleVideo && !isYouTube) return all
        val filtered =
            if (family == 4) all.filterIsInstance<Inet4Address>()
            else all.filterIsInstance<Inet6Address>()
        return filtered.ifEmpty { all }
    }
}

internal sealed class InnerTubeParse {
    data class Success(
        val stream: Stream,
        val hlsUrl: String = "",
        val alternateStreams: List<Stream> = emptyList(),
    ) : InnerTubeParse()
    data class Fatal(val message: String) : InnerTubeParse()
    data object NeedsVisitorRefresh : InnerTubeParse()
    data class Fallback(val reason: String = "fallback") : InnerTubeParse()
}

// direct youtube innertube extractor using visionos with ios_producer, hls, ipv4, and ios fallbacks
internal class YouTubeInnerTube(
    private val http: OkHttpClient,
    private val visitorEndpoint: String = VISITOR_ENDPOINT,
    private val playerEndpoint: String = PLAYER_ENDPOINT,
    private val visitorTimeoutMs: Long = 6_000L,
    private val playerTimeoutMs: Long = 8_000L,
    private val probeTimeoutMs: Long = 5_000L,
    private val totalBudgetMs: Long = 24_000L,
    private val enableIosFallback: Boolean = (playerEndpoint == PLAYER_ENDPOINT),
) {
    private val visitorLock = Any()
    @Volatile private var cachedVisitor: String = ""
    @Volatile private var visitorFetchedAt: Long = 0L
    @Volatile private var cachedIosProducerVisitor: String = ""
    @Volatile private var iosProducerVisitorFetchedAt: Long = 0L
    @Volatile var lastDiagnostic: String = ""
        private set

    private fun boundedClient(
        timeoutMs: Long,
        ipFamily: Int = 0,
        includeYouTubeApi: Boolean = false,
    ): OkHttpClient {
        val clamped = timeoutMs.coerceAtLeast(150L)
        val connect = minOf(clamped, 6_000L)
        // keep retryOnConnectionFailure enabled so stale pooled android sockets recover transparently within callTimeout
        val builder =
            http.newBuilder()
                .connectTimeout(connect, TimeUnit.MILLISECONDS)
                .readTimeout(clamped, TimeUnit.MILLISECONDS)
                .writeTimeout(connect, TimeUnit.MILLISECONDS)
                .callTimeout(clamped, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
        if (ipFamily == 4 || ipFamily == 6) {
            builder.dns(GoogleVideoFamilyDns(includeYouTubeApi = includeYouTubeApi) { ipFamily })
        }
        return builder.build()
    }

    fun invalidateVisitor(expected: String? = null) {
        synchronized(visitorLock) {
            if (expected == null || cachedVisitor == expected) {
                cachedVisitor = ""
                visitorFetchedAt = 0L
            }
            if (expected == null || cachedIosProducerVisitor == expected) {
                cachedIosProducerVisitor = ""
                iosProducerVisitorFetchedAt = 0L
            }
        }
    }

    fun warmUp(scope: CoroutineScope) {
        val now = System.currentTimeMillis()
        if (cachedVisitor.isNotEmpty() && now - visitorFetchedAt < VISITOR_TTL_MS) return
        scope.launch(Dispatchers.IO) { runCatching { ensureVisitor() } }
    }

    fun extractAudio(
        source: Source,
        transport: ExtractorTransport,
        skipVisionOs: Boolean = false,
    ): Stream? {
        val videoId = extractVideoId(source.url) ?: return null
        val diag = ArrayList<String>(6)
        lastDiagnostic = ""
        val startNs = System.nanoTime()
        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs.coerceAtLeast(200L))
        fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())

        var visionOsHlsFallback: Stream? = null
        var iosProducerHlsFallback: Stream? = null
        var sawBlockedOrLogin = false

        if (!skipVisionOs) {
            val rejectedVisitors = HashSet<String>()
            // when fallback clients are enabled, cap visionos retries so ios_producer and hls still get budget on slow links
            val reserveForFallbacksMs = if (enableIosFallback) minOf(totalBudgetMs / 3L, 8_000L) else 0L
            var visionOsBlockedCount = 0
            for (attempt in 0 until MAX_VISITOR_ATTEMPTS) {
                val rem = remainingMs()
                val loopRem = if (attempt > 0) rem - reserveForFallbacksMs else rem
                if (loopRem < 150L) {
                    diag += "vis=budget"
                    break
                }
                val visitor =
                    ensureVisitor(
                        avoid = rejectedVisitors,
                        transport = transport,
                        timeoutMs = minOf(visitorTimeoutMs, loopRem),
                    )
                if (visitor == null) {
                    diag += "vis=novis"
                    break
                }
                val remForPlayer = remainingMs()
                if (remForPlayer < 150L) break
                val body = buildPlayerPayload(videoId, visitor)
                val req =
                    Request.Builder()
                        .url(playerEndpoint)
                        .header("User-Agent", VISIONOS_USER_AGENT)
                        .header("X-Goog-Visitor-Id", visitor)
                        .post(body.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                val playerClient = boundedClient(minOf(playerTimeoutMs, remForPlayer))
                val raw =
                    runCatching {
                        transport.withResponse(req, playerClient) { resp ->
                            if (!resp.isSuccessful) {
                                diag += "vis=http${resp.code}"
                                return@withResponse null
                            }
                            resp.body?.string()
                        }
                    }.getOrNull()
                if (raw == null) {
                    if (diag.none { it.startsWith("vis=http") }) diag += "vis=io"
                    break
                }
                when (val parsed = parsePlayerJson(raw, videoId, source, VISIONOS_USER_AGENT)) {
                    is InnerTubeParse.Success -> {
                        if (parsed.stream.delivery == "HLS") {
                            val remForHls = remainingMs()
                            val verifiedUrl =
                                if (remForHls >= 150L)
                                    resolvePlayableHls(parsed.stream.url, VISIONOS_USER_AGENT, transport, minOf(probeTimeoutMs, remForHls))
                                else null
                            if (verifiedUrl != null) return parsed.stream.copy(url = verifiedUrl)
                            diag += "vis=hlsfail"
                            break
                        }
                        if (parsed.hlsUrl.isNotEmpty() && visionOsHlsFallback == null) {
                            visionOsHlsFallback = parsed.stream.copy(
                                url = parsed.hlsUrl,
                                mime = "application/x-mpegURL",
                                suffix = "m4a",
                                delivery = "HLS",
                                contentLength = -1L,
                            )
                        }
                        val verified = probeCandidates(parsed, VISIONOS_USER_AGENT, transport, ::remainingMs)
                        if (verified.stream != null) return verified.stream
                        if (verified.lastStatus == 403 || verified.lastStatus == 410) {
                            sawBlockedOrLogin = true
                            visionOsBlockedCount++
                            rejectedVisitors += visitor
                            invalidateVisitor(visitor)
                            continue
                        }
                        diag += "vis=p${verified.lastStatus ?: "err"}"
                        break
                    }
                    is InnerTubeParse.Fatal -> throw IOException(parsed.message)
                    InnerTubeParse.NeedsVisitorRefresh -> {
                        sawBlockedOrLogin = true
                        visionOsBlockedCount++
                        rejectedVisitors += visitor
                        invalidateVisitor(visitor)
                        continue
                    }
                    is InnerTubeParse.Fallback -> {
                        diag += "vis=${parsed.reason}"
                        break
                    }
                }
            }
            if (visionOsBlockedCount > 0) diag += "vis=blk$visionOsBlockedCount"
        }

        // made-for-kids and some public tracks return UNPLAYABLE on visionos, ios_producer serves plain aac without js or po tokens
        if (enableIosFallback && remainingMs() >= 300L) {
            val (prodStream, prodHls, prodBlocked) =
                extractAudioIosProducer(videoId, source, transport, ::remainingMs, diag)
            if (prodStream != null) return prodStream
            if (prodHls != null) iosProducerHlsFallback = prodHls
            if (prodBlocked) sawBlockedOrLogin = true
        }

        // if direct streams were blocked, try verified audio-only hls playlists (visionos hls often returns 200 even in 403 buckets)
        if (visionOsHlsFallback != null) {
            val rem = remainingMs()
            val verifiedUrl =
                if (rem >= 150L)
                    resolvePlayableHls(visionOsHlsFallback.url, VISIONOS_USER_AGENT, transport, minOf(probeTimeoutMs, rem))
                else null
            if (verifiedUrl != null) return visionOsHlsFallback.copy(url = verifiedUrl)
            diag += "vhls=fail"
        }
        if (iosProducerHlsFallback != null) {
            val rem = remainingMs()
            val verifiedUrl =
                if (rem >= 150L)
                    resolvePlayableHls(iosProducerHlsFallback.url, IOS_PRODUCER_USER_AGENT, transport, minOf(probeTimeoutMs, rem))
                else null
            if (verifiedUrl != null) return iosProducerHlsFallback.copy(url = verifiedUrl)
            diag += "iphls=fail"
        }

        // on mobile networks or vpns where ipv6 ranges are soft-blocked by youtube, retry once pinned to ipv4
        if (enableIosFallback && playerEndpoint == PLAYER_ENDPOINT && sawBlockedOrLogin && remainingMs() >= 1_200L) {
            extractAudioIpv4Fallback(videoId, source, transport, ::remainingMs, diag)?.let { return it }
        }

        // final legacy ios client attempt before handing off to newpipe
        if (enableIosFallback && remainingMs() >= 400L) {
            extractAudioIos(videoId, source, transport, ::remainingMs, diag)?.let { return it }
        }

        lastDiagnostic = diag.joinToString(",").take(60)
        return null
    }

    // fallback video hls lookup for tracks where visionos/newpipe cannot provide a combined progressive mp4 (e.g. made-for-kids)
    fun extractVideoHls(source: Source, transport: ExtractorTransport): Stream? {
        val videoId = extractVideoId(source.url) ?: return null
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(minOf(totalBudgetMs, 14_000L))
        fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        for (useProducer in listOf(true, false)) {
            val rem = remainingMs()
            if (rem < 300L) break
            val ua = if (useProducer) IOS_PRODUCER_USER_AGENT else VISIONOS_USER_AGENT
            val vis =
                if (useProducer) ensureIosProducerVisitor(emptySet(), transport, minOf(visitorTimeoutMs, rem)).orEmpty()
                else ensureVisitor(emptySet(), transport, minOf(visitorTimeoutMs, rem)).orEmpty()
            val remPlayer = remainingMs()
            if (remPlayer < 200L) break
            val payload =
                if (useProducer) buildIosProducerPlayerPayload(videoId, vis)
                else buildPlayerPayload(videoId, vis)
            val req =
                Request.Builder()
                    .url(playerEndpoint)
                    .header("User-Agent", ua)
                    .apply { if (vis.isNotEmpty()) header("X-Goog-Visitor-Id", vis) }
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val raw =
                runCatching {
                    transport.withResponse(req, boundedClient(minOf(playerTimeoutMs, remPlayer))) { resp ->
                        if (!resp.isSuccessful) return@withResponse null
                        resp.body?.string()
                    }
                }.getOrNull() ?: continue
            val parsed = parsePlayerJson(raw, videoId, source, ua)
            if (parsed is InnerTubeParse.Fatal) throw IOException(parsed.message)
            if (parsed is InnerTubeParse.Success) {
                val hlsUrl = if (parsed.stream.delivery == "HLS") parsed.stream.url else parsed.hlsUrl
                val remProbe = remainingMs()
                if (hlsUrl.isNotEmpty() && remProbe >= 200L && probeHls(hlsUrl, ua, transport, minOf(probeTimeoutMs, remProbe))) {
                    return parsed.stream.copy(
                        url = hlsUrl,
                        mime = "application/x-mpegURL",
                        suffix = "m4a",
                        delivery = "HLS",
                        contentLength = -1L,
                    )
                }
            }
        }
        return null
    }

    private data class ProbeOutcome(val stream: Stream?, val lastStatus: Int?)

    private fun probeCandidates(
        parsed: InnerTubeParse.Success,
        userAgent: String,
        transport: ExtractorTransport,
        remainingMs: () -> Long,
        forceIpFamily: Int = 0,
    ): ProbeOutcome {
        val candidates = ArrayList<Stream>(1 + parsed.alternateStreams.size)
        candidates += parsed.stream
        candidates += parsed.alternateStreams
        var lastStatus: Int? = null
        for (candidate in candidates) {
            val rem = remainingMs()
            if (rem < 150L) break
            val status = probeStream(candidate.url, userAgent, transport, minOf(probeTimeoutMs, rem), forceIpFamily)
            lastStatus = status
            if (status != null && (status in 200..299 || status == 405)) {
                return ProbeOutcome(candidate, status)
            }
            if (status != 403 && status != 410) break
        }
        return ProbeOutcome(null, lastStatus)
    }

    private data class ProducerResult(val stream: Stream?, val hlsFallback: Stream?, val blocked: Boolean)

    private fun extractAudioIosProducer(
        videoId: String,
        source: Source,
        transport: ExtractorTransport,
        remainingMs: () -> Long,
        diag: MutableList<String>,
        forceIpFamily: Int = 0,
    ): ProducerResult {
        val rejected = HashSet<String>()
        var hlsFallback: Stream? = null
        var blockedCount = 0
        val maxAttempts = if (forceIpFamily != 0) 1 else MAX_IOS_PRODUCER_ATTEMPTS
        for (attempt in 0 until maxAttempts) {
            val remVis = remainingMs()
            if (remVis < 150L) break
            val visitor =
                if (forceIpFamily != 0) {
                    fetchClientVisitor(
                        "IOS_PRODUCER",
                        "0.147.945",
                        IOS_PRODUCER_USER_AGENT,
                        transport,
                        minOf(visitorTimeoutMs, remVis),
                        ipFamily = forceIpFamily,
                    ).orEmpty()
                } else {
                    ensureIosProducerVisitor(rejected, transport, minOf(visitorTimeoutMs, remVis)).orEmpty()
                }
            val remPlayer = remainingMs()
            if (remPlayer < 150L) break
            val req =
                Request.Builder()
                    .url(playerEndpoint)
                    .header("User-Agent", IOS_PRODUCER_USER_AGENT)
                    .apply { if (visitor.isNotEmpty()) header("X-Goog-Visitor-Id", visitor) }
                    .post(buildIosProducerPlayerPayload(videoId, visitor).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val raw =
                runCatching {
                    transport.withResponse(
                        req,
                        boundedClient(minOf(playerTimeoutMs, remPlayer), ipFamily = forceIpFamily, includeYouTubeApi = forceIpFamily != 0),
                    ) { resp ->
                        if (!resp.isSuccessful) {
                            diag += "ip=http${resp.code}"
                            return@withResponse null
                        }
                        resp.body?.string()
                    }
                }.getOrNull() ?: break
            when (val parsed = parsePlayerJson(raw, videoId, source, IOS_PRODUCER_USER_AGENT)) {
                is InnerTubeParse.Success -> {
                    if (parsed.stream.delivery == "HLS") {
                        val rem = remainingMs()
                        val verifiedUrl =
                            if (rem >= 150L)
                                resolvePlayableHls(parsed.stream.url, IOS_PRODUCER_USER_AGENT, transport, minOf(probeTimeoutMs, rem), forceIpFamily)
                            else null
                        if (verifiedUrl != null) return ProducerResult(parsed.stream.copy(url = verifiedUrl), null, blockedCount > 0)
                        break
                    }
                    if (parsed.hlsUrl.isNotEmpty() && hlsFallback == null) {
                        hlsFallback = parsed.stream.copy(
                            url = parsed.hlsUrl,
                            mime = "application/x-mpegURL",
                            suffix = "m4a",
                            delivery = "HLS",
                            contentLength = -1L,
                        )
                    }
                    val verified = probeCandidates(parsed, IOS_PRODUCER_USER_AGENT, transport, remainingMs, forceIpFamily)
                    if (verified.stream != null) return ProducerResult(verified.stream, hlsFallback, blockedCount > 0)
                    if (verified.lastStatus == 403 || verified.lastStatus == 410) {
                        blockedCount++
                        if (visitor.isNotEmpty()) {
                            rejected += visitor
                            invalidateVisitor(visitor)
                        }
                        continue
                    }
                    diag += "ip=p${verified.lastStatus ?: "err"}"
                    break
                }
                is InnerTubeParse.Fatal -> throw IOException(parsed.message)
                InnerTubeParse.NeedsVisitorRefresh -> {
                    blockedCount++
                    if (visitor.isNotEmpty()) {
                        rejected += visitor
                        invalidateVisitor(visitor)
                    }
                    continue
                }
                is InnerTubeParse.Fallback -> {
                    diag += "ip=${parsed.reason}"
                    break
                }
            }
        }
        if (blockedCount > 0) diag += "ip=blk$blockedCount"
        return ProducerResult(null, hlsFallback, blockedCount > 0)
    }

    private fun extractAudioIpv4Fallback(
        videoId: String,
        source: Source,
        transport: ExtractorTransport,
        remainingMs: () -> Long,
        diag: MutableList<String>,
    ): Stream? {
        val remVis = remainingMs()
        if (remVis < 300L) return null
        val vis =
            fetchClientVisitor(
                "VISIONOS",
                "1.02",
                VISIONOS_USER_AGENT,
                transport,
                minOf(visitorTimeoutMs, remVis),
                ipFamily = 4,
            ).orEmpty()
        val remPlayer = remainingMs()
        if (vis.isNotEmpty() && remPlayer >= 300L) {
            val req =
                Request.Builder()
                    .url(playerEndpoint)
                    .header("User-Agent", VISIONOS_USER_AGENT)
                    .header("X-Goog-Visitor-Id", vis)
                    .post(buildPlayerPayload(videoId, vis).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val raw =
                runCatching {
                    transport.withResponse(req, boundedClient(minOf(playerTimeoutMs, remPlayer), ipFamily = 4, includeYouTubeApi = true)) { resp ->
                        if (!resp.isSuccessful) return@withResponse null
                        resp.body?.string()
                    }
                }.getOrNull()
            if (raw != null) {
                when (val parsed = parsePlayerJson(raw, videoId, source, VISIONOS_USER_AGENT)) {
                    is InnerTubeParse.Success -> {
                        if (parsed.stream.delivery != "HLS") {
                            val verified = probeCandidates(parsed, VISIONOS_USER_AGENT, transport, remainingMs, forceIpFamily = 4)
                            if (verified.stream != null) return verified.stream
                        }
                        val hlsCandidate = if (parsed.stream.delivery == "HLS") parsed.stream.url else parsed.hlsUrl
                        val remHls = remainingMs()
                        if (hlsCandidate.isNotEmpty() && remHls >= 200L) {
                            resolvePlayableHls(hlsCandidate, VISIONOS_USER_AGENT, transport, minOf(probeTimeoutMs, remHls), forceIpFamily = 4)?.let {
                                return parsed.stream.copy(
                                    url = it,
                                    mime = "application/x-mpegURL",
                                    suffix = "m4a",
                                    delivery = "HLS",
                                    contentLength = -1L,
                                )
                            }
                        }
                    }
                    is InnerTubeParse.Fatal -> throw IOException(parsed.message)
                    else -> {}
                }
            }
        }
        if (remainingMs() >= 400L) {
            val (prodStream, prodHls, _) =
                extractAudioIosProducer(videoId, source, transport, remainingMs, diag, forceIpFamily = 4)
            if (prodStream != null) return prodStream
            if (prodHls != null) {
                val remHls = remainingMs()
                if (remHls >= 200L) {
                    resolvePlayableHls(prodHls.url, IOS_PRODUCER_USER_AGENT, transport, minOf(probeTimeoutMs, remHls), forceIpFamily = 4)?.let {
                        return prodHls.copy(url = it)
                    }
                }
            }
        }
        diag += "v4=fail"
        return null
    }

    private fun extractAudioIos(
        videoId: String,
        source: Source,
        transport: ExtractorTransport,
        remainingMs: () -> Long,
        diag: MutableList<String>,
    ): Stream? {
        var iosHlsFallback: Stream? = null
        var blocked = 0
        for (attempt in 0 until MAX_IOS_ATTEMPTS) {
            val remVis = remainingMs()
            if (remVis < 150L) break
            val visitor = fetchClientVisitor("IOS", "20.10.4", IOS_USER_AGENT, transport, minOf(visitorTimeoutMs, remVis)).orEmpty()
            val remPlayer = remainingMs()
            if (remPlayer < 150L) break
            val req =
                Request.Builder()
                    .url(playerEndpoint)
                    .header("User-Agent", IOS_USER_AGENT)
                    .apply { if (visitor.isNotEmpty()) header("X-Goog-Visitor-Id", visitor) }
                    .post(buildIosPlayerPayload(videoId, visitor).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val raw =
                runCatching {
                    transport.withResponse(req, boundedClient(minOf(playerTimeoutMs, remPlayer))) { resp ->
                        if (!resp.isSuccessful) return@withResponse null
                        resp.body?.string()
                    }
                }.getOrNull() ?: break
            when (val parsed = parsePlayerJson(raw, videoId, source, IOS_USER_AGENT)) {
                is InnerTubeParse.Success -> {
                    if (parsed.stream.delivery == "HLS") {
                        val rem = remainingMs()
                        val verifiedUrl =
                            if (rem >= 150L)
                                resolvePlayableHls(parsed.stream.url, IOS_USER_AGENT, transport, minOf(probeTimeoutMs, rem))
                            else null
                        if (verifiedUrl != null) return parsed.stream.copy(url = verifiedUrl)
                        break
                    }
                    if (parsed.hlsUrl.isNotEmpty() && iosHlsFallback == null) {
                        iosHlsFallback = parsed.stream.copy(
                            url = parsed.hlsUrl,
                            mime = "application/x-mpegURL",
                            suffix = "m4a",
                            delivery = "HLS",
                            contentLength = -1L,
                        )
                    }
                    val verified = probeCandidates(parsed, IOS_USER_AGENT, transport, remainingMs)
                    if (verified.stream != null) return verified.stream
                    if (verified.lastStatus == 403 || verified.lastStatus == 410) {
                        blocked++
                        continue
                    }
                    break
                }
                is InnerTubeParse.Fatal -> throw IOException(parsed.message)
                InnerTubeParse.NeedsVisitorRefresh -> {
                    blocked++
                    continue
                }
                is InnerTubeParse.Fallback -> {
                    diag += "ios=${parsed.reason}"
                    break
                }
            }
        }
        if (iosHlsFallback != null) {
            val rem = remainingMs()
            val verifiedUrl =
                if (rem >= 150L)
                    resolvePlayableHls(iosHlsFallback.url, IOS_USER_AGENT, transport, minOf(probeTimeoutMs, rem))
                else null
            if (verifiedUrl != null) return iosHlsFallback.copy(url = verifiedUrl)
        }
        if (blocked > 0) diag += "ios=blk$blocked"
        return null
    }

    private fun probeStream(
        url: String,
        userAgent: String,
        transport: ExtractorTransport,
        timeoutMs: Long,
        forceIpFamily: Int = 0,
    ): Int? {
        val family = if (forceIpFamily != 0) forceIpFamily else extractSignedIpFamily(url)
        val req =
            Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", userAgent)
                .header("Accept-Encoding", "identity")
                .build()
        return runCatching {
            transport.withResponse(req, boundedClient(timeoutMs, ipFamily = family)) { resp -> resp.code }
        }.getOrNull()
    }

    internal fun probeHls(
        url: String,
        userAgent: String,
        transport: ExtractorTransport,
        timeoutMs: Long = probeTimeoutMs,
    ): Boolean = resolvePlayableHls(url, userAgent, transport, timeoutMs) != null

    // verify master -> best default audio media playlist -> first segment, returning the audio playlist url when available
    internal fun resolvePlayableHls(
        url: String,
        userAgent: String,
        transport: ExtractorTransport,
        timeoutMs: Long = probeTimeoutMs,
        forceIpFamily: Int = 0,
    ): String? {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(300L))
        fun remMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        fun fetchText(target: String): String? {
            val rem = remMs()
            if (rem < 150L) return null
            val family = if (forceIpFamily != 0) forceIpFamily else extractSignedIpFamily(target)
            val req = Request.Builder().url(target).get().header("User-Agent", userAgent).build()
            return runCatching {
                transport.withResponse(req, boundedClient(rem, ipFamily = family)) { resp ->
                    if (!resp.isSuccessful) return@withResponse null
                    val source = resp.body?.source() ?: return@withResponse ""
                    source.request(512 * 1024L + 1)
                    if (source.buffer.size > 512 * 1024L) return@withResponse null
                    source.readUtf8()
                }
            }.getOrNull()
        }
        val master = fetchText(url) ?: return null
        if (!master.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) return null
        val uriRegex = Regex("""URI="(https?://[^"]+)"""")
        val groupRegex = Regex("""GROUP-ID="([^"]+)"""")
        val audioLines =
            master.lineSequence()
                .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("URI=") }
                .toList()
        val chosenAudioLine =
            if (audioLines.isNotEmpty()) {
                val defaultLines = audioLines.filter { it.contains("DEFAULT=YES") }.ifEmpty { audioLines }
                // youtube lists 48kbps he-aac (233) before 128kbps aac-lc (234), prefer the highest audio group
                defaultLines.maxByOrNull { line ->
                    val gid = groupRegex.find(line)?.groupValues?.getOrNull(1)
                    val numericGroup = gid?.substringBefore('-')?.toIntOrNull()
                    when {
                        line.contains("/itag/234/") || gid == "234" -> 100_000
                        numericGroup != null -> numericGroup
                        else -> 0
                    }
                } ?: defaultLines.last()
            } else null
        val variantUrl =
            chosenAudioLine?.let { uriRegex.find(it)?.groupValues?.getOrNull(1) }
                ?: master.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("https://") || it.startsWith("http://") }
                ?: return url
        val mediaPlaylist = fetchText(variantUrl) ?: return null
        if (!mediaPlaylist.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) return null
        val firstSegment =
            mediaPlaylist.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("https://") || it.startsWith("http://") }
                ?: return if (chosenAudioLine != null) variantUrl else url
        val rem = remMs()
        if (rem < 150L) return null
        val status = probeStream(firstSegment, userAgent, transport, rem, forceIpFamily)
        return if (status != null && (status in 200..299 || status == 405)) {
            if (chosenAudioLine != null) variantUrl else url
        } else null
    }

    private fun fetchClientVisitor(
        clientName: String,
        clientVersion: String,
        userAgent: String,
        transport: ExtractorTransport?,
        timeoutMs: Long,
        ipFamily: Int = 0,
    ): String? {
        val payload =
            """{"context":{"client":{"clientName":"$clientName","clientVersion":"$clientVersion","hl":"en"}}}"""
        val req =
            Request.Builder()
                .url(visitorEndpoint)
                .header("User-Agent", userAgent)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        val client = boundedClient(timeoutMs, ipFamily = ipFamily, includeYouTubeApi = ipFamily != 0)
        val parseVisitor: (okhttp3.Response) -> String? = { resp ->
            if (!resp.isSuccessful) null
            else {
                val text = resp.body?.string().orEmpty()
                val obj = Json.parseToJsonElement(text).jsonObject
                obj["responseContext"]?.jsonObject?.get("visitorData")?.jsonPrimitive?.contentOrNull
            }
        }
        return runCatching {
            if (transport != null) transport.withResponse(req, client, parseVisitor)
            else client.newCall(req).execute().use(parseVisitor)
        }.getOrNull()
    }

    private fun ensureVisitor(
        avoid: Set<String> = emptySet(),
        transport: ExtractorTransport? = null,
        timeoutMs: Long = visitorTimeoutMs,
    ): String? {
        val now = System.currentTimeMillis()
        val current = synchronized(visitorLock) {
            if (cachedVisitor.isNotEmpty() && cachedVisitor !in avoid && now - visitorFetchedAt < VISITOR_TTL_MS) cachedVisitor
            else ""
        }
        if (current.isNotEmpty()) return current
        // run visitor fetch outside visitorLock and through transport so stalled warmups never block or resist cancellation
        val vis = fetchClientVisitor("VISIONOS", "1.02", VISIONOS_USER_AGENT, transport, timeoutMs).orEmpty()
        if (vis.isNotEmpty()) {
            // avoid caching or returning a visitor id that already failed probing
            if (vis in avoid) return null
            synchronized(visitorLock) {
                cachedVisitor = vis
                visitorFetchedAt = System.currentTimeMillis()
            }
            return vis
        }
        return null
    }

    private fun ensureIosProducerVisitor(
        avoid: Set<String> = emptySet(),
        transport: ExtractorTransport? = null,
        timeoutMs: Long = visitorTimeoutMs,
    ): String? {
        val now = System.currentTimeMillis()
        val current = synchronized(visitorLock) {
            if (cachedIosProducerVisitor.isNotEmpty() &&
                cachedIosProducerVisitor !in avoid &&
                now - iosProducerVisitorFetchedAt < VISITOR_TTL_MS
            ) cachedIosProducerVisitor
            else ""
        }
        if (current.isNotEmpty()) return current
        val vis = fetchClientVisitor("IOS_PRODUCER", "0.147.945", IOS_PRODUCER_USER_AGENT, transport, timeoutMs).orEmpty()
        if (vis.isNotEmpty()) {
            if (vis in avoid) return null
            synchronized(visitorLock) {
                cachedIosProducerVisitor = vis
                iosProducerVisitorFetchedAt = System.currentTimeMillis()
            }
            return vis
        }
        return null
    }

    companion object {
        private val videoIdRegex = Regex("^[A-Za-z0-9_-]{11}$")
        private val ytHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")

        internal fun extractVideoId(rawUrl: String): String? {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return null
            val host = parsed.host.lowercase()
            if (host !in ytHosts) return null
            val id =
                if (host == "youtu.be") parsed.pathSegments.firstOrNull().orEmpty()
                else when (parsed.pathSegments.firstOrNull().orEmpty()) {
                    "watch" -> parsed.queryParameter("v").orEmpty()
                    "shorts", "live", "embed" -> parsed.pathSegments.getOrNull(1).orEmpty()
                    else -> parsed.queryParameter("v").orEmpty()
                }
            return id.takeIf { videoIdRegex.matches(it) }
        }

        internal fun buildPlayerPayload(videoId: String, visitorData: String): String {
            val escapedVis = visitorData.replace("\\", "\\\\").replace("\"", "\\\"")
            val escapedUa = VISIONOS_USER_AGENT.replace("\\", "\\\\").replace("\"", "\\\"")
            return buildString {
                append("""{"context":{"client":{"clientName":"VISIONOS","clientVersion":"1.02",""")
                append(""""deviceMake":"Apple","deviceModel":"RealityDevice17,1",""")
                append(""""userAgent":"$escapedUa","osName":"visionOS","osVersion":"26.5.23O471",""")
                append(""""hl":"en","timeZone":"UTC","utcOffsetMinutes":0""")
                if (escapedVis.isNotEmpty()) append(""","visitorData":"$escapedVis"""")
                append("""}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""")
            }
        }

        internal fun buildIosProducerPlayerPayload(videoId: String, visitorData: String): String {
            val escapedVis = visitorData.replace("\\", "\\\\").replace("\"", "\\\"")
            val escapedUa = IOS_PRODUCER_USER_AGENT.replace("\\", "\\\\").replace("\"", "\\\"")
            return buildString {
                append("""{"context":{"client":{"clientName":"IOS_PRODUCER","clientVersion":"0.147.945",""")
                append(""""deviceMake":"Apple","deviceModel":"iPhone16,2",""")
                append(""""userAgent":"$escapedUa","osName":"iPhone","osVersion":"18.3.2.22D82",""")
                append(""""hl":"en","timeZone":"UTC","utcOffsetMinutes":0""")
                if (escapedVis.isNotEmpty()) append(""","visitorData":"$escapedVis"""")
                append("""}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""")
            }
        }

        internal fun buildIosPlayerPayload(videoId: String, visitorData: String): String {
            val escapedVis = visitorData.replace("\\", "\\\\").replace("\"", "\\\"")
            val escapedUa = IOS_USER_AGENT.replace("\\", "\\\\").replace("\"", "\\\"")
            return buildString {
                append("""{"context":{"client":{"clientName":"IOS","clientVersion":"20.10.4",""")
                append(""""deviceMake":"Apple","deviceModel":"iPhone16,2",""")
                append(""""userAgent":"$escapedUa","osName":"iPhone","osVersion":"18.3.2.22D82",""")
                append(""""hl":"en","timeZone":"UTC","utcOffsetMinutes":0""")
                if (escapedVis.isNotEmpty()) append(""","visitorData":"$escapedVis"""")
                append("""}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""")
            }
        }

        internal fun parsePlayerJson(
            raw: String,
            videoId: String,
            source: Source,
            userAgent: String = VISIONOS_USER_AGENT,
        ): InnerTubeParse {
            val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: return InnerTubeParse.Fallback("badjson")
            val playability = root["playabilityStatus"]?.jsonObject
            val status = playability?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (status == "LIVE_STREAM_OFFLINE") return InnerTubeParse.Fatal("Live streams are unsupported")
            if (status == "LOGIN_REQUIRED") {
                // age-gated videos never clear by rotating anonymous visitor tokens, so fall back right away
                val reason = playability?.get("reason")?.jsonPrimitive?.contentOrNull.orEmpty()
                val ageGated =
                    reason.contains("age", ignoreCase = true) ||
                        playability?.containsKey("desktopLegacyAgeGateReason") == true
                return if (ageGated) InnerTubeParse.Fallback("age") else InnerTubeParse.NeedsVisitorRefresh
            }
            if (status != "OK") {
                val tag = status.ifBlank { "noplay" }.lowercase().filter { it.isLetterOrDigit() || it == '_' }.take(14)
                return InnerTubeParse.Fallback(tag)
            }

            val vd = root["videoDetails"]?.jsonObject ?: return InnerTubeParse.Fallback("novd")
            if (vd["isLiveContent"]?.jsonPrimitive?.booleanOrNull == true ||
                vd["isLive"]?.jsonPrimitive?.booleanOrNull == true
            ) {
                return InnerTubeParse.Fatal("Live streams are unsupported")
            }
            val returnedId = vd["videoId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (returnedId.isNotEmpty() && returnedId != videoId) return InnerTubeParse.Fallback("idmismatch")

            val streamingData = root["streamingData"]?.jsonObject ?: return InnerTubeParse.Fallback("nosd")
            val hlsManifestUrl =
                streamingData["hlsManifestUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    .takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty()
            val adaptive = streamingData["adaptiveFormats"]?.jsonArray
            val progressive = streamingData["formats"]?.jsonArray

            val audioEntries =
                adaptive?.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (!mime.startsWith("audio/", ignoreCase = true) || (!url.startsWith("https://") && !url.startsWith("http://")))
                        return@mapNotNull null
                    obj
                }.orEmpty()

            val progressiveEntries =
                progressive?.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (!mime.startsWith("video/", ignoreCase = true) || (!url.startsWith("https://") && !url.startsWith("http://")))
                        return@mapNotNull null
                    obj
                }.orEmpty()

            val thumbs = vd["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray.orEmpty()
            val pickedThumb =
                thumbs.mapNotNull { it as? JsonObject }
                    .filter { !it["url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }
                    .minByOrNull { kotlin.math.abs((it["width"]?.jsonPrimitive?.intOrNull ?: 0) - 480) }
                    ?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()

            val actual =
                source.copy(
                    id = videoId,
                    title = vd["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { source.title } ?: source.title,
                    uploader = vd["author"]?.jsonPrimitive?.contentOrNull?.ifBlank { source.uploader } ?: source.uploader,
                    url = "https://www.youtube.com/watch?v=$videoId",
                    thumbnail = sourceThumbnail(pickedThumb.ifBlank { source.thumbnail }, videoId),
                    duration = vd["lengthSeconds"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: source.duration,
                )

            val now = System.currentTimeMillis()
            fun computeExpiry(streamUrl: String): Long {
                val expireSec = streamUrl.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
                return if (expireSec != null) minOf(now + 300_000L, expireSec.coerceIn(0, Long.MAX_VALUE / 1000) * 1000L - 60_000L)
                else now + 300_000L
            }

            fun toStream(entry: JsonObject, isCombinedVideo: Boolean = false): Stream {
                val url = entry["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val mimeFull = entry["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val mimeBase = mimeFull.substringBefore(';').trim()
                val suffix =
                    when {
                        isCombinedVideo -> "mp4"
                        mimeBase.equals("audio/webm", ignoreCase = true) -> "webm"
                        mimeBase.equals("audio/mp4", ignoreCase = true) -> "m4a"
                        mimeBase.equals("audio/ogg", ignoreCase = true) -> "ogg"
                        else -> "m4a"
                    }
                val avgBr = entry["averageBitrate"]?.jsonPrimitive?.longOrNull ?: 0L
                val br = if (avgBr > 0L) avgBr else (entry["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L)
                val contentLength = entry["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                return Stream(
                    source = actual,
                    url = url,
                    mime = mimeBase,
                    suffix = suffix,
                    bitrate = (br / 1000L).toInt(),
                    headers = mapOf("User-Agent" to userAgent),
                    expires = computeExpiry(url),
                    delivery = "PROGRESSIVE_HTTP",
                    contentLength = contentLength,
                )
            }

            if (audioEntries.isEmpty()) {
                if (progressiveEntries.isNotEmpty()) {
                    val bestProg =
                        progressiveEntries.maxByOrNull { obj ->
                            val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: 0
                            val br = obj["averageBitrate"]?.jsonPrimitive?.longOrNull
                                ?: obj["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L
                            (if (itag == 18) 10_000_000L else 0L) + br
                        }!!
                    return InnerTubeParse.Success(toStream(bestProg, isCombinedVideo = true), hlsUrl = hlsManifestUrl)
                }
                if (hlsManifestUrl.isNotEmpty()) {
                    return InnerTubeParse.Success(
                        Stream(
                            source = actual,
                            url = hlsManifestUrl,
                            mime = "application/x-mpegURL",
                            suffix = "m4a",
                            bitrate = 0,
                            headers = mapOf("User-Agent" to userAgent),
                            expires = computeExpiry(hlsManifestUrl),
                            delivery = "HLS",
                            contentLength = -1L,
                        )
                    )
                }
                return InnerTubeParse.Fallback("noaud")
            }

            // prefer original default audio track when youtube exposes multi-language dubs
            val hasDefaultTrack =
                audioEntries.any { it["audioTrack"]?.jsonObject?.get("audioIsDefault")?.jsonPrimitive?.booleanOrNull == true }
            val candidates =
                if (hasDefaultTrack) {
                    audioEntries.filter { obj ->
                        val track = obj["audioTrack"] as? JsonObject
                        track == null || track["audioIsDefault"]?.jsonPrimitive?.booleanOrNull == true
                    }.ifEmpty { audioEntries }
                } else audioEntries

            fun scoreAudio(obj: JsonObject): Int {
                val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: 0
                val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val avgBr = obj["averageBitrate"]?.jsonPrimitive?.longOrNull ?: 0L
                val br = if (avgBr > 0L) avgBr else (obj["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L)
                val kbps = (br / 1000L).toInt()
                val len = obj["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                var score = kbps * 10
                if (itag == 251) score += 50_000
                else if (mime.startsWith("audio/webm") && kbps >= 90) score += 40_000
                else if (itag == 140) score += 35_000
                else if (mime.startsWith("audio/mp4") && kbps >= 90) score += 30_000
                if (len > 0L) score += 1_000
                return score
            }

            val ranked = candidates.sortedByDescending(::scoreAudio)
            val best = ranked.firstOrNull() ?: return InnerTubeParse.Fallback("noaud")
            val primaryStream = toStream(best)
            // keep one alternate container (e.g. m4a if opus fails probing) so we dont waste a full visitor rotation
            val alternate =
                ranked.drop(1)
                    .firstOrNull { entry ->
                        val mime = entry["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty().substringBefore(';').trim()
                        !mime.equals(primaryStream.mime, ignoreCase = true)
                    }
                    ?.let(::toStream)

            return InnerTubeParse.Success(
                stream = primaryStream,
                hlsUrl = hlsManifestUrl,
                alternateStreams = listOfNotNull(alternate),
            )
        }
    }
}
