package dev.sillyplayer.online

import dev.sillyplayer.BuildConfig
import dev.sillyplayer.Graph
import dev.sillyplayer.data.JsonCodec
import dev.sillyplayer.data.Preferences
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class PendingScrobble(
    val service: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSec: Int = 0,
    val listenedAtSec: Long,
)

private fun sanitizeHeaderToken(raw: String): String =
    raw.trim().filter { it.code >= 0x20 && it.code != 0x7F }

fun sanitizeListenBrainzToken(raw: String): String {
    val clean = sanitizeHeaderToken(raw)
    // strip accidental "Token " prefix when copied from docs or another client
    return if (clean.startsWith("token ", ignoreCase = true)) clean.substring(6).trim() else clean
}

private fun isPrivateOrLoopbackHost(host: String): Boolean {
    val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (clean == "localhost" || clean == "::1" || clean == "127.0.0.1") return true
    if (':' in clean) {
        // parse ipv6 literals explicitly so public ipv6 addresses never bypass HTTPS enforcement
        val firstHextet = clean.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstHextet and 0xfe00) == 0xfc00 || (firstHextet and 0xffc0) == 0xfe80
    }
    if ('.' !in clean || clean.endsWith(".local") || clean.endsWith(".lan") ||
        clean.endsWith(".home") || clean.endsWith(".internal")) return true
    val parts = clean.split('.')
    if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 127 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }
    return false
}

fun normalizeListenBrainzUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return "https://api.listenbrainz.org"
    val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return "https://api.listenbrainz.org"
    val scheme = uri.scheme?.lowercase() ?: return "https://api.listenbrainz.org"
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return "https://api.listenbrainz.org"
    if ((scheme != "https" && scheme != "http") || !uri.userInfo.isNullOrEmpty()) return "https://api.listenbrainz.org"
    // map the website url people copy from their browser to the actual api host
    if (host.equals("listenbrainz.org", ignoreCase = true) || host.equals("www.listenbrainz.org", ignoreCase = true)) {
        return "https://api.listenbrainz.org"
    }
    // require HTTPS for remote scrobble servers so user tokens never traverse the internet in plaintext
    val safeScheme = if (scheme == "http" && !isPrivateOrLoopbackHost(host)) "https" else scheme
    val portPart = if (uri.port > 0) ":${uri.port}" else ""
    var pathPart = uri.rawPath.orEmpty().trimEnd('/')
    for (suffix in listOf("/1/submit-listens", "/1/validate-token", "/1")) {
        if (pathPart.endsWith(suffix, ignoreCase = true)) {
            pathPart = pathPart.dropLast(suffix.length).trimEnd('/')
            break
        }
    }
    return "$safeScheme://$host$portPart$pathPart"
}

fun buildListenBrainzJson(tracks: List<PendingScrobble>, playingNow: Boolean): String = buildJsonObject {
    put("listen_type", if (playingNow) "playing_now" else if (tracks.size > 1) "import" else "single")
    putJsonArray("payload") {
        for (t in tracks) addJsonObject {
            if (!playingNow && t.listenedAtSec > 0L) put("listened_at", t.listenedAtSec)
            putJsonObject("track_metadata") {
                put("artist_name", t.artist.ifBlank { "Unknown artist" })
                put("track_name", t.title)
                if (t.album.isNotBlank()) put("release_name", t.album)
                putJsonObject("additional_info") {
                    put("media_player", "SillyPlayer")
                    put("submission_client", "SillyPlayer")
                    if (t.durationSec > 0) put("duration", t.durationSec)
                }
            }
        }
    }
}.toString()

fun signLastFmParams(params: Map<String, String>, secret: String): String {
    val base = buildString {
        for ((k, v) in params.toSortedMap()) if (k != "format" && k != "callback") append(k).append(v)
        append(secret)
    }
    return MessageDigest.getInstance("MD5").digest(base.toByteArray()).joinToString("") { "%02x".format(it) }
}

private val jsonType = "application/json".toMediaType()
private val formType = "application/x-www-form-urlencoded".toMediaType()
private fun Preferences.lbReady() = listenBrainzEnabled && listenBrainzToken.isNotBlank()
private fun Preferences.lfmReady() = lastFmEnabled && lastFmApiKey.isNotBlank() && lastFmApiSecret.isNotBlank() && lastFmSessionKey.isNotBlank()

internal data class ListenBrainzBatchOutcome(
    val droppedIndices: Set<Int>,
    val authRejected: Boolean = false,
)

