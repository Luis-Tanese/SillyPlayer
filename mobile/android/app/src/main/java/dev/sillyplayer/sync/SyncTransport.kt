package dev.sillyplayer.sync

import dev.sillyplayer.data.JsonCodec
import dev.sillyplayer.data.Outbox
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.cert.CertificateException
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLException
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val SYNC_BATCH_OPERATIONS = 100
internal const val SYNC_BATCH_BYTES = 1024 * 1024
private const val SYNC_REQUEST_BYTES = 8 * 1024 * 1024

internal data class SyncBatch(val entries: List<Outbox>, val body: JsonObject)

// the target is soft for a single large playlist order so the protocol ceiling is hard (bricked up even)
internal fun nextSyncBatch(pending: List<Outbox>, scoped: Boolean = false): SyncBatch {
    val entries = ArrayList<Outbox>(minOf(pending.size, SYNC_BATCH_OPERATIONS))
    val operations = ArrayList<JsonElement>(entries.size)
    var bytes = "{\"operations\":[],\"scoped\":true}".toByteArray().size
    for (entry in pending) {
        if (entries.size == SYNC_BATCH_OPERATIONS) break
        val wire = buildJsonObject {
            put("opId", entry.opId)
            put("entity", entry.entity)
            put("key", entry.key)
            put("base", entry.base)
            put("payload", entry.payload?.let { JsonCodec.parseToJsonElement(it) } ?: JsonNull)
        }
        val size = wire.toString().toByteArray(Charsets.UTF_8).size
        require(size + 32 <= SYNC_REQUEST_BYTES) {
            "A ${entry.entity} change is too large to sync. Reduce its playlist size and retry."
        }
        val next = bytes + size + if (entries.isEmpty()) 0 else 1
        if (entries.isNotEmpty() && next > SYNC_BATCH_BYTES) break
        entries += entry
        operations += wire
        bytes = next
    }
    return SyncBatch(
        entries,
        buildJsonObject {
            put("operations", JsonArray(operations))
            if (scoped) put("scoped", true)
        },
    )
}

internal class SyncHttpException(val status: Int, message: String) : IOException(message)
internal class SyncPausedException(cause: Exception) : IOException(
    "Connection interrupted. Progress is saved; tap Resume to continue.", cause,
)

internal fun transientSyncFailure(error: Exception): Boolean {
    if (error is SyncHttpException) return error.status in setOf(408, 429, 500, 502, 503, 504)
    if (error !is IOException || error is SyncPausedException) return false
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is SSLException || cause is CertificateException) return false
        cause = cause.cause
    }
    return true
}

internal fun gzipBytes(raw: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(raw.size / 2 + 64)
    GZIPOutputStream(out).use { it.write(raw) }
    return out.toByteArray()
}

// dynamically adapts chunk sizes and parallelism so shaky wifi stays moving while fast LAN/USB saturates the link
internal class SyncTransferPacer(preferFastStart: Boolean = false) {
    private var ewmaBps = if (preferFastStart) 6_000_000.0 else 0.0
    private var errors = 0
    private var lastErrorNs = 0L

    @Synchronized fun recordTransfer(bytes: Long, elapsedNs: Long) {
        if (bytes <= 0L || elapsedNs <= 0L) return
        val instant = (bytes / (elapsedNs / 1e9)).coerceIn(1_024.0, 500_000_000.0)
        ewmaBps = if (ewmaBps <= 0.0) instant else ewmaBps * 0.65 + instant * 0.35
        if (errors > 0 && System.nanoTime() - lastErrorNs > 6_000_000_000L) errors--
    }

    @Synchronized fun recordTransientError() {
        errors = (errors + 1).coerceAtMost(6)
        lastErrorNs = System.nanoTime()
        if (ewmaBps > 0.0) ewmaBps = (ewmaBps * 0.5).coerceAtLeast(16_384.0)
    }

