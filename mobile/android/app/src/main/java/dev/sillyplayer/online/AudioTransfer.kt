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

private fun validateAudioResponse(response: okhttp3.Response) {
    val type = response.header("Content-Type").orEmpty().lowercase()
    require(
        !type.startsWith("text/") &&
            !type.contains("html") &&
            !type.contains("json") &&
            !type.contains("mpegurl") &&
            !type.contains("dash+xml") &&
            !type.contains("scpls") &&
            response.header("icy-name") == null &&
            response.header("icy-metaint") == null
    ) {
        "Use a finite audio file URL; web pages, playlists and radio streams are unsupported"
    }
}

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
    val slicesFile = File(file.parentFile, file.name + ".slices")
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun savedValidator(): String? = audioStorage {
        validator.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.startsWith('"') && it.endsWith('"') }
    }
    fun reset() = audioStorage {
        if (file.exists()) FileOutputStream(file, false).close()
        if (validator.exists()) check(validator.delete()) { "Cannot reset the download validator" }
        if (slicesFile.exists()) check(slicesFile.delete()) { "Cannot reset the download staging file" }
    }

    val previousSource = audioStorage { source.takeIf { it.isFile }?.readText() }
    // wipe any leftover sparse staging file so resume never treats incomplete pre-allocated bytes as finished
    if (slicesFile.exists() ||
        (file.length() > 0 && (previousSource != null && previousSource != fingerprint ||
            previousSource == null && savedValidator() == null))
    ) reset()
    audioStorage { source.writeText(fingerprint) } // no signed URL or request credentials on disk

    val signedFamily = if (youtube) extractSignedIpFamily(url) else 0
    val transport = http.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .apply { if (signedFamily != 0) dns(GoogleVideoFamilyDns { signedFamily }) }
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
        var currentStart = initialStart
        var probeRestarted = false

        while (probeTotal <= 0L && !rangeRejected && !finishedInProbe) {
            var restartProbe = false
            val expectedSavedTag = if (currentStart > 0L) savedValidator() else null
            retrySyncNetwork(
                onRetry = {
                    probeTotal = -1L
                    probeEnd = -1L
                    // truncate back to resume offset before retrying so mid-probe failures never duplicate bytes
                    if (currentStart > 0L) {
                        audioStorage { RandomAccessFile(file, "rw").use { it.setLength(currentStart) } }
                    } else {
                        reset()
                    }
                },
            ) {
                currentCoroutineContext().ensureActive()
                val reqStart = currentStart
                val req =
                    if (reqStart > 0L) buildRequest("bytes=$reqStart-", expectedSavedTag)
                    else buildRequest("bytes=0-${probeBytes - 1}")
                syncResponse(transport, req) { response ->
                    if (response.code == 416 && reqStart == 0L) {
                        rangeRejected = true
                        return@syncResponse
                    }
                    if (response.code == 416 && reqStart > 0L) {
                        val size = Regex("bytes \\*/(\\d+)")
                            .matchEntire(response.header("Content-Range").orEmpty())
                            ?.groupValues?.get(1)?.toLongOrNull()
                        val eTag = response.header("ETag")?.takeIf { !it.startsWith("W/") }
                        val tagMatches = expectedSavedTag == null || eTag == expectedSavedTag
                        if (size == reqStart && tagMatches) {
                            finishedInProbe = true
                            progress(reqStart, reqStart)
                            return@syncResponse
                        }
                        reset()
                        currentStart = 0L
                        rangeRejected = true
                        return@syncResponse
                    }
                    if (!response.isSuccessful) throw SyncHttpException(response.code, "HTTP ${response.code}")
                    val body = response.body ?: error("Empty audio response")
                    val eTag = response.header("ETag")?.takeIf { !it.startsWith("W/") }

                    if (response.code == 206) {
                        if (reqStart > 0L && expectedSavedTag != null && eTag != expectedSavedTag) {
                            // server ignored If-Range and returned partial bytes from a changed resource
                            require(!probeRestarted) { "Server returned an unsafe partial audio response" }
                            probeRestarted = true
                            currentStart = 0L
                            reset()
                            restartProbe = true
                            return@syncResponse
                        }
                        validateAudioResponse(response)
                        val m = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                            .matchEntire(response.header("Content-Range").orEmpty())
                        val start = m?.groupValues?.get(1)?.toLongOrNull()
                        val end = m?.groupValues?.get(2)?.toLongOrNull()
                        val total = m?.groupValues?.get(3)?.toLongOrNull()
                        require(start == reqStart && end != null && total != null && end >= reqStart && end < total) {
                            "Invalid audio byte range"
                        }
                        probeTag = eTag
                        audioStorage {
                            if (eTag != null) validator.writeText(eTag)
                        }
                        probeTotal = total
                        probeEnd = end
                        var done = reqStart
                        body.byteStream().use { input ->
                            val out = audioStorage { FileOutputStream(file, reqStart > 0L) }
                            var streamError: Throwable? = null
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
                            } catch (t: Throwable) {
                                streamError = t
                                throw t
                            } finally {
                                if (streamError != null) runCatching { out.close() }
                                else audioStorage { out.close() }
                            }
                        }
                        if (done != end + 1) throw EOFException("Initial audio chunk ended early")
                        if (done == total) finishedInProbe = true
                    } else if (response.code == 200) {
                        // server returned 200 OK; stream full response cleanly in one pass
                        validateAudioResponse(response)
                        val total = body.contentLength()
                        require(total != 0L) { "Server returned an empty audio response" }
                        currentStart = 0L
                        probeTag = eTag
                        audioStorage {
                            if (eTag != null) validator.writeText(eTag)
                            else if (validator.exists()) validator.delete()
                        }
                        var done = 0L
                        body.byteStream().use { input ->
                            val out = audioStorage { FileOutputStream(file, false) }
                            var streamError: Throwable? = null
                            try {
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (total > 0L) require(done + n <= total) { "Server sent more audio bytes than declared" }
                                    audioStorage { out.write(buf, 0, n) }
                                    done += n
                                    progress(done, total)
                                }
                                audioStorage { out.fd.sync() }
                            } catch (t: Throwable) {
                                streamError = t
                                throw t
                            } finally {
                                if (streamError != null) runCatching { out.close() }
                                else audioStorage { out.close() }
                            }
                        }
                        if (total >= 0 && done != total) throw EOFException("The audio transfer ended early")
                        require(done > 0L) { "Server returned an empty audio response" }
                        finishedInProbe = true
                    } else {
                        throw SyncHttpException(response.code, "HTTP ${response.code}")
                    }
                }
            }
            if (!restartProbe) break
        }

        if (finishedInProbe) return

        // plain GET fallback if server rejected Range header completely
        if (rangeRejected || probeTotal <= 0L) {
            retrySyncNetwork(onRetry = { reset() }) {
                currentCoroutineContext().ensureActive()
                syncResponse(transport, buildRequest(null)) { response ->
                    if (!response.isSuccessful || response.code != 200) throw SyncHttpException(response.code, "HTTP ${response.code}")
                    validateAudioResponse(response)
                    val body = response.body ?: error("Empty audio response")
                    val total = body.contentLength()
                    require(total != 0L) { "Server returned an empty audio response" }
                    var done = 0L
                    body.byteStream().use { input ->
                        val out = audioStorage { FileOutputStream(file, false) }
                        var streamError: Throwable? = null
                        try {
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                if (total > 0L) require(done + n <= total) { "Server sent more audio bytes than declared" }
                                audioStorage { out.write(buf, 0, n) }
                                done += n
                                progress(done, total)
                            }
                            audioStorage { out.fd.sync() }
                        } catch (t: Throwable) {
                            streamError = t
                            throw t
                        } finally {
                            if (streamError != null) runCatching { out.close() }
                            else audioStorage { out.close() }
                        }
                    }
                    if (total >= 0 && done != total) throw EOFException("The audio transfer ended early")
                    require(done > 0L) { "Server returned an empty audio response" }
                }
            }
            return
        }

        // fan out remaining slices across parallel workers writing into a staging file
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
        // keep parallel pre-allocation off the destination file until every slice finishes and fsyncs
        audioStorage {
            if (slicesFile.exists()) check(slicesFile.delete()) { "Cannot reset the download staging file" }
            if (probeEnd >= 0L && file.isFile && file.length() > 0L) {
                file.inputStream().use { input ->
                    FileOutputStream(slicesFile, false).use { output -> input.copyTo(output) }
                }
            }
        }
        val raf = audioStorage { RandomAccessFile(slicesFile, "rw").apply { setLength(probeTotal) } }
        var slicesComplete = false
        var sliceError: Throwable? = null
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
                                        validateAudioResponse(response)
                                        val sliceTag = response.header("ETag")?.takeIf { !it.startsWith("W/") }
                                        if (probeTag != null) {
                                            require(sliceTag == probeTag) { "Audio resource changed during parallel transfer" }
                                        }
                                        val body = response.body ?: error("Empty slice response")
                                        if (response.code == 206) {
                                            val m = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                                                .matchEntire(response.header("Content-Range").orEmpty())
                                            val start = m?.groupValues?.get(1)?.toLongOrNull()
                                            val end = m?.groupValues?.get(2)?.toLongOrNull()
                                            val total = m?.groupValues?.get(3)?.toLongOrNull()
                                            require(start == slice.start && end == slice.end && total == probeTotal) {
                                                "Invalid audio slice byte range"
                                            }
                                        } else {
                                            require(body.contentLength() == expectedLen.toLong()) {
                                                "Audio response length did not match expected size"
                                            }
                                        }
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
                                            if (okSingleFull && received == expectedLen) {
                                                require(input.read() < 0) { "Server sent more audio bytes than declared" }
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
            slicesComplete = true
        } catch (t: Throwable) {
            sliceError = t
            throw t
        } finally {
            if (sliceError != null) {
                runCatching { raf.close() }
                if (!slicesComplete) runCatching { if (slicesFile.exists()) slicesFile.delete() }
            } else {
                audioStorage { raf.close() }
                if (!slicesComplete) {
                    audioStorage { if (slicesFile.exists()) slicesFile.delete() }
                }
            }
        }
        audioStorage {
            if (!slicesFile.renameTo(file)) {
                if (file.exists()) check(file.delete()) { "Cannot replace destination audio file" }
                check(slicesFile.renameTo(file)) { "Cannot finalize downloaded audio file" }
            }
        }
    } catch (error: SyncPausedException) {
        throw AudioTransferInterruptedException(error)
    }
}
