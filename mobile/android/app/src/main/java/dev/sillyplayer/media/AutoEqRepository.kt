package dev.sillyplayer.media

import dev.sillyplayer.Graph
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlin.math.*

data class AutoEqEntry(val name: String, val source: String, val path: String)
data class AutoEqProfile(val name: String, val gains: List<Float>, val preampDb: Float)

private val eqFreqs = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
private const val AUTOEQ_BASE = "https://raw.githubusercontent.com/jaakkopasanen/AutoEq/master/results/"
// grab the raw target before stripping leading dot-slash
// the old optional-dot regex literally ate the first dot of parent traversal and let it sneak past
private val indexLineRe = Regex("\\[([^\\]]+)]\\(([^)]+)\\)")
private val preampRe = Regex("Preamp:\\s*([+-]?\\d+(?:\\.\\d+)?)\\s*dB", RegexOption.IGNORE_CASE)
private val filterRe = Regex("Filter\\s+\\d+:\\s*ON\\s+\\w+\\s+Fc\\s+(\\d+(?:\\.\\d+)?)\\s*Hz\\s+Gain\\s+([+-]?\\d+(?:\\.\\d+)?)\\s*dB", RegexOption.IGNORE_CASE)
private val graphicRe = Regex("GraphicEQ:\\s*(.+)", RegexOption.IGNORE_CASE)
private fun roundTenth(v: Double) = (((v * 10.0).roundToInt() / 10.0).coerceIn(-12.0, 12.0)).toFloat()

// escape literal + before URLDecoder so headphone names with + do not turn into spaces
private fun decodePathSegment(raw: String): String =
    runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

private fun safeRelativeAutoEqPath(path: String): Boolean {
    if (path.isEmpty() || path.length > 512 || '\\' in path || '?' in path || '#' in path) return false
    val parts = path.split('/').filter { it.isNotEmpty() }
    if (parts.size < 2) return false
    return parts.all { raw ->
        val decoded = decodePathSegment(raw)
        decoded.isNotEmpty() && decoded != "." && decoded != ".." && '/' !in decoded && '\\' !in decoded &&
            decoded.all { it.code >= 0x20 && it.code != 0x7F }
    }
}

fun parseAutoEqIndex(markdown: String): List<AutoEqEntry> =
    markdown.lineSequence().mapNotNull { line ->
        val m = indexLineRe.find(line) ?: return@mapNotNull null
        val name = m.groupValues[1].trim()
        val path = m.groupValues[2].trim().removePrefix("./").removePrefix("/")
        val source = path.substringBefore('/', "")
        if (name.isEmpty() || source.isEmpty() || path.startsWith("http") || !safeRelativeAutoEqPath(path)) null else AutoEqEntry(name, source, path)
    }.toList()

fun parseAutoEqProfile(name: String, text: String): AutoEqProfile? {
    var preamp = preampRe.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.coerceIn(-12.0, 12.0) ?: 0.0
    val accum = DoubleArray(10)
    val hits = IntArray(10)
    var matched = 0
    for (m in filterRe.findAll(text)) {
        val f = m.groupValues[1].toDoubleOrNull() ?: continue
        val g = m.groupValues[2].toDoubleOrNull() ?: continue
        if (!f.isFinite() || f <= 0.0 || !g.isFinite()) continue
        val best = eqFreqs.indices.minBy { abs(ln(f) - ln(eqFreqs[it])) }
        accum[best] += g
        hits[best]++
        matched++
    }
    if (matched > 0) return AutoEqProfile(name, List(10) { i -> roundTenth(if (hits[i] > 0) accum[i] / hits[i] else 0.0) }, roundTenth(preamp))
    val pts = graphicRe.find(text)?.groupValues?.get(1)?.split(';')?.mapNotNull { pair ->
        val p = pair.trim().split(Regex("\\s+"))
        val f = p.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
        val g = p.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
        if (f.isFinite() && f > 0.0 && g.isFinite()) f to g else null
    }?.sortedBy { it.first }.orEmpty()
    if (pts.isEmpty()) return null
    var peak = 0.0
    val gains = List(10) { i ->
        val tf = eqFreqs[i]
        val raw = when {
            tf <= pts.first().first -> pts.first().second
            tf >= pts.last().first -> pts.last().second
            else -> {
                val idx = pts.indexOfFirst { it.first >= tf }.coerceAtLeast(1)
                val (f0, g0) = pts[idx - 1]
                val (f1, g1) = pts[idx]
                val span = ln(f1) - ln(f0)
                g0 + (if (span > 1e-6) (ln(tf) - ln(f0)) / span else 0.0) * (g1 - g0)
            }
        }
        val rounded = roundTenth(raw)
        peak = max(peak, rounded.toDouble())
        rounded
    }
    if (abs(preamp) < 0.01 && peak > 0.0) preamp = -peak
    return AutoEqProfile(name, gains, roundTenth(preamp))
}