    @Synchronized fun uploadChunkBytes(): Int = when {
        errors >= 2 || (ewmaBps > 0.0 && ewmaBps < 110_000.0) -> 64 * 1024
        errors >= 1 || (ewmaBps > 0.0 && ewmaBps < 260_000.0) -> 128 * 1024
        ewmaBps <= 0.0 -> 256 * 1024
        ewmaBps >= 10_000_000.0 -> 4 * 1024 * 1024
        ewmaBps >= 3_000_000.0 -> 2 * 1024 * 1024
        ewmaBps >= 1_000_000.0 -> 1024 * 1024
        ewmaBps >= 350_000.0 -> 512 * 1024
        else -> 256 * 1024
    }

    @Synchronized fun targetConcurrency(): Int = when {
        errors >= 2 || (ewmaBps > 0.0 && ewmaBps < 120_000.0) -> 1
        errors >= 1 || (ewmaBps > 0.0 && ewmaBps < 350_000.0) -> 2
        ewmaBps >= 3_000_000.0 && errors == 0 -> 6
        else -> 4
    }

    @Synchronized fun speedLabel(): String = when {
        ewmaBps <= 0.0 -> ""
        ewmaBps >= 1_048_576.0 -> "%.1f MiB/s".format(ewmaBps / 1_048_576.0)
        else -> "%.0f KiB/s".format(ewmaBps / 1024.0)
    }
}

internal class AdaptiveTransferGate(private val pacer: SyncTransferPacer) {
    private val mutex = Mutex()
    private var active = 0
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    suspend fun <T> withPermit(block: suspend () -> T): T {
        val waiter = mutex.withLock {
            if (active < pacer.targetConcurrency() && waiters.isEmpty()) { active++; null }
            else CompletableDeferred<Unit>().also { waiters.addLast(it) }
        }
        if (waiter != null) try { waiter.await() } catch (e: Throwable) {
            withContext(NonCancellable) {
                val handedOff = mutex.withLock {
                    !waiters.remove(waiter) && waiter.isCompleted && !waiter.isCancelled
                }
                if (handedOff) release()
            }
            throw e
        }
        return try { block() } finally { withContext(NonCancellable) { release() } }
    }

    private suspend fun release() {
        mutex.withLock {
            active = (active - 1).coerceAtLeast(0)
            while (active < pacer.targetConcurrency() && waiters.isNotEmpty()) {
                val next = waiters.removeFirst()
                // complete inside mutex and only count active when handoff actually succeeds
                if (next.complete(Unit)) active++
            }
        }
    }
}

internal suspend fun <T> retrySyncNetwork(
    maxAttempts: Int = 10,
    onRetry: (Int) -> Unit = {},
    wait: suspend (Long) -> Unit = { delay(it) },
    operation: suspend () -> T,
): T {
    var attempt = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return operation()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!transientSyncFailure(error)) throw error
            if (attempt == maxAttempts) throw SyncPausedException(error)
            onRetry(++attempt)
            // fast capped jittered backoff keeps byte-resumable transfers moving on flaky wifi instead of stalling for 15s
            val base = minOf(4_000L, 250L shl minOf(attempt - 1, 4))
            wait((base * Random.nextDouble(.8, 1.2)).toLong().coerceAtMost(4_000L))
        }
    }
}

// cancellation covers both waiting for headers and streaming the body
internal suspend fun <T> syncResponse(
    http: OkHttpClient,
    request: Request,
    consume: suspend (Response) -> T,
): T = withContext(Dispatchers.IO) {
    coroutineScope {
        val call = http.newCall(request)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { consume(it) }
        } catch (error: IOException) {
            // OkHttp reports a cancelled socket as IOException
            // preserve coroutine cancellation so it cannot fail a parent scope or become a retry
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            cancellation.cancel()
        }
    }
}

internal fun syncJson(response: Response): JsonObject {
    val text = response.body?.string().orEmpty()
    val document = runCatching { JsonCodec.parseToJsonElement(text) as? JsonObject }.getOrNull()
    if (!response.isSuccessful) {
        throw SyncHttpException(response.code,
            document?.get("error")?.jsonPrimitive?.contentOrNull ?: "Sync HTTP ${response.code}")
    }
    require(document != null) { "Desktop returned an invalid sync response" }
    document["error"]?.jsonPrimitive?.contentOrNull?.let { error(it) }
    return document
}
