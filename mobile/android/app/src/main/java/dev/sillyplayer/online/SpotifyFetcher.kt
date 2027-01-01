package dev.sillyplayer.online

import android.util.Base64
import dev.sillyplayer.data.JsonCodec
import dev.sillyplayer.data.Source
import dev.sillyplayer.data.cleanSongTitle
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

object SpotifyMatcher {
    data class Target(
        val title: String,
        val artist: String,
        val album: String = "",
        val artists: List<String> = emptyList(),
        val durationSec: Double = 0.0,
        val explicitState: Int = -1,
    )

    data class Candidate(
        val id: String,
        val title: String,
        val uploader: String,
        val url: String,
        val durationSec: Double = 0.0,
        val viewCount: Long = 0L,
        val verified: Boolean = false,
        val explicitState: Int = -1,
    )

    private val joinWords = setOf("feat", "ft", "featuring", "with", "mit", "x", "and", "und", "vs")
    private val forbiddenWords = setOf(
        "bassboosted", "remix", "remastered", "remaster", "reverb", "bassboost", "live",
        "acoustic", "8daudio", "concert", "acapella", "slowed", "instrumental", "cover", "karaoke",
    )
    private val topicSuffix = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)

    fun slugify(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFKD).lowercase()
        val sb = StringBuilder(decomposed.length)
        var prevSpace = true
        for (c in decomposed) {
            if (Character.getType(c) == Character.NON_SPACING_MARK.toInt()) continue
            if (c.isLetterOrDigit()) {
                sb.append(c)
                prevSpace = false
            } else if (!prevSpace) {
                sb.append(' ')
                prevSpace = true
            }
        }
        return sb.toString().trim()
    }

    fun ratio(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 100.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val n = a.length
        val m = b.length
        var prev = IntArray(m + 1) { it }
        var cur = IntArray(m + 1)
        for (i in 1..n) {
            cur[0] = i
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        val dist = prev[m]
        return max(0.0, 100.0 * (1.0 - dist.toDouble() / max(1.0, (n + m) / 2.0)))
    }

    private fun basedSort(a: String, b: String): String {
        val wa = a.split(' ').filter { it.isNotEmpty() }.toMutableList()
        val wb = b.split(' ').filter { it.isNotEmpty() }
        val out = ArrayList<String>(wa.size)
        for (w in wb) {
            val idx = wa.indexOf(w)
            if (idx >= 0) out += wa.removeAt(idx)
        }
        wa.sort()
        out += wa
        return out.joinToString(" ")
    }

    private fun stripJoinWords(slug: String): String =
        slug.split(' ').filter { it.isNotEmpty() && it !in joinWords }.joinToString(" ")

    fun scoreCandidate(target: Target, cand: Candidate, isrcMatch: Boolean = false): Double {
        val songSlug = slugify(target.title)
        val candSlug = slugify(cleanSongTitle(cand.title))
        val candRawSlug = slugify(cand.title)
        if (songSlug.isEmpty() || candSlug.isEmpty()) return -1.0

        val songWords = songSlug.split(' ').filter { it.isNotEmpty() }
        val candWords = candSlug.split(' ').filter { it.isNotEmpty() }.toSet()
        if (songWords.none { it in candWords }) return -1.0

        var nameMatch = ratio(basedSort(songSlug, candSlug), basedSort(candSlug, songSlug))
        val primaryArtist = target.artists.firstOrNull()?.takeIf { it.isNotBlank() } ?: target.artist
        val mainArtistSlug = slugify(primaryArtist)
        val uploaderSlug = slugify(cand.uploader.replace(topicSuffix, ""))

        if (nameMatch <= 75.0 && mainArtistSlug.isNotEmpty()) {
            val combinedSong = slugify("$primaryArtist ${target.title}")
            val combinedCand = slugify("${cand.uploader} ${cand.title}")
            nameMatch = max(nameMatch, ratio(basedSort(combinedSong, combinedCand), basedSort(combinedCand, combinedSong)))
        }

        val songWordSet = songWords.toSet()
        val candRawWords = candRawSlug.split(' ').filter { it.isNotEmpty() }.toSet()
        for (w in forbiddenWords) {
            if (w in candRawWords && w !in songWordSet) nameMatch -= 15.0
        }

        var artistMatch = 100.0
        if (mainArtistSlug.isNotEmpty()) {
            val cleanMain = stripJoinWords(mainArtistSlug).ifEmpty { mainArtistSlug }
            val cleanUp = stripJoinWords(uploaderSlug).ifEmpty { uploaderSlug }
            val candUpWords = cleanUp.split(' ').filter { it.isNotEmpty() }.toSet()
            artistMatch = ratio(basedSort(cleanMain, cleanUp), basedSort(cleanUp, cleanMain))
            val mainContained =
                cleanMain.isNotEmpty() &&
                    if (cleanMain.length >= 2) candRawSlug.contains(cleanMain)
                    else cleanMain in candRawWords
            if (artistMatch < 70.0 && mainContained) artistMatch = max(artistMatch, 85.0)
            if (target.artists.size > 1) {
                var sum = 0.0
                for (art in target.artists) {
                    val rawArtSlug = slugify(art)
                    val aSlug = stripJoinWords(rawArtSlug).ifEmpty { rawArtSlug }
                    if (aSlug.isEmpty()) continue
                    var s = ratio(basedSort(aSlug, cleanUp), basedSort(cleanUp, aSlug))
                    val artContained =
                        if (aSlug.length >= 2) candRawSlug.contains(aSlug) || cleanUp.contains(aSlug)
                        else aSlug in candRawWords || aSlug in candUpWords
                    if (artContained) s = max(s, 90.0)
                    sum += s
                }
                artistMatch = max(artistMatch, (artistMatch + sum / target.artists.size) * 0.5)
            }
        }

        if (nameMatch <= 60.0 || artistMatch < 70.0) return -1.0

        var avg = (nameMatch + artistMatch) * 0.5
        if (cand.verified) avg = min(100.0, avg + 4.0)

        if (target.durationSec > 1.0 && cand.durationSec > 1.0) {
            val timeMatch = 100.0 * exp(-0.1 * abs(target.durationSec - cand.durationSec))
            if (timeMatch < 25.0) return -1.0
            if (timeMatch < 50.0 && avg < 75.0) return -1.0
            if (!isrcMatch && avg <= 85.0) avg = (avg + timeMatch) * 0.5
        }

        if (target.explicitState >= 0 && cand.explicitState >= 0 && target.explicitState != cand.explicitState)
            avg -= 5.0

        return avg
    }

    fun pickBest(target: Target, candidates: List<Candidate>, isrcMatch: Boolean = false): Int {
        if (candidates.isEmpty()) return -1
        val scored = mutableListOf<Pair<Int, Double>>()
        var bestScore = -1.0
        for (i in candidates.indices) {
            val s = scoreCandidate(target, candidates[i], isrcMatch)
            if (s < 0.0) continue
            scored += i to s
            if (s > bestScore) bestScore = s
        }
        if (scored.isEmpty()) return -1
        val finalists = scored.filter { bestScore - it.second <= 8.0 }
        val minViews = finalists.minOf { max(0L, candidates[it.first].viewCount) }
        val maxViews = finalists.maxOf { max(0L, candidates[it.first].viewCount) }
        var bestIdx = finalists.first().first
        var bestTotal = Double.NEGATIVE_INFINITY
        for ((idx, score) in finalists) {
            var total = score
            if (maxViews > minViews) {
                total += ((max(0L, candidates[idx].viewCount) - minViews).toDouble() / (maxViews - minViews)) * 15.0
            }
            if (total > bestTotal) {
                bestTotal = total
                bestIdx = idx
            }
        }
        return bestIdx
    }
}

