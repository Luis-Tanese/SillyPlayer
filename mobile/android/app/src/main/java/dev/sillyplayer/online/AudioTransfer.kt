package dev.sillyplayer.online

import dev.sillyplayer.sync.SyncHttpException
import dev.sillyplayer.sync.SyncPausedException
import dev.sillyplayer.sync.retrySyncNetwork
import dev.sillyplayer.sync.syncResponse
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

internal class AudioTransferInterruptedException(cause: Exception) : IOException(
    "Connection interrupted. Download progress is kept; tap Retry to continue.", cause,
)

private inline fun <T> audioStorage(action: () -> T): T = try {
    action()
} catch (error: IOException) {
    throw IllegalStateException("Cannot write download storage: ${error.message}", error)
}

private data class ByteSlice(val start: Long, val end: Long)

// parallel 512 KiB ranged chunks bypass youtube single-stream throttling and get progress moving fast on flaky mobile data
suspend fun transferAudio(
    http: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    file: File,
    youtube: Boolean,
    knownLength: Long = -1L,
    progress: suspend (Long, Long) -> Unit,
) {
    check(!file.exists() || file.isFile) { "The download destination is not a file" }
    val probeBytes = 256L * 1024L
    val sliceBytes = 512L * 1024L
    val parallelWorkers = if (youtube) 6 else 4
    val validator = File(file.parentFile, file.name + ".etag")
    val source = File(file.parentFile, file.name + ".source")
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun savedValidator(): String? = audioStorage {
        validator.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.startsWith('"') && it.endsWith('"') }
    }
    fun reset() = audioStorage {
        if (file.exists()) FileOutputStream(file, false).close()
        if (validator.exists()) check(validator.delete()) { "Cannot reset the download validator" }
    }

    val previousSource = audioStorage { source.takeIf { it.isFile }?.readText() }
    if (file.length() > 0 && (previousSource != null && previousSource != fingerprint ||
            previousSource == null && savedValidator() == null)) reset()
    audioStorage { source.writeText(fingerprint) } // no signed URL or request credentials on disk

    val transport = http.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun buildRequest(rangeHeader: String?, ifRange: String? = null): Request {
        val req = Request.Builder().url(url).header("Accept-Encoding", "identity")
        headers.forEach { (key, value) -> req.header(key, value) }
        if (rangeHeader != null) req.header("Range", rangeHeader)
        if (ifRange != null) req.header("If-Range", ifRange)
        return req.build()
    }

    try {
        // skip the serial probe round-trip when innertube already supplied the exact youtube byte length
        val existingLen = file.takeIf { it.isFile }?.length() ?: 0L
        var probeTotal = if (youtube && knownLength > 0L) knownLength else -1L
        var probeEnd = -1L
        var probeTag: String? = null
        var rangeRejected = false
        var finishedInProbe = false

        val initialStart = if (!youtube && existingLen > 0L && savedValidator() != null) existingLen else 0L
        if (initialStart == 0L) reset()

        if (probeTotal <= 0L) retrySyncNetwork {
            currentCoroutineContext().ensureActive()
            val req =
                if (initialStart > 0L) buildRequest("bytes=$initialStart-", savedValidator())
                else buildRequest("bytes=0-${probeBytes - 1}")
            syncResponse(transport, req) { response ->
                if (response.code == 416 && initialStart == 0L) {
                    rangeRejected = true
                    return@syncResponse
                }
                if (response.code == 416 && initialStart > 0L) {
                    val size = Regex("bytes \\*/(\\d+)")
                        .matchEntire(response.header("Content-Range").orEmpty())
                        ?.groupValues?.get(1)?.toLongOrNull()
                    if (size == initialStart) {
                        finishedInProbe = true
                        progress(initialStart, initialStart)
                        return@syncResponse
                    }
                    reset()
                    rangeRejected = true
                    return@syncResponse
                }
                if (!response.isSuccessful) throw SyncHttpException(response.code, "HTTP ${response.code}")
                val body = response.body ?: error("Empty audio response")
                val eTag = response.header("ETag")?.takeIf { !it.startsWith("W/") }
                probeTag = eTag
                audioStorage {
                    if (eTag != null) validator.writeText(eTag)
                    else if (response.code != 206 && validator.exists()) validator.delete()
                }

                if (response.code == 206) {
                    val m = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                        .matchEntire(response.header("Content-Range").orEmpty())
                    require(m != null && m.groupValues[1].toLong() == initialStart) { "Invalid audio byte range" }
                    val end = m.groupValues[2].toLong()
                    val total = m.groupValues[3].toLong()
                    require(end >= initialStart && end < total) { "Invalid audio byte range" }
                    probeTotal = total
                    probeEnd = end
                    var done = initialStart
                    body.byteStream().use { input ->
                        val out = audioStorage { FileOutputStream(file, initialStart > 0L) }
                        try {
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                require(done + n <= end + 1) { "Audio exceeded its byte range" }
                                audioStorage { out.write(buf, 0, n) }
                                done += n
                                progress(done, total)
                            }
                            if (done == total) audioStorage { out.fd.sync() }
                        } finally {
                            audioStorage { out.close() }
                        }
                    }
                    if (done != end + 1) throw EOFException("Initial audio chunk ended early")
                    if (done == total) finishedInProbe = true
                } else {
                    // server returned 200 OK; stream full response cleanly in one pass
                    var done = 0L
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        val out = audioStorage { FileOutputStream(file, false) }
                        try {
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                audioStorage { out.write(buf, 0, n) }
                                done += n
                                progress(done, total)
                            }
                            audioStorage { out.fd.sync() }
                        } finally {
                            audioStorage { out.close() }
                        }
                    }
                    if (total >= 0 && done != total) throw EOFException("The audio transfer ended early")
                    finishedInProbe = true
                }
            }
        }

        if (finishedInProbe) return

        // plain GET fallback if server rejected Range header completely
        if (rangeRejected || probeTotal <= 0L) {
            retrySyncNetwork(onRetry = { reset() }) {
                currentCoroutineContext().ensureActive()
                syncResponse(transport, buildRequest(null)) { response ->
                    if (!response.isSuccessful) throw SyncHttpException(response.code, "HTTP ${response.code}")
                    val body = response.body ?: error("Empty audio response")
                    val total = body.contentLength()
                    var done = 0L
                    body.byteStream().use { input ->
                        val out = audioStorage { FileOutputStream(file, false) }
                        try {
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                audioStorage { out.write(buf, 0, n) }
                                done += n
                                progress(done, total)
                            }
                            audioStorage { out.fd.sync() }
                        } finally {
                            audioStorage { out.close() }
                        }
                    }
                    if (total >= 0 && done != total) throw EOFException("The audio transfer ended early")
                }
            }
            return
        }

        // fan out remaining slices across parallel workers writing at exact offsets
        val slices = ArrayList<ByteSlice>()
        var cursor = probeEnd + 1
        while (cursor < probeTotal) {
            val end = minOf(probeTotal - 1, cursor + sliceBytes - 1)
            slices += ByteSlice(cursor, end)
            cursor = end + 1
        }
        val totalDone = AtomicLong((probeEnd + 1).coerceAtLeast(0L))
        val nextSlice = AtomicInteger(0)
        val writeLock = Any()
        val raf = audioStorage { RandomAccessFile(file, "rw").apply { setLength(probeTotal) } }
        try {
            val workerCount = minOf(parallelWorkers, slices.size)
            coroutineScope {
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        val readBuf = ByteArray(32 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val idx = nextSlice.getAndIncrement()
                            if (idx >= slices.size) break
                            val slice = slices[idx]
                            val expectedLen = (slice.end - slice.start + 1).toInt()
                            val chunkData = ByteArray(expectedLen)
                            retrySyncNetwork {
                                currentCoroutineContext().ensureActive()
                                var received = 0
                                try {
                                    syncResponse(transport, buildRequest("bytes=${slice.start}-${slice.end}", probeTag)) { response ->
                                        val okSingleFull = response.code == 200 && slices.size == 1 && slice.start == 0L
                                        if (response.code != 206 && !okSingleFull) {
                                            throw SyncHttpException(response.code, "HTTP ${response.code}")
                                        }
                                        val body = response.body ?: error("Empty slice response")
                                        body.byteStream().use { input ->
                                            while (received < expectedLen) {
                                                currentCoroutineContext().ensureActive()
                                                val toRead = minOf(readBuf.size, expectedLen - received)
                                                val n = input.read(readBuf, 0, toRead)
                                                if (n < 0) break
                                                System.arraycopy(readBuf, 0, chunkData, received, n)
                                                received += n
                                                val currentTotal = totalDone.addAndGet(n.toLong())
                                                progress(currentTotal, probeTotal)
                                            }
                                        }
                                        if (received != expectedLen) throw EOFException("Audio slice ended early")
                                    }
                                } catch (e: Exception) {
                                    if (received > 0) totalDone.addAndGet(-received.toLong())
                                    throw e
                                }
                            }
                            synchronized(writeLock) {
                                audioStorage {
                                    raf.seek(slice.start)
                                    raf.write(chunkData, 0, expectedLen)
                                }
                            }
                        }
                    }
                }
            }
            audioStorage { raf.fd.sync() }
        } finally {
            audioStorage { raf.close() }
        }
    } catch (error: SyncPausedException) {
        throw AudioTransferInterruptedException(error)
    }
}