class AutoEqRepository(private val g: Graph) {
    private val cacheFile = File(g.context.cacheDir, "autoeq-index.md")
    @Volatile private var cachedIndex: List<AutoEqEntry> = emptyList()

    private fun pctEncode(seg: String) =
        URLEncoder.encode(decodePathSegment(seg), "UTF-8").replace("+", "%20")

    suspend fun search(query: String): List<AutoEqEntry> = withContext(Dispatchers.IO) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return@withContext emptyList()
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        loadOrFetchIndex().mapNotNull { e ->
            val hay = "${e.name} ${e.source}".lowercase()
            if (tokens.any { it !in hay }) return@mapNotNull null
            val ln = e.name.lowercase()
            val score = (if (ln == q) 100 else if (ln.startsWith(q)) 60 else if (q in ln) 30 else 0) +
                (if (e.source.equals("oratory1990", true)) 15 else if (e.source.equals("crinacle", true)) 10 else 0)
            score to e
        }.sortedWith(compareByDescending<Pair<Int, AutoEqEntry>> { it.first }.thenBy { it.second.name.lowercase() })
            .take(30).map { it.second }
    }

    suspend fun fetchProfile(entry: AutoEqEntry): AutoEqProfile = withContext(Dispatchers.IO) {
        val cleanPath = entry.path.trim()
        require(safeRelativeAutoEqPath(cleanPath)) { "Invalid AutoEQ profile path" }
        val dir = cleanPath.split('/').filter { it.isNotEmpty() }.joinToString("/") { pctEncode(it) }
        val leaf = decodePathSegment(cleanPath.substringAfterLast('/'))
        val base = "$AUTOEQ_BASE$dir/"
        val text = fetchText(base + pctEncode("$leaf FixedBandEQ.txt"), 128 * 1024)
            ?: fetchText(base + pctEncode("$leaf GraphicEQ.txt"), 128 * 1024)
            ?: error("Could not download AutoEQ profile")
        parseAutoEqProfile(entry.name, text) ?: error("Could not parse AutoEQ profile")
    }

    private fun loadOrFetchIndex(): List<AutoEqEntry> {
        val fresh = cacheFile.isFile && System.currentTimeMillis() - cacheFile.lastModified() < 7L * 86400_000L
        if (cachedIndex.isNotEmpty() && fresh) return cachedIndex
        if (fresh) parseAutoEqIndex(cacheFile.readText()).takeIf { it.isNotEmpty() }?.let { cachedIndex = it; return it }
        fetchText("${AUTOEQ_BASE}INDEX.md", 4 * 1024 * 1024)?.let { txt ->
            parseAutoEqIndex(txt).takeIf { it.isNotEmpty() }?.let {
                runCatching { cacheFile.writeText(txt) }
                cachedIndex = it
                return it
            }
        }
        return cachedIndex.ifEmpty { if (cacheFile.isFile) parseAutoEqIndex(cacheFile.readText()) else error("Could not load AutoEQ headphone index") }
    }

    private fun fetchText(url: String, maxBytes: Int): String? = runCatching {
        if (!url.startsWith(AUTOEQ_BASE)) return@runCatching null
        g.online.http.newCall(Request.Builder().url(url).header("User-Agent", "SillyPlayer").build()).execute()
            .use { resp ->
                if (!resp.isSuccessful) return@use null
                val stream = resp.body?.byteStream() ?: return@use null
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return@use null
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
    }.getOrNull()
}