// retry ListenBrainz HTTP 400 batches one entry at a time so one malformed listen never drops the other 49
internal fun submitListenBrainzWithFallback(
    batch: List<PendingScrobble>,
    submit: (List<PendingScrobble>) -> Int?,
): ListenBrainzBatchOutcome {
    if (batch.isEmpty()) return ListenBrainzBatchOutcome(emptySet())
    val code = submit(batch) ?: return ListenBrainzBatchOutcome(emptySet())
    if (code in 200..299) return ListenBrainzBatchOutcome(batch.indices.toSet())
    if (code == 401) return ListenBrainzBatchOutcome(emptySet(), authRejected = true)
    if (code != 400) return ListenBrainzBatchOutcome(emptySet())
    if (batch.size == 1) return ListenBrainzBatchOutcome(setOf(0))
    val dropped = LinkedHashSet<Int>()
    for (i in batch.indices) {
        val singleCode = submit(listOf(batch[i])) ?: break
        if (singleCode in 200..299 || singleCode == 400) dropped += i
        else if (singleCode == 401) return ListenBrainzBatchOutcome(dropped, authRejected = true)
        else break
    }
    return ListenBrainzBatchOutcome(dropped)
}

class Scrobbler(private val g: Graph) {
    private val queueFile = File(g.context.filesDir, "scrobble-queue.json")
    private val mutex = Mutex()
    private val userAgent = "SillyPlayer/${BuildConfig.VERSION_NAME}"
    val status = MutableStateFlow("")
    val lbStatus = MutableStateFlow("")
    val lbError = MutableStateFlow(false)
    val lbBusy = MutableStateFlow(false)
    val lfmStatus = MutableStateFlow("")
    val lfmError = MutableStateFlow(false)
    val lfmBusy = MutableStateFlow(false)
    val queuedCount = MutableStateFlow(readQueue().size)

    private fun setLbStatus(message: String, error: Boolean = false) {
        lbStatus.value = message
        lbError.value = error
        status.value = message
    }

    private fun setLfmStatus(message: String, error: Boolean = false) {
        lfmStatus.value = message
        lfmError.value = error
        status.value = message
    }

    private fun extractApiMessage(obj: JsonObject?): String? =
        obj?.get("message")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: obj?.get("error")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun readQueue(): List<PendingScrobble> =
        runCatching { if (queueFile.isFile) JsonCodec.decodeFromString<List<PendingScrobble>>(queueFile.readText()) else emptyList() }.getOrDefault(emptyList())

