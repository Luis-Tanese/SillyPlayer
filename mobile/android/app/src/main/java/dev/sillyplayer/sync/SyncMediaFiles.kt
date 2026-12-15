package dev.sillyplayer.sync

import dev.sillyplayer.data.*
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

data class RemoteCatalogTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val duration: Double = 0.0,
    val audioSize: Long = 0L,
    val available: Boolean = true,
)

data class RemoteCatalogCollection(
    val id: String,
    val name: String,
    val kind: String = "playlist",
    val trackIds: List<String> = emptyList(),
)

data class RemoteCatalog(
    val deviceId: String = "",
    val tracks: List<RemoteCatalogTrack> = emptyList(),
    val collections: List<RemoteCatalogCollection> = emptyList(),
)

fun parseRemoteCatalog(obj: JsonObject): RemoteCatalog {
    val deviceId = obj["deviceId"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val tracks =
        obj["tracks"]?.jsonArray?.mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val id = t["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (id.isBlank()) return@mapNotNull null
            RemoteCatalogTrack(
                id = id,
                title = t["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Untitled" },
                artist = t["artist"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Unknown artist" },
                album = t["album"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                duration = t["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                audioSize = t["audioSize"]?.jsonPrimitive?.longOrNull ?: 0L,
                available = t["available"]?.jsonPrimitive?.booleanOrNull ?: true,
            )
        }.orEmpty()
    val collections =
        obj["collections"]?.jsonArray?.mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull null
            val id = c["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val name = c["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            RemoteCatalogCollection(
                id = id,
                name = name,
                kind = c["kind"]?.jsonPrimitive?.contentOrNull ?: "playlist",
                trackIds =
                    c["trackIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            )
        }.orEmpty()
    return RemoteCatalog(deviceId, tracks, collections)
}

data class SyncScopeSelection(
    val trackIds: Set<String>,
    val collectionIds: Set<String>,
)

fun parseSelectedScope(raw: String): SyncScopeSelection {
    val entries =
        runCatching {
            JsonCodec.parseToJsonElement(raw).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrDefault(emptyList())
    val tracks = LinkedHashSet<String>()
    val collections = LinkedHashSet<String>()
    for (item in entries) {
        when {
            item.startsWith("track:") -> item.removePrefix("track:").takeIf { it.isNotBlank() }?.let { tracks += it }
            item.startsWith("collection:") -> item.removePrefix("collection:").takeIf { it.isNotBlank() }?.let { collections += it }
        }
    }
    return SyncScopeSelection(tracks, collections)
}

fun remapSelectedScope(raw: String, entity: String, remote: String, canonical: String): String {
    if (remote == canonical) return raw
    val prefix = when (entity) {
        "tracks" -> "track:"
        "collections" -> "collection:"
        else -> return raw
    }
    val entries =
        runCatching {
            JsonCodec.parseToJsonElement(raw).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrNull() ?: return raw
    val oldKey = prefix + remote
    if (oldKey !in entries) return raw
    val updated = entries.map { if (it == oldKey) prefix + canonical else it }.distinct()
    return JsonArray(updated.map { JsonPrimitive(it) }).toString()
}

fun selectedSyncTracks(peer: Peer, tracks: List<Track>, memberships: List<Member>): List<Track> {
    if (peer.allMedia) {
        return tracks.filter { !it.deleted && it.mergedInto.isBlank() }
    }
    val scope = parseSelectedScope(peer.selected)
    val ids = scope.trackIds.toMutableSet()
    memberships.filter { it.collection in scope.collectionIds }.forEach { ids += it.track }
    return tracks.filter {
        !it.deleted && it.mergedInto.isBlank() && it.id in ids
    }
}

private inline fun <T> syncStorage(action: () -> T): T = try {
    action()
} catch (error: IOException) {
    throw IllegalStateException("Cannot access sync storage: ${error.message}", error)
}

fun syncFileHash(file: File, checkCancellation: () -> Unit = {}): String = syncStorage {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            checkCancellation()
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

// a complete cached chunk is checked before asking for a range at EOF
suspend fun downloadSyncBlob(
    http: OkHttpClient,
    request: () -> Request,
    hash: String,
    directory: File,
    streamFull: Boolean = false,
    onSample: (Long, Long) -> Unit = { _, _ -> },
    progress: (Long, Long) -> Unit = { _, _ -> },
): File {
    require(hash.matches(Regex("[a-f0-9]{64}")))
    check(directory.isDirectory || directory.mkdirs()) { "Cannot create sync storage directory" }
    val file = File(directory, "$hash.part")
    val context = currentCoroutineContext()
    if (file.isFile && file.length() > 0L && syncFileHash(file) { context.ensureActive() } == hash) return file
    var lastProgress = 0L
    // hash fresh downloads incrementally in one pass instead of re-reading every file from flash
    var streamDigest: MessageDigest? = if (!file.exists() || file.length() == 0L) MessageDigest.getInstance("SHA-256") else null
    var writtenBytes = file.takeIf { it.exists() }?.length() ?: 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val offset = file.takeIf { it.exists() }?.length() ?: 0L
        if (offset != writtenBytes) {
            streamDigest = if (offset == 0L) MessageDigest.getInstance("SHA-256") else null
            writtenBytes = offset
        }
        val reqBuilder =
            request().newBuilder()
                .header("Range", "bytes=$offset-")
                .header("Accept-Encoding", "identity")
        if (streamFull) reqBuilder.header("X-Stream-Blob", "1")
        syncResponse(http, reqBuilder.build()) { response ->
            if (response.code == 416 && offset > 0) {
                // a full retained stage with a bad checksum must not keep asking for an EOF range forever
                // discard it and fetch from zero
                check(file.delete()) { "Cannot discard the corrupt sync stage" }
                streamDigest = MessageDigest.getInstance("SHA-256")
                writtenBytes = 0L
                return@syncResponse false
            }
            if (response.code != 206)
                throw SyncHttpException(response.code, "Content transfer failed: HTTP ${response.code}")
            val range =
                Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                    .matchEntire(response.header("Content-Range").orEmpty())
                    ?: error("Invalid content range")
            val start = range.groupValues[1].toLong()
            val end = range.groupValues[2].toLong()
            val total = range.groupValues[3].toLong()
            require(
                start == offset && end >= start && end < total && (streamFull || end - start < 8 * 1024 * 1024L)
            ) {
                "Invalid resume range"
            }
            response.body?.byteStream()?.use { input ->
                val out = syncStorage { FileOutputStream(file, true) }
                try {
                    val buffer = ByteArray(256 * 1024)
                    var sampleBytes = 0L
                    var sampleStartNs = System.nanoTime()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(writtenBytes + n <= end + 1) {
                            "Transfer exceeded its declared range"
                        }
                        syncStorage { out.write(buffer, 0, n) }
                        streamDigest?.update(buffer, 0, n)
                        writtenBytes += n
                        sampleBytes += n
                        val now = System.nanoTime()
                        if (sampleBytes >= 128 * 1024L || now - sampleStartNs >= 400_000_000L) {
                            onSample(sampleBytes, now - sampleStartNs)
                            sampleBytes = 0L
                            sampleStartNs = now
                        }
                        if (writtenBytes == total || now - lastProgress >= 150_000_000L) {
                            lastProgress = now
                            progress(writtenBytes, total)
                        }
                    }
                    if (sampleBytes > 0L) {
                        onSample(sampleBytes, (System.nanoTime() - sampleStartNs).coerceAtLeast(1L))
                    }
                    syncStorage { out.flush() }
                } finally {
                    syncStorage { out.close() }
                }
            } ?: error("Empty transfer response")
            if (writtenBytes != end + 1 || file.length() != end + 1)
                throw EOFException("Content transfer interrupted")
            if (writtenBytes == total) {
                val actual =
                    streamDigest?.digest()?.joinToString("") { "%02x".format(it) }
                        ?: syncFileHash(file) { context.ensureActive() }
                if (actual != hash) {
                    file.delete()
                    error("Transferred content failed its checksum; tap Sync to retry")
                }
                return@syncResponse true
            }
            false
        }.let { complete -> if (complete) return file }
    }
}

// persistent app storage, independent of cache cleanup or document-picker setup
fun publishSyncBlob(
    source: File,
    directory: File,
    hash: String,
    extension: String,
    alreadyVerified: Boolean = false,
): File {
    require(hash.matches(Regex("[a-f0-9]{64}")))
    directory.mkdirs()
    val suffix = extension.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: "mp3"
    val target = File(directory, "$hash.$suffix")
    if (target.isFile && target.length() > 0L) return target
    if (alreadyVerified && source.isFile) {
        // fast atomic move avoids copying and re-hashing gigabytes of flash I/O when downloadSyncBlob already verified SHA-256
        val moved =
            runCatching {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            }.getOrDefault(false)
        if (moved && target.isFile) return target
    }
    val stage = File.createTempFile(".sync-", ".part", directory)
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            FileOutputStream(stage).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                }
                out.flush()
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        require(actual == hash) { "Published media checksum mismatch" }
        Files.move(stage.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return target
    } finally {
        stage.delete()
    }
}

fun syncAudioMime(name: String): String =
    when (name.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a",
        "mp4" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg",
        "oga",
        "opus" -> "audio/ogg"
        "wav",
        "wave" -> "audio/wav"
        "webm" -> "audio/webm"
        else -> "application/octet-stream"
    }
