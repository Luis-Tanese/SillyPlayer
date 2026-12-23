package dev.sillyplayer.online

import dev.sillyplayer.data.Source
import dev.sillyplayer.data.Stream
import java.io.IOException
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal const val VISIONOS_USER_AGENT =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
        "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private const val VISITOR_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
private const val VISITOR_TTL_MS = 45L * 60L * 1000L
private const val MAX_VISITOR_ATTEMPTS = 5

internal sealed class InnerTubeParse {
    data class Success(val stream: Stream) : InnerTubeParse()
    data class Fatal(val message: String) : InnerTubeParse()
    data object NeedsVisitorRefresh : InnerTubeParse()
    data object Fallback : InnerTubeParse()
}

// direct youtube innertube extractor using the visionos client to avoid webpage scraping and js challenges
internal class YouTubeInnerTube(
    private val http: OkHttpClient,
    private val visitorEndpoint: String = VISITOR_ENDPOINT,
    private val playerEndpoint: String = PLAYER_ENDPOINT,
) {
    private val visitorLock = Any()
    @Volatile private var cachedVisitor: String = ""
    @Volatile private var visitorFetchedAt: Long = 0L

    fun invalidateVisitor(expected: String? = null) {
        synchronized(visitorLock) {
            if (expected == null || cachedVisitor == expected) {
                cachedVisitor = ""
                visitorFetchedAt = 0L
            }
        }
    }

    fun warmUp(scope: CoroutineScope) {
        val now = System.currentTimeMillis()
        if (cachedVisitor.isNotEmpty() && now - visitorFetchedAt < VISITOR_TTL_MS) return
        scope.launch(Dispatchers.IO) { runCatching { ensureVisitor() } }
    }

    fun extractAudio(source: Source, transport: ExtractorTransport): Stream? {
        val videoId = extractVideoId(source.url) ?: return null
        val rejectedVisitors = HashSet<String>()
        for (attempt in 0 until MAX_VISITOR_ATTEMPTS) {
            val visitor = ensureVisitor(avoid = rejectedVisitors) ?: return null
            val body = buildPlayerPayload(videoId, visitor)
            val req =
                Request.Builder()
                    .url(playerEndpoint)
                    .header("User-Agent", VISIONOS_USER_AGENT)
                    .header("X-Goog-Visitor-Id", visitor)
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val raw =
                runCatching {
                    transport.withResponse(req) { resp ->
                        if (!resp.isSuccessful) return@withResponse null
                        resp.body?.string()
                    }
                }.getOrNull() ?: return null
            when (val parsed = parsePlayerJson(raw, videoId, source)) {
                is InnerTubeParse.Success -> {
                    // verify the googlevideo url with a zero-body HEAD probe so a/b po-token buckets (403) rotate immediately
                    val status = probeStream(parsed.stream.url, transport)
                    if (status == 403 || status == 410) {
                        rejectedVisitors += visitor
                        invalidateVisitor(visitor)
                        continue
                    }
                    if (status == null || (status !in 200..299 && status != 405)) {
                        return null
                    }
                    return parsed.stream
                }
                is InnerTubeParse.Fatal -> throw IOException(parsed.message)
                InnerTubeParse.NeedsVisitorRefresh -> {
                    rejectedVisitors += visitor
                    invalidateVisitor(visitor)
                    continue
                }
                InnerTubeParse.Fallback -> return null
            }
        }
        return null
    }

    private fun probeStream(url: String, transport: ExtractorTransport): Int? {
        val req =
            Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", VISIONOS_USER_AGENT)
                .header("Accept-Encoding", "identity")
                .build()
        return runCatching {
            transport.withResponse(req) { resp -> resp.code }
        }.getOrNull()
    }

    private fun ensureVisitor(avoid: Set<String> = emptySet()): String? {
        val now = System.currentTimeMillis()
        val current = cachedVisitor
        if (current.isNotEmpty() && current !in avoid && now - visitorFetchedAt < VISITOR_TTL_MS) {
            return current
        }
        synchronized(visitorLock) {
            val freshNow = System.currentTimeMillis()
            val locked = cachedVisitor
            if (locked.isNotEmpty() && locked !in avoid && freshNow - visitorFetchedAt < VISITOR_TTL_MS) {
                return locked
            }
            val payload =
                """{"context":{"client":{"clientName":"VISIONOS","clientVersion":"1.02","hl":"en"}}}"""
            val req =
                Request.Builder()
                    .url(visitorEndpoint)
                    .header("User-Agent", VISIONOS_USER_AGENT)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            val vis =
                runCatching {
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val text = resp.body?.string().orEmpty()
                        val obj = Json.parseToJsonElement(text).jsonObject
                        obj["responseContext"]?.jsonObject?.get("visitorData")?.jsonPrimitive?.contentOrNull
                    }
                }.getOrNull().orEmpty()
            if (vis.isNotEmpty()) {
                cachedVisitor = vis
                visitorFetchedAt = System.currentTimeMillis()
                return vis
            }
            return null
        }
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

        internal fun parsePlayerJson(raw: String, videoId: String, source: Source): InnerTubeParse {
            val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return InnerTubeParse.Fallback
            val status = root["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (status == "LIVE_STREAM_OFFLINE") return InnerTubeParse.Fatal("Live streams are unsupported")
            if (status == "LOGIN_REQUIRED") return InnerTubeParse.NeedsVisitorRefresh
            if (status != "OK") return InnerTubeParse.Fallback

            val vd = root["videoDetails"]?.jsonObject ?: return InnerTubeParse.Fallback
            if (vd["isLiveContent"]?.jsonPrimitive?.booleanOrNull == true ||
                vd["isLive"]?.jsonPrimitive?.booleanOrNull == true
            ) {
                return InnerTubeParse.Fatal("Live streams are unsupported")
            }
            val returnedId = vd["videoId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (returnedId.isNotEmpty() && returnedId != videoId) return InnerTubeParse.Fallback

            val adaptive = root["streamingData"]?.jsonObject?.get("adaptiveFormats")?.jsonArray ?: return InnerTubeParse.Fallback

            val audioEntries =
                adaptive.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (!mime.startsWith("audio/", ignoreCase = true) || (!url.startsWith("https://") && !url.startsWith("http://")))
                        return@mapNotNull null
                    obj
                }
            if (audioEntries.isEmpty()) return InnerTubeParse.Fallback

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

            val best =
                candidates.maxByOrNull { obj ->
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
                    score
                } ?: return InnerTubeParse.Fallback

            val url = best["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val mimeFull = best["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val mimeBase = mimeFull.substringBefore(';').trim()
            val suffix =
                when {
                    mimeBase.equals("audio/webm", ignoreCase = true) -> "webm"
                    mimeBase.equals("audio/mp4", ignoreCase = true) -> "m4a"
                    mimeBase.equals("audio/ogg", ignoreCase = true) -> "ogg"
                    else -> "m4a"
                }
            val avgBr = best["averageBitrate"]?.jsonPrimitive?.longOrNull ?: 0L
            val br = if (avgBr > 0L) avgBr else (best["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L)
            val contentLength = best["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L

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
            val expireSec = url.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
            val expires =
                if (expireSec != null) minOf(now + 300_000L, expireSec.coerceIn(0, Long.MAX_VALUE / 1000) * 1000L - 60_000L)
                else now + 300_000L

            return InnerTubeParse.Success(
                Stream(
                    source = actual,
                    url = url,
                    mime = mimeBase,
                    suffix = suffix,
                    bitrate = (br / 1000L).toInt(),
                    headers = mapOf("User-Agent" to VISIONOS_USER_AGENT),
                    expires = expires,
                    delivery = "PROGRESSIVE_HTTP",
                    contentLength = contentLength,
                )
            )
        }
    }
}