    private fun writeQueue(items: List<PendingScrobble>) {
        runCatching {
            if (items.isEmpty()) {
                queueFile.delete()
            } else {
                val tmp = File(queueFile.parentFile, queueFile.name + ".tmp")
                try {
                    tmp.writeText(JsonCodec.encodeToString(items))
                    if (!tmp.renameTo(queueFile)) {
                        queueFile.delete()
                        check(tmp.renameTo(queueFile)) { "Cannot finalize scrobble queue" }
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }
        queuedCount.value = items.size
    }

    private fun lbPost(baseUrl: String, token: String, body: String) =
        Request.Builder().url("${normalizeListenBrainzUrl(baseUrl)}/1/submit-listens")
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .header("Authorization", "Token ${sanitizeListenBrainzToken(token)}")
            .post(body.toRequestBody(jsonType)).build()

    private fun lfmPost(params: MutableMap<String, String>, secret: String): Request {
        params["api_sig"] = signLastFmParams(params, sanitizeHeaderToken(secret))
        params["format"] = "json"
        val encoded = params.entries.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }
        return Request.Builder().url("https://ws.audioscrobbler.com/2.0/")
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .post(encoded.toRequestBody(formType)).build()
    }

    suspend fun notifyNowPlaying(title: String, artist: String, album: String, durationSec: Int) = withContext(Dispatchers.IO) {
        val p = g.prefs.state.value
        if (p.privateMode || title.isBlank()) return@withContext
        val entry = PendingScrobble("now", title.trim(), artist.trim().ifBlank { "Unknown artist" }, album.trim(), durationSec, 0L)
        if (p.lbReady()) runCatching { g.online.http.newCall(lbPost(p.listenBrainzUrl, p.listenBrainzToken, buildListenBrainzJson(listOf(entry), true))).execute().close() }
        if (p.lfmReady()) {
            val m = linkedMapOf("method" to "track.updateNowPlaying", "api_key" to sanitizeHeaderToken(p.lastFmApiKey),
                "sk" to sanitizeHeaderToken(p.lastFmSessionKey), "artist" to entry.artist, "track" to entry.title)
            if (entry.album.isNotBlank()) m["album"] = entry.album
            if (durationSec > 0) m["duration"] = durationSec.toString()
            runCatching { g.online.http.newCall(lfmPost(m, p.lastFmApiSecret)).execute().close() }
        }
    }

    suspend fun enqueueScrobble(title: String, artist: String, album: String, durationSec: Int, listenedAtSec: Long) = withContext(Dispatchers.IO) {
        val p = g.prefs.state.value
        if (p.privateMode || title.isBlank()) return@withContext
        val cleanArtist = artist.trim().ifBlank { "Unknown artist" }
        val svcs = buildList { if (p.lbReady()) add("listenbrainz"); if (p.lfmReady()) add("lastfm") }
        if (svcs.isEmpty()) return@withContext
        mutex.withLock {
            // cap offline queue at 2000 entries so long offline periods never bloat storage
            writeQueue((readQueue() + svcs.map { PendingScrobble(it, title.trim(), cleanArtist, album.trim(), durationSec, listenedAtSec) }).takeLast(2000))
        }
        flushQueue()
    }

    suspend fun flushQueue() = withContext(Dispatchers.IO) {
        val p = g.prefs.state.value
        if (p.privateMode) return@withContext
        mutex.withLock {
            val all = readQueue().toMutableList()
            if (all.isEmpty()) return@withLock
            var authError = false
            var anyDropped = false
            if (p.lbReady()) {
                while (true) {
                    val lbIndices = all.indices.filter { all[it].service == "listenbrainz" }.take(50)
                    if (lbIndices.isEmpty()) break
                    val batch = lbIndices.map { all[it] }
                    val outcome = submitListenBrainzWithFallback(batch) { items ->
                        runCatching {
                            g.online.http.newCall(
                                lbPost(p.listenBrainzUrl, p.listenBrainzToken, buildListenBrainzJson(items, false)),
                            ).execute().use { it.code }
                        }.getOrNull()
                    }
                    if (outcome.authRejected) {
                        authError = true
                        setLbStatus("ListenBrainz token rejected - check your token", true)
                    }
                    if (outcome.droppedIndices.isNotEmpty()) {
                        anyDropped = true
                        for (pos in outcome.droppedIndices.sortedDescending()) {
                            all.removeAt(lbIndices[pos])
                        }
                    }
                    if (outcome.authRejected || outcome.droppedIndices.size < lbIndices.size) break
                }
            }
            if (p.lfmReady()) {
                while (true) {
                    val lfmIndices = all.indices.filter { all[it].service == "lastfm" }.take(50)
                    if (lfmIndices.isEmpty()) break
                    val batch = lfmIndices.map { all[it] }
                    val m = linkedMapOf("method" to "track.scrobble", "api_key" to sanitizeHeaderToken(p.lastFmApiKey), "sk" to sanitizeHeaderToken(p.lastFmSessionKey))
                    batch.forEachIndexed { i, s ->
                        m["artist[$i]"] = s.artist; m["track[$i]"] = s.title; m["timestamp[$i]"] = s.listenedAtSec.toString()
                        if (s.album.isNotBlank()) m["album[$i]"] = s.album
                        if (s.durationSec > 0) m["duration[$i]"] = s.durationSec.toString()
                    }
                    val dropped = runCatching {
                        g.online.http.newCall(lfmPost(m, p.lastFmApiSecret)).execute().use { r ->
                            val obj = runCatching { JsonCodec.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                                ?: return@use false
                            val errEl = obj["error"]
                            val err = errEl?.jsonPrimitive?.intOrNull ?: if (errEl != null) -1 else 0
                            if (r.isSuccessful && err == 0 && obj.containsKey("scrobbles")) {
                                true
                            } else {
                                if (err == 9) {
                                    authError = true
                                    setLfmStatus("Last.fm session expired - reconnect in Settings", true)
                                } else if (err == 4 || err == 10 || err == 26) {
                                    authError = true
                                    setLfmStatus(extractApiMessage(obj) ?: "Last.fm credentials rejected - check Settings", true)
                                }
                                false
                            }
                        }
                    }.getOrDefault(false)
                    if (dropped) {
                        anyDropped = true
                        for (idx in lfmIndices.asReversed()) {
                            all.removeAt(idx)
                        }
                    } else {
                        break
                    }
                }
            }
            if (anyDropped && !authError) status.value = ""
            writeQueue(all)
        }
    }

    suspend fun testListenBrainz(token: String, baseUrl: String): String = withContext(Dispatchers.IO) {
        if (lbBusy.value) return@withContext lbStatus.value
        val clean = sanitizeListenBrainzToken(token)
        if (clean.isEmpty()) {
            val msg = "Paste your ListenBrainz user token first"
            setLbStatus(msg, true)
            return@withContext msg
        }
        val normalizedUrl = normalizeListenBrainzUrl(baseUrl)
        lbBusy.value = true
        setLbStatus("Verifying ListenBrainz token…", false)
        try {
            val req = Request.Builder()
                .url("$normalizedUrl/1/validate-token")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .header("Authorization", "Token $clean")
                .build()
            var isError = false
            val msg = runCatching {
                g.online.http.newCall(req).execute().use { r ->
                    val obj = runCatching { JsonCodec.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                    if (r.isSuccessful && obj?.get("valid")?.jsonPrimitive?.booleanOrNull == true) {
                        val user = obj["user_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        if (user.isNotBlank()) "Connected to ListenBrainz as $user" else "ListenBrainz token is valid"
                    } else {
                        isError = true
                        val detail = extractApiMessage(obj) ?: "ListenBrainz check failed (HTTP ${r.code})"
                        g.errorLog.record("scrobbler", IllegalStateException("HTTP ${r.code}"))
                        detail
                    }
                }
            }.getOrElse {
                isError = true
                g.errorLog.record("scrobbler", it)
                "ListenBrainz check failed: ${it.message ?: it.javaClass.simpleName}"
            }
            setLbStatus(msg, isError)
            msg
        } finally {
            lbBusy.value = false
        }
    }

    suspend fun authenticateLastFm(apiKey: String, apiSecret: String, username: String, password: String): Boolean = withContext(Dispatchers.IO) {
        if (lfmBusy.value) return@withContext false
        val cleanKey = sanitizeHeaderToken(apiKey)
        val cleanSecret = sanitizeHeaderToken(apiSecret)
        val cleanUser = username.trim()
        // persist api key and secret immediately so a mistyped password never wipes them
        if (cleanKey.isNotEmpty() || cleanSecret.isNotEmpty()) {
            g.prefs.update { it.copy(lastFmApiKey = cleanKey, lastFmApiSecret = cleanSecret) }
        }
        if (cleanKey.isEmpty() || cleanSecret.isEmpty()) {
            setLfmStatus("Enter your Last.fm API key and secret first", true)
            return@withContext false
        }
        if (cleanUser.isEmpty() || password.isEmpty()) {
            setLfmStatus("Enter your Last.fm username and password", true)
            return@withContext false
        }
        lfmBusy.value = true
        setLfmStatus("Connecting to Last.fm…", false)
        try {
            val m = linkedMapOf("method" to "auth.getMobileSession", "api_key" to cleanKey, "username" to cleanUser, "password" to password)
            var ok = false
            val msg = runCatching {
                g.online.http.newCall(lfmPost(m, cleanSecret)).execute().use { r ->
                    val obj = runCatching { JsonCodec.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                    val sess = obj?.get("session") as? JsonObject
                    val sk = sess?.get("key")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val name = sess?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (r.isSuccessful && sk.isNotBlank()) {
                        g.prefs.update { it.copy(lastFmApiKey = cleanKey, lastFmApiSecret = cleanSecret, lastFmSessionKey = sk, lastFmUsername = name, lastFmEnabled = true) }
                        ok = true
                        "Connected to Last.fm as $name"
                    } else {
                        val detail = extractApiMessage(obj) ?: "Last.fm auth failed (HTTP ${r.code})"
                        g.errorLog.record("scrobbler", IllegalStateException("HTTP ${r.code}"))
                        detail
                    }
                }
            }.getOrElse {
                g.errorLog.record("scrobbler", it)
                "Last.fm auth failed: ${it.message ?: it.javaClass.simpleName}"
            }
            setLfmStatus(msg, !ok)
            ok
        } finally {
            lfmBusy.value = false
        }
    }

    suspend fun disconnectLastFm() = withContext(Dispatchers.IO) {
        g.prefs.update { it.copy(lastFmSessionKey = "", lastFmUsername = "", lastFmEnabled = false) }
        setLfmStatus("Disconnected from Last.fm", false)
    }
}