object SpotifyFetcher {
    data class ParsedLink(val kind: String, val id: String, val url: String)
    data class FetchedCollection(val title: String, val owner: String, val cover: String, val rows: List<Source>)

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    private val uriRx = Regex("""^spotify:(playlist|album|track):([A-Za-z0-9]{22})$""", RegexOption.IGNORE_CASE)
    private val pathRx =
        Regex("""^/(?:intl-[A-Za-z0-9-]+/)?(?:embed/)?(playlist|album|track)/([A-Za-z0-9]{22})(?:/.*)?$""", RegexOption.IGNORE_CASE)
    private val nextDataRx =
        Regex("""<script\s+id="__NEXT_DATA__"\s+type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
    private val appCfgRx =
        Regex("""<script\s+id="appServerConfig"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
    private val bundleRx =
        Regex("""https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[a-f0-9]+\.js""")
    private val contentsHashRx =
        Regex(""""fetchPlaylistContents"\s*,\s*"query"\s*,\s*"([a-f0-9]{64})"""")
    private val metaHashRx =
        Regex(""""fetchPlaylistMetadata"\s*,\s*"query"\s*,\s*"([a-f0-9]{64})"""")
    private val secretRx =
        Regex("""\{secret:\s*(['"])((?:\\.|(?!\1).)+)\1\s*,\s*version:\s*(\d+)\}""")

    private const val FALLBACK_SECRET = """,7/*F("rLJ2oxaKL^f+E1xvP@N"""
    private const val FALLBACK_VER = 61
    private const val FALLBACK_CONTENTS_HASH = "86dde7b952527c2313c01e4a07d6d51b2c0a372a30a441f8db81e6c24a84f30e"

    fun parseUrl(input: String): ParsedLink? {
        val trimmed = input.trim()
        uriRx.matchEntire(trimmed)?.let { m ->
            val kind = m.groupValues[1].lowercase()
            val id = m.groupValues[2]
            return ParsedLink(kind, id, "https://open.spotify.com/$kind/$id")
        }
        val u = runCatching { trimmed.toHttpUrl() }.getOrNull() ?: return null
        val host = u.host.lowercase()
        if (host == "spotify.link" || host == "spoti.fi") return ParsedLink("short", "", trimmed)
        if (host != "open.spotify.com" && host != "play.spotify.com") return null
        val m = pathRx.matchEntire(u.encodedPath) ?: return null
        val kind = m.groupValues[1].lowercase()
        val id = m.groupValues[2]
        return ParsedLink(kind, id, "https://open.spotify.com/$kind/$id")
    }

    private fun largestImage(arr: JsonArray?): String {
        if (arr == null) return ""
        var best = ""
        var bestW = -1
        for (el in arr) {
            val o = el.jsonObject
            val url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val w = o["width"]?.jsonPrimitive?.intOrNull ?: 0
            if (url.isNotEmpty() && w >= bestW) {
                bestW = w
                best = url
            }
        }
        return best
    }

    fun parseEmbedHtml(html: String, kind: String, id: String): FetchedCollection {
        val match = nextDataRx.find(html) ?: error("Spotify embed data was not found")
        val root = JsonCodec.parseToJsonElement(match.groupValues[1]).jsonObject
        val entity =
            root["props"]?.jsonObject?.get("pageProps")?.jsonObject?.get("state")?.jsonObject
                ?.get("data")?.jsonObject?.get("entity")?.jsonObject
                ?: error("This Spotify link is private or unavailable")

        val title = entity["name"]?.jsonPrimitive?.contentOrNull ?: entity["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val owner = entity["subtitle"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val cover =
            largestImage(entity["coverArt"]?.jsonObject?.get("sources")?.jsonArray).ifEmpty {
                largestImage(entity["visualIdentity"]?.jsonObject?.get("image")?.jsonArray)
            }

        val rows = mutableListOf<Source>()
        if (kind == "track") {
            val artists =
                entity["artists"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { n -> n.isNotEmpty() } }
                    .orEmpty()
            val joined = artists.joinToString(", ").ifBlank { "Unknown artist" }
            val dur = (entity["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0) / 1000.0
            val year = entity["releaseDate"]?.jsonObject?.get("isoString")?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull() ?: 0
            rows += Source(
                provider = "spotify",
                id = id,
                title = title.ifBlank { "Spotify track" },
                uploader = joined,
                artist = joined,
                album = "",
                albumArtist = artists.firstOrNull().orEmpty(),
                year = year,
                trackNumber = 1,
                url = "https://open.spotify.com/track/$id",
                thumbnail = cover,
                duration = dur,
                playable = true,
            )
        } else {
            val albumName = if (kind == "album") title else ""
            val albumYear = entity["releaseDate"]?.jsonObject?.get("isoString")?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull() ?: 0
            entity["trackList"]?.jsonArray?.forEachIndexed { idx, el ->
                val item = el.jsonObject
                val tid = item["uri"]?.jsonPrimitive?.contentOrNull.orEmpty().split(':').getOrNull(2).orEmpty()
                val tTitle = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val subtitle = item["subtitle"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Unknown artist" }
                val dur = (item["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0) / 1000.0
                rows += Source(
                    provider = "spotify",
                    id = tid,
                    title = tTitle.ifBlank { "Unavailable track" },
                    uploader = subtitle,
                    artist = subtitle,
                    album = albumName,
                    albumArtist = subtitle.substringBefore(',').trim(),
                    year = albumYear,
                    trackNumber = if (kind == "album") idx + 1 else 0,
                    url = if (tid.isNotEmpty()) "https://open.spotify.com/track/$tid" else "",
                    thumbnail = cover,
                    duration = dur,
                    playable = tid.isNotEmpty() && tTitle.isNotBlank(),
                    reason = if (tid.isNotEmpty()) "" else "Unavailable track",
                )
            }
        }
        return FetchedCollection(title, owner, cover, rows)
    }

    internal fun unescapeJsString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '\\' || i + 1 >= raw.length) {
                sb.append(c)
                i++
                continue
            }
            when (val next = raw[i + 1]) {
                '\\', '\'', '"' -> { sb.append(next); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'x' -> {
                    val code = raw.substring(i + 2).take(2).takeIf { it.length == 2 }?.toIntOrNull(16)
                    if (code != null) { sb.append(code.toChar()); i += 4 } else { sb.append(next); i += 2 }
                }
                'u' -> {
                    if (i + 2 < raw.length && raw[i + 2] == '{') {
                        val end = raw.indexOf('}', i + 3)
                        val cp = if (end > i + 3) raw.substring(i + 3, end).toIntOrNull(16) else null
                        if (cp != null && Character.isValidCodePoint(cp)) {
                            sb.append(Character.toChars(cp))
                            i = end + 1
                        } else {
                            sb.append(next); i += 2
                        }
                    } else {
                        val code = raw.substring(i + 2).take(4).takeIf { it.length == 4 }?.toIntOrNull(16)
                        if (code != null) { sb.append(code.toChar()); i += 6 } else { sb.append(next); i += 2 }
                    }
                }
                else -> { sb.append(next); i += 2 }
            }
        }
        return sb.toString()
    }

    private fun generateTotp(secretStr: String, timestampMs: Long): String {
        val digits = StringBuilder()
        for (i in secretStr.indices) {
            digits.append(secretStr[i].code xor ((i % 33) + 9))
        }
        val counter = max(0L, timestampMs) / 30000L
        val counterBytes = ByteArray(8) { idx -> ((counter ushr ((7 - idx) * 8)) and 0xFF).toByte() }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(digits.toString().toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val digest = mac.doFinal(counterBytes)
        val offset = digest.last().toInt() and 0x0F
        val code =
            (((digest[offset].toInt() and 0x7F) shl 24) or
                ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                (digest[offset + 3].toInt() and 0xFF)) % 1000000
        return "%06d".format(code)
    }

    suspend fun fetch(baseHttp: OkHttpClient, rawUrl: String): FetchedCollection {
        var parsed = parseUrl(rawUrl) ?: error("Paste a public Spotify playlist, album, or track link")
        if (parsed.kind == "short") {
            val resolved =
                baseHttp.newCall(Request.Builder().url(parsed.url).header("User-Agent", BROWSER_UA).head().build())
                    .execute().use { it.request.url.toString() }
            parsed = parseUrl(resolved)?.takeIf { it.kind != "short" } ?: error("Could not resolve Spotify short link")
        }
        if (parsed.kind != "playlist") return fetchEmbed(baseHttp, parsed.kind, parsed.id)
        return try {
            fetchPlaylistPathfinder(baseHttp, parsed.id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fetchEmbed(baseHttp, "playlist", parsed.id)
        }
    }

    private fun fetchEmbed(http: OkHttpClient, kind: String, id: String): FetchedCollection {
        val req = Request.Builder().url("https://open.spotify.com/embed/$kind/$id").header("User-Agent", BROWSER_UA).build()
        val html = http.newCall(req).execute().use { r ->
            require(r.isSuccessful) { "Spotify returned HTTP ${r.code}" }
            r.body?.string().orEmpty()
        }
        return parseEmbedHtml(html, kind, id)
    }

    private suspend fun fetchPlaylistPathfinder(baseHttp: OkHttpClient, id: String): FetchedCollection {
        val jar =
            object : CookieJar {
                private val store = HashMap<String, List<Cookie>>()
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { store[url.host] = cookies }
                override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host].orEmpty()
            }
        val http = baseHttp.newBuilder().cookieJar(jar).build()
        val html =
            http.newCall(Request.Builder().url("https://open.spotify.com/playlist/$id").header("User-Agent", BROWSER_UA).build())
                .execute().use { r -> require(r.isSuccessful) { "HTTP ${r.code}" }; r.body?.string().orEmpty() }

        var serverTimeSec = System.currentTimeMillis() / 1000L
        var clientVersion = "1.3.2.52.g20a9e685"
        appCfgRx.find(html)?.let { m ->
            runCatching {
                val decoded = String(Base64.decode(m.groupValues[1].trim(), Base64.DEFAULT), Charsets.UTF_8)
                val cfg = JsonCodec.parseToJsonElement(decoded).jsonObject
                cfg["serverTime"]?.jsonPrimitive?.longOrNull?.let { serverTimeSec = it }
                cfg["clientVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { clientVersion = it }
            }
        }

        var contentsHash = FALLBACK_CONTENTS_HASH
        var metadataHash = ""
        var bestSecret = FALLBACK_SECRET
        var bestVer = FALLBACK_VER
        bundleRx.find(html)?.value?.let { bundleUrl ->
            runCatching {
                val js = http.newCall(Request.Builder().url(bundleUrl).header("User-Agent", BROWSER_UA).build())
                    .execute().use { it.body?.string().orEmpty() }
                contentsHashRx.find(js)?.groupValues?.getOrNull(1)?.let { contentsHash = it }
                metaHashRx.find(js)?.groupValues?.getOrNull(1)?.let { metadataHash = it }
                var foundVer = -1
                for (m in secretRx.findAll(js)) {
                    val v = m.groupValues[3].toIntOrNull() ?: continue
                    if (v > foundVer) {
                        foundVer = v
                        bestVer = v
                        bestSecret = unescapeJsString(m.groupValues[2])
                    }
                }
            }
        }

        val nowMs = System.currentTimeMillis()
        val tokenUrl =
            "https://open.spotify.com/api/token".toHttpUrl().newBuilder()
                .addQueryParameter("reason", "init")
                .addQueryParameter("productType", "web_player")
                .addQueryParameter("totp", generateTotp(bestSecret, nowMs))
                .addQueryParameter("totpServer", generateTotp(bestSecret, serverTimeSec * 1000L))
                .addQueryParameter("totpVer", bestVer.toString())
                .build()
        val tokenJson =
            http.newCall(
                Request.Builder().url(tokenUrl)
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", "https://open.spotify.com/playlist/$id")
                    .header("spotify-app-version", clientVersion)
                    .header("app-platform", "WebPlayer")
                    .build()
            ).execute().use { r -> require(r.isSuccessful) { "Token HTTP ${r.code}" }; r.body?.string().orEmpty() }
        val token = JsonCodec.parseToJsonElement(tokenJson).jsonObject["accessToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(token.isNotEmpty()) { "Missing Spotify session token" }

        var title = ""
        var owner = ""
        var cover = ""
        if (metadataHash.isNotEmpty()) {
            runCatching {
                val metaUrl =
                    "https://api-partner.spotify.com/pathfinder/v1/query".toHttpUrl().newBuilder()
                        .addQueryParameter("operationName", "fetchPlaylistMetadata")
                        .addQueryParameter("variables", """{"uri":"spotify:playlist:$id","offset":0,"limit":1}""")
                        .addQueryParameter("extensions", """{"persistedQuery":{"version":1,"sha256Hash":"$metadataHash"}}""")
                        .build()
                val raw =
                    http.newCall(
                        Request.Builder().url(metaUrl)
                            .header("User-Agent", BROWSER_UA)
                            .header("Authorization", "Bearer $token")
                            .header("app-platform", "WebPlayer")
                            .build()
                    ).execute().use { it.body?.string().orEmpty() }
                val pv2 = JsonCodec.parseToJsonElement(raw).jsonObject["data"]?.jsonObject?.get("playlistV2")?.jsonObject
                if (pv2 != null) {
                    title = pv2["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    owner = pv2["ownerV2"]?.jsonObject?.get("data")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                    cover = largestImage(pv2["images"]?.jsonObject?.get("items")?.jsonArray?.firstOrNull()?.jsonObject?.get("sources")?.jsonArray)
                }
            }
        }

        val rows = mutableListOf<Source>()
        var offset = 0
        val pageSize = 50
        var total = Int.MAX_VALUE
        while (offset < total) {
            val pageUrl =
                "https://api-partner.spotify.com/pathfinder/v1/query".toHttpUrl().newBuilder()
                    .addQueryParameter("operationName", "fetchPlaylistContents")
                    .addQueryParameter("variables", """{"uri":"spotify:playlist:$id","offset":$offset,"limit":$pageSize}""")
                    .addQueryParameter("extensions", """{"persistedQuery":{"version":1,"sha256Hash":"$contentsHash"}}""")
                    .build()
            val raw =
                http.newCall(
                    Request.Builder().url(pageUrl)
                        .header("User-Agent", BROWSER_UA)
                        .header("Authorization", "Bearer $token")
                        .header("app-platform", "WebPlayer")
                        .build()
                ).execute().use { r ->
                    if (!r.isSuccessful) error("Pathfinder HTTP ${r.code}")
                    r.body?.string().orEmpty()
                }
            val content =
                JsonCodec.parseToJsonElement(raw).jsonObject["data"]?.jsonObject
                    ?.get("playlistV2")?.jsonObject?.get("content")?.jsonObject
                    ?: break
            total = content["totalCount"]?.jsonPrimitive?.intOrNull ?: total
            val items = content["items"]?.jsonArray ?: break
            if (items.isEmpty()) break
            for (el in items) {
                val data = el.jsonObject["itemV2"]?.jsonObject?.get("data")?.jsonObject ?: continue
                val uri = data["uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (!uri.startsWith("spotify:track:")) continue
                val tid = uri.split(':').getOrNull(2).orEmpty()
                val tName = data["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val artists =
                    data["artists"]?.jsonObject?.get("items")?.jsonArray?.mapNotNull {
                        it.jsonObject["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { n -> n.isNotEmpty() }
                    }.orEmpty()
                val joined = artists.joinToString(", ").ifBlank { "Unknown artist" }
                val albumObj = data["albumOfTrack"]?.jsonObject
                val albumName = albumObj?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                val trackCover = largestImage(albumObj?.get("coverArt")?.jsonObject?.get("sources")?.jsonArray).ifEmpty { cover }
                val durMs =
                    data["trackDuration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.doubleOrNull
                        ?: data["duration"]?.jsonObject?.get("totalMilliseconds")?.jsonPrimitive?.doubleOrNull
                        ?: 0.0
                val trackNum = data["trackNumber"]?.jsonPrimitive?.intOrNull ?: 0
                rows += Source(
                    provider = "spotify",
                    id = tid,
                    title = tName.ifBlank { "Unavailable track" },
                    uploader = joined,
                    artist = joined,
                    album = albumName,
                    albumArtist = artists.firstOrNull().orEmpty(),
                    trackNumber = trackNum,
                    url = "https://open.spotify.com/track/$tid",
                    thumbnail = trackCover,
                    duration = durMs / 1000.0,
                    playable = tid.isNotEmpty() && tName.isNotBlank(),
                )
            }
            offset += items.size
            if (items.size < pageSize) break
            delay(150)
        }
        require(rows.isNotEmpty()) { "No tracks returned by Spotify Pathfinder" }
        return FetchedCollection(title.ifBlank { "Spotify Playlist" }, owner, cover, rows)
    }
}
