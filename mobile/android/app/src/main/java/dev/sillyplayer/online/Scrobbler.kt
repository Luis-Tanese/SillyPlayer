package dev.sillyplayer.online

import dev.sillyplayer.Graph
import dev.sillyplayer.data.JsonCodec
import dev.sillyplayer.data.Preferences
import java.io.File
import java.net.InetAddress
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

private fun isPrivateOrLoopbackHost(host: String): Boolean {
    val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (clean == "localhost" || clean == "::1" || clean == "127.0.0.1") return true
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
    // require HTTPS for remote scrobble servers so user tokens never traverse the internet in plaintext
    val safeScheme = if (scheme == "http" && !isPrivateOrLoopbackHost(host)) "https" else scheme
    val portPart = if (uri.port > 0) ":${uri.port}" else ""
    val pathPart = uri.rawPath.orEmpty().trimEnd('/')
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
    val status = MutableStateFlow("")
    val queuedCount = MutableStateFlow(readQueue().size)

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
            .header("Authorization", "Token ${sanitizeHeaderToken(token)}").post(body.toRequestBody(jsonType)).build()

    private fun lfmPost(params: MutableMap<String, String>, secret: String): Request {
        params["api_sig"] = signLastFmParams(params, secret.trim())
        params["format"] = "json"
        val encoded = params.entries.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }
        return Request.Builder().url("https://ws.audioscrobbler.com/2.0/").post(encoded.toRequestBody(formType)).build()
    }

    suspend fun notifyNowPlaying(title: String, artist: String, album: String, durationSec: Int) = withContext(Dispatchers.IO) {
        val p = g.prefs.state.value
        if (p.privateMode || title.isBlank()) return@withContext
        val entry = PendingScrobble("now", title.trim(), artist.trim().ifBlank { "Unknown artist" }, album.trim(), durationSec, 0L)
        if (p.lbReady()) runCatching { g.online.http.newCall(lbPost(p.listenBrainzUrl, p.listenBrainzToken, buildListenBrainzJson(listOf(entry), true))).execute().close() }
        if (p.lfmReady()) {
            val m = linkedMapOf("method" to "track.updateNowPlaying", "api_key" to p.lastFmApiKey.trim(),
                "sk" to p.lastFmSessionKey.trim(), "artist" to entry.artist, "track" to entry.title)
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
                        status.value = "ListenBrainz token rejected - check your token"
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
                    val m = linkedMapOf("method" to "track.scrobble", "api_key" to p.lastFmApiKey.trim(), "sk" to p.lastFmSessionKey.trim())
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
                                    status.value = "Last.fm session expired - reconnect in Settings"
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
        val clean = sanitizeHeaderToken(token)
        if (clean.isEmpty()) return@withContext "Paste your ListenBrainz user token first"
        val req = Request.Builder().url("${normalizeListenBrainzUrl(baseUrl)}/1/validate-token").header("Authorization", "Token $clean").build()
        runCatching {
            g.online.http.newCall(req).execute().use { r ->
                val obj = runCatching { JsonCodec.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                if (r.isSuccessful && obj?.get("valid")?.jsonPrimitive?.booleanOrNull == true) {
                    val user = obj["user_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (user.isNotBlank()) "Connected to ListenBrainz as $user" else "ListenBrainz token is valid"
                } else obj?.get("message")?.jsonPrimitive?.contentOrNull ?: "ListenBrainz check failed (HTTP ${r.code})"
            }
        }.getOrElse { "ListenBrainz check failed: ${it.message}" }.also { status.value = it }
    }

    suspend fun authenticateLastFm(apiKey: String, apiSecret: String, username: String, password: String): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || apiSecret.isBlank()) return@withContext "Enter your Last.fm API key and secret first"
        if (username.isBlank() || password.isEmpty()) return@withContext "Enter your Last.fm username and password"
        val m = linkedMapOf("method" to "auth.getMobileSession", "api_key" to apiKey.trim(), "username" to username.trim(), "password" to password)
        runCatching {
            g.online.http.newCall(lfmPost(m, apiSecret)).execute().use { r ->
                val obj = runCatching { JsonCodec.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                val sess = obj?.get("session") as? JsonObject
                val sk = sess?.get("key")?.jsonPrimitive?.contentOrNull.orEmpty()
                val name = sess?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                if (r.isSuccessful && sk.isNotBlank()) {
                    g.prefs.update { it.copy(lastFmApiKey = apiKey.trim(), lastFmApiSecret = apiSecret.trim(), lastFmSessionKey = sk, lastFmUsername = name, lastFmEnabled = true) }
                    "Connected to Last.fm as $name"
                } else obj?.get("message")?.jsonPrimitive?.contentOrNull ?: "Last.fm auth failed (HTTP ${r.code})"
            }
        }.getOrElse { "Last.fm auth failed: ${it.message}" }.also { status.value = it }
    }
}
