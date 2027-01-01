package dev.sillyplayer.data

import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import dev.sillyplayer.Graph
import dev.sillyplayer.media.NativeMedia
import java.io.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.json.JSONObject

fun InputStream.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// copy stream while computing SHA-256 in one pass to avoid double file/SAF reads
fun InputStream.copyAndSha256(out: OutputStream, bufferSize: Int = 256 * 1024): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(bufferSize)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        out.write(buffer, 0, n)
        digest.update(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun Graph.input(value: String): InputStream =
    if (value.startsWith("content:"))
        context.contentResolver.openInputStream(Uri.parse(value)) ?: error("Cannot read file")
    else FileInputStream(if (value.startsWith("file:")) Uri.parse(value).path!! else value)

fun Graph.output(value: String): OutputStream =
    if (value.startsWith("content:"))
        context.contentResolver.openOutputStream(Uri.parse(value), "rwt")
            ?: error("Folder does not support safe replacement")
    else FileOutputStream(if (value.startsWith("file:")) Uri.parse(value).path!! else value)

fun safeName(value: String): String =
    value.replace(Regex("[\\x00-\\x1f/\\\\:*?\"<>|]"), "_").take(150).ifBlank { "Audio" }

class LibraryRepository(private val g: Graph) {
    val tracks = g.dao.observeTracks().stateIn(g.scope, SharingStarted.Eagerly, emptyList())
    val collections =
        g.dao.observeCollections().stateIn(g.scope, SharingStarted.Eagerly, emptyList())
    val members = g.dao.observeMembers().stateIn(g.scope, SharingStarted.Eagerly, emptyList())
    // precompute lookup maps off the main thread so AppScreen and MusicScreen dont churn on startup
    val trackById =
        tracks
            .map { list -> list.associateBy { it.id } }
            .flowOn(Dispatchers.Default)
            .stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val collectionById =
        collections
            .map { list -> list.associateBy { it.id } }
            .flowOn(Dispatchers.Default)
            .stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val membersByCollection =
        members
            .map { list -> list.groupBy { it.collection } }
            .flowOn(Dispatchers.Default)
            .stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val likes =
        g.dao
            .observeLikes()
            .map { it.map { e -> e.track }.toSet() }
            .stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptySet())
    val roots = g.dao.observeRoots().stateIn(g.scope, SharingStarted.Eagerly, emptyList())
    val trash = g.dao.observeTrash().stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyList())
    val status = MutableStateFlow("")
    private val scanning = AtomicBoolean(false)
    private val audio =
        setOf("mp3", "flac", "ogg", "oga", "opus", "m4a", "aac", "wav", "webm", "mp4")

    private var observation: android.database.ContentObserver? = null
    private var scanRequest: Job? = null
    val ready = CompletableDeferred<Unit>()
    @Volatile private var lastScan = 0L
    private val scanPending = AtomicBoolean(false)
    val recovery = LibraryRecovery(g)

    fun observeRecovery() = recovery.observe()

    init {
        g.task {
            try {
                g.fileGate.withLock {
                    recoverWrites()
                    recoverTrash()
                }
            } finally {
                ready.complete(Unit)
            }
            reconcile()
        }
        g.scope.launch {
            roots.collect { registered ->
                observation?.let { g.context.contentResolver.unregisterContentObserver(it) }
                val observer =
                    object :
                        android.database.ContentObserver(
                            android.os.Handler(android.os.Looper.getMainLooper())
                        ) {
                        private fun isRecoveryWriteEvent(uri: Uri?): Boolean {
                            if (recovery.saving.value || g.sync.isSyncing()) return true
                            val completedAt = recovery.lastWriteCompletedAt
                            if (completedAt > 0L && android.os.SystemClock.elapsedRealtime() - completedAt in 0L..3000L)
                                return true
                            val syncDoneAt = g.sync.lastSyncCompletedAt
                            if (syncDoneAt > 0L && android.os.SystemClock.elapsedRealtime() - syncDoneAt in 0L..3000L)
                                return true
                            return uri?.toString()?.contains(".sillyplayer-library-") == true
                        }

                        private fun handleChange(uri: Uri?) {
                            // ignore our own portable sqlite mirror writes so saving doesn't trigger a full SAF rescan
                            if (isRecoveryWriteEvent(uri)) return
                            scanPending.set(true)
                            if (!g.foreground.value) return
                            scanRequest?.cancel()
                            scanRequest =
                                g.scope.launch {
                                    delay(700)
                                    g.task { reconcile() }
                                }
                        }

                        override fun onChange(selfChange: Boolean) = handleChange(null)

                        override fun onChange(selfChange: Boolean, uri: Uri?) = handleChange(uri)
                    }
                observation = observer
                for (root in registered) runCatching {
                    g.context.contentResolver.registerContentObserver(
                        Uri.parse(root.uri),
                        true,
                        observer,
                    )
                }
            }
        }
        g.scope.launch {
            g.foreground.collectLatest { visible ->
                if (!visible) return@collectLatest
                if (scanPending.get() || android.os.SystemClock.elapsedRealtime() - lastScan >= 120000)
                    g.task { reconcile() }
                while (isActive) {
                    delay(120000)
                    if (roots.value.isNotEmpty()) g.task { reconcile() }
                }
            }
        }
    }

    fun grant(
        uri: Uri,
        flags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    ) {
        runCatching { g.context.contentResolver.takePersistableUriPermission(uri, flags) }
            .recoverCatching {
                g.context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
    }

    suspend fun register(uri: Uri) {
        grant(uri)
        val root = DocumentFile.fromTreeUri(g.context, uri) ?: error("Folder is unavailable")
        val existing = g.dao.roots().firstOrNull { it.uri == uri.toString() }
        g.dao.putRoot(
            Root(
                id = existing?.id ?: uuid(),
                uri = uri.toString(),
                name = root.name ?: "Music folder",
            )
        )
        reconcile()
    }

    suspend fun removeRoot(id: String) {
        g.dao.deleteRoot(id)
    }

    private fun document(uri: String): DocumentFile? {
        val parsed = Uri.parse(uri)
        return if (parsed.scheme == "file") DocumentFile.fromFile(File(parsed.path ?: return null))
        else if (parsed.scheme == "content") DocumentFile.fromSingleUri(g.context, parsed)
        else null
    }

    private fun documentKey(value: String): String =
        runCatching {
                val u = Uri.parse(value)
                u.authority + ":" + DocumentsContract.getDocumentId(u)
            }
            .getOrDefault(value)

    val isIndexing: Boolean
        get() = scanning.get()

    suspend fun reconcile(force: Boolean = false) {
        if (g.resetting.value) return
        if (!force && g.sync.isSyncing()) {
            scanPending.set(true)
            return
        }
        if (!scanning.compareAndSet(false, true)) {
            scanPending.set(true)
            return
        }
        scanPending.set(false)
        val errors = mutableListOf<String>()
        try {
            val known = HashMap<String, Track>()
            val knownHashes = HashMap<String, MutableList<Track>>()
            for (track in g.dao.recoveryTracks()) {
                known[documentKey(track.uri)] = track
                if (!track.deleted && track.mergedInto.isBlank() && track.hash.isNotBlank())
                    knownHashes.getOrPut(track.hash) { mutableListOf() }.add(track)
            }
            val knownTrash = g.dao.trash().mapTo(HashSet()) { it.track }
            for (root in g.dao.roots()) {
                val folder = DocumentFile.fromTreeUri(g.context, Uri.parse(root.uri))
                suspend fun unavailable() {
                    g.db.withTransaction {
                        g.dao.putRoot(root.copy(available = false))
                        for (t in g.dao.tracks().filter { it.root == root.id }) g.dao.putTrack(
                            t.copy(available = false)
                        )
                    }
                }
                if (folder == null || !folder.canRead()) {
                    unavailable()
                    errors += "${root.name}: storage unavailable"
                    continue
                }
                val seen = mutableSetOf<String>()
                val visited = mutableSetOf<String>()
                var count = 0
                var lastStatusAt = 0L
                suspend fun walk(uri: Uri, depth: Int = 0) {
                    require(depth < 64 && visited.add(documentKey(uri.toString()))) {
                        "Folder cycle or excessive nesting"
                    }
                    val children =
                        DocumentsContract.buildChildDocumentsUriUsingTree(
                            uri,
                            DocumentsContract.getDocumentId(uri),
                        )
                    // include size and last_modified in the directory walk so unchanged files skip per-file SAF queries
                    val projection =
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        )
                    val cursor =
                        g.context.contentResolver.query(children, projection, null, null, null)
                            ?: error("Folder provider did not return its contents")
                    cursor.use { c ->
                        while (c.moveToNext()) {
                            currentCoroutineContext().ensureActive()
                            val name = c.getString(1) ?: ""
                            if (name.startsWith(".sillyplayer")) continue
                            val docId = c.getString(0) ?: continue
                            val child =
                                DocumentsContract.buildDocumentUriUsingTree(uri, docId)
                            val mime = c.getString(2) ?: ""
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR)
                                walk(child, depth + 1)
                            else if (
                                name.substringAfterLast('.').lowercase() in audio ||
                                    mime.startsWith("audio/")
                            ) {
                                val fileSize = if (c.isNull(3)) null else c.getLong(3)
                                val fileModified = if (c.isNull(4)) null else c.getLong(4)
                                val key = documentKey(child.toString())
                                seen += key
                                try {
                                    g.fileGate.withLock {
                                        val indexed = indexUnlocked(
                                            child.toString(),
                                            force = force,
                                            rootId = root.id,
                                            knownTrack = known[key],
                                            knownHashes = knownHashes,
                                            knownTrash = knownTrash,
                                            knownName = name.ifBlank { null },
                                            knownSize = fileSize,
                                            knownModified = fileModified,
                                        )
                                        known[key] = indexed
                                        knownHashes[indexed.hash]?.removeAll { it.id == indexed.id }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    g.errorLog.record("index track", e)
                                    errors += "$name: ${e.message}"
                                }
                                ++count
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (count == 1 || count % 20 == 0 || now - lastStatusAt >= 120L) {
                                    lastStatusAt = now
                                    status.value = "Indexed $count files"
                                }
                            }
                        }
                    }
                    require(DocumentFile.fromSingleUri(g.context, uri)?.canRead() == true) {
                        "Storage became unavailable during scan"
                    }
                }
                try {
                    walk(folder.uri)
                    g.dao.putRoot(root.copy(available = true))
                    val rootTreeId = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(root.uri)) }.getOrNull()
                    val removed = g.dao.tracks().filter { t ->
                        val inThisRoot = t.root == root.id || (t.root.isBlank() && rootTreeId != null &&
                            runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(t.uri)) == rootTreeId }.getOrDefault(false))
                        inThisRoot && documentKey(t.uri) !in seen
                    }
                    if (removed.isNotEmpty()) {
                        g.db.withTransaction {
                            for (t in removed) {
                                g.dao.putTrack(t.removedFromLibrary())
                                journal("tracks", t.id, null)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    g.errorLog.record("scan folder", e)
                    errors += "${root.name}: ${e.message}"
                    unavailable()
                }
            }
        } finally {
            status.value =
                if (errors.isEmpty()) "Library up to date" else errors.take(8).joinToString("\n")
            lastScan = android.os.SystemClock.elapsedRealtime()
            scanning.set(false)
        }
    }

    suspend fun index(uri: String, source: Source? = null, force: Boolean = false): Track =
        g.fileGate.withLock {
            val known =
                g.dao.byUri(uri)
                    ?: g.dao.allTracks().firstOrNull { documentKey(it.uri) == documentKey(uri) }
            indexUnlocked(uri, source, force, knownTrack = known)
        }

    private fun persistentArtWithHash(bytes: ByteArray): Pair<String, String> {
        val hash =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val target = File(g.context.filesDir, "art/indexed/$hash.img").also { it.parentFile?.mkdirs() }
        if (!target.isFile) target.writeBytes(bytes)
        return target.toURI().toString() to hash
    }

    private fun persistentArt(bytes: ByteArray): String = persistentArtWithHash(bytes).first

    private fun existingArtFile(uri: String): File? {
        if (!uri.startsWith("file:")) return null
        val path = Uri.parse(uri).path ?: return null
        return File(path).takeIf { it.isFile }
    }

    private fun isCacheArt(uri: String): Boolean {
        if (!uri.startsWith("file:")) return false
        val path = Uri.parse(uri).path ?: return false
        val cacheRoot = g.context.cacheDir.path
        return path.startsWith("$cacheRoot/") || path == cacheRoot
    }

    private suspend fun indexUnlocked(
        uri: String,
        source: Source? = null,
        force: Boolean = false,
        rootId: String = "",
        knownTrack: Track? = null,
        knownHashes: Map<String, List<Track>>? = null,
        knownTrash: Set<String>? = null,
        knownName: String? = null,
        knownSize: Long? = null,
        knownModified: Long? = null,
    ): Track {
        check(!g.resetting.value) { "Library reset is in progress" }
        // a folder scan already has the complete URI/hash snapshot, including removal tombstones
        var old = knownTrack ?: if (knownHashes == null) g.dao.byUri(uri) else null
        if (old?.isRemovalTombstone() == true) return old
        var name = knownName ?: Uri.parse(uri).lastPathSegment ?: "Audio"
        var size = knownSize ?: 0L
        var modified = knownModified ?: 0L
        if (uri.startsWith("content:")) {
            // skip per-file SAF Binder IPC when the parent directory walk already gave us display name, size, and mtime
            if (knownName == null || knownSize == null || knownModified == null) {
                g.context.contentResolver.query(Uri.parse(uri), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            .takeIf { it >= 0 }
                            ?.let { name = c.getString(it) ?: name }
                        c.getColumnIndex(OpenableColumns.SIZE)
                            .takeIf { it >= 0 }
                            ?.let { size = c.getLong(it) }
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            .takeIf { it >= 0 }
                            ?.let { modified = c.getLong(it) }
                    }
                }
            }
        } else {
            val f = File(Uri.parse(uri).path ?: uri)
            name = f.name
            size = f.length()
            modified = f.lastModified()
        }
        val oldArt = old?.art.orEmpty()
        val oldArtMissing = oldArt.startsWith("file:") && existingArtFile(oldArt) == null
        val oldArtInCache = isCacheArt(oldArt)
        if (
            old != null &&
                !force &&
                modified > 0 &&
                old.modified == modified &&
                old.size == size &&
                !old.deleted &&
                old.available &&
                !oldArtMissing
        ) {
            // migrate legacy cacheDir covers into persistent filesDir so Android/OEM cleaners don't wipe them
            val migratedArt =
                if (oldArtInCache) {
                    val cachedFile = existingArtFile(oldArt)
                    if (cachedFile != null) runCatching { persistentArt(cachedFile.readBytes()) }.getOrDefault(oldArt)
                    else oldArt
                } else oldArt
            val located = old.copy(uri = uri, root = rootId.ifBlank { old.root }, art = migratedArt)
            if (located != old) g.dao.putTrack(located)
            return located
        }
        var tags = JSONObject()
        var art = if (oldArtMissing) "" else oldArt
        var artHash = if (oldArtMissing) "" else old?.artHash.orEmpty()
        var taglibSucceeded = false
        try {
            // read both tags and embedded artwork in a single TagLib::FileRef open
            g.context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { fd ->
                val artOut = arrayOfNulls<ByteArray>(1)
                tags = JSONObject(NativeMedia.inspect(fd.fd, name, artOut))
                taglibSucceeded = tags.length() > 0
                val bytes = artOut[0]
                if (bytes != null && bytes.size <= 8 * 1024 * 1024) {
                    val saved = persistentArtWithHash(bytes)
                    art = saved.first
                    artHash = saved.second
                }
            }
        } catch (_: Exception) {}
        // only fall back to MediaMetadataRetriever when TagLib couldn't parse tags (skip heavy IPC for coverless songs)
        if (!taglibSucceeded || (tags.optString("title").isBlank() && tags.optDouble("duration", 0.0) <= 0.0))
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(g.context, Uri.parse(uri))
                    if (tags.optString("title").isBlank()) {
                        for ((key, type) in
                            listOf(
                                "title" to MediaMetadataRetriever.METADATA_KEY_TITLE,
                                "artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST,
                                "album" to MediaMetadataRetriever.METADATA_KEY_ALBUM,
                                "albumArtist" to MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                                "durationMs" to MediaMetadataRetriever.METADATA_KEY_DURATION,
                            )) {
                            retriever.extractMetadata(type)?.let { tags.put(key, it) }
                        }
                    }
                    if (art.isEmpty())
                        retriever.embeddedPicture
                            ?.takeIf { it.size <= 8 * 1024 * 1024 }
                            ?.let { bytes ->
                                val saved = persistentArtWithHash(bytes)
                                art = saved.first
                                artHash = saved.second
                            }
                } finally {
                    retriever.release()
                }
            }
        val hash = g.input(uri).use { it.sha256() }
        if (old == null) {
            val matching = if (knownHashes != null)
                knownHashes[hash]?.firstOrNull {
                    it.id !in (knownTrash ?: emptySet()) &&
                        (!it.available || document(it.uri)?.exists() == false)
                }
            else g.dao.unavailableByHash(hash) ?: g.dao.byHash(hash)
            if (matching != null && (!matching.available || document(matching.uri)?.exists() == false) &&
                matching.mergedInto.isEmpty() &&
                (knownTrash?.contains(matching.id) ?: g.dao.trash().any { it.track == matching.id }).not())
                old = matching
        }
        val extracted =
            if (source == null)
                extractSourceMetadata(
                    listOf(tags.optString("comment"), tags.optString("purl")),
                    name,
                )
            else null
        val existingSourceUrl = old?.sourceUrl.orEmpty()
        val existingSourceItem = old?.sourceItemId.orEmpty()
        val taggedArtist = tags.optString("artist").trim()
        val sourceArtist =
            source?.let {
                resolveDownloadArtist(it.artist, it.uploader, g.prefs.state.value.useUploaderAsArtist)
            }
        val value =
            (old ?: Track()).copy(
                uri = uri,
                root = rootId.ifBlank { old?.root ?: "" },
                title =
                    tags.optString("title").ifBlank {
                        source?.title ?: old?.title?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.')
                    },
                artist =
                    taggedArtist.ifBlank {
                        sourceArtist?.takeIf { !it.equals("Unknown artist", ignoreCase = true) }
                            ?: old?.artist?.takeIf { it.isNotBlank() }
                            ?: sourceArtist
                            ?: "Unknown artist"
                    },
                album = tags.optString("album"),
                albumArtist = tags.optString("albumArtist"),
                genre = tags.optString("genre"),
                year = tags.optInt("year"),
                number = tags.optInt("number"),
                duration = tags.optDouble("duration", tags.optDouble("durationMs", 0.0) / 1000),
                art = art,
                artHash = artHash,
                available = true,
                deleted = false,
                modified = modified,
                size = size,
                hash = hash,
                fileName = name,
                sourceUrl = source?.url ?: existingSourceUrl.ifBlank { extracted?.url ?: "" },
                uploader = source?.uploader ?: old?.uploader?.ifBlank { extracted?.uploader ?: "" } ?: "",
                videoTitle = source?.title ?: old?.videoTitle?.ifBlank { extracted?.title ?: "" } ?: "",
                sourceProvider =
                    source?.provider
                        ?: old?.sourceProvider?.takeIf { it.isNotBlank() && it != "unknown" }
                        ?: extracted?.provider
                        ?: "unknown",
                sourceItemId = source?.id ?: existingSourceItem.ifBlank { extracted?.itemId ?: "" },
                managed = source != null || old?.managed == true,
            )
        val recovered = recoverIndexedMetadata(value, old)
        saveTrack(recovered)
        return recovered
    }

    suspend fun trackWire(track: Track, rehashArt: Boolean = true): JsonObject {
        val artHash =
            if (!rehashArt && track.artHash.isNotBlank()) track.artHash
            else if (track.art.isNotBlank())
                runCatching { g.input(track.art).use { it.sha256() } }.getOrDefault(track.artHash)
            else track.artHash
        val map = JsonCodec.encodeToJsonElement(track).jsonObject.toMutableMap()
        for (key in
            listOf(
                "uri",
                "art",
                "available",
                "deleted",
                "managed",
                "modified",
                "size",
                "hash",
                "mergedInto",
                "root",
            )) map.remove(key)
        map["audioHash"] = JsonPrimitive(track.hash)
        map["audioSize"] = JsonPrimitive(track.size)
        map["artHash"] = JsonPrimitive(artHash)
        map["fileName"] =
            JsonPrimitive(
                track.fileName.ifBlank {
                    document(track.uri)?.name?.takeIf {
                        it.substringAfterLast('.', "").isNotBlank()
                    } ?: safeName(track.title) + ".mp3"
                }
            )
        return JsonObject(map)
    }

    suspend fun journal(entity: String, key: String, payload: JsonElement?) {
        val peers = g.dao.peers()
        if (peers.isEmpty()) return
        for (peer in peers) {
            // selective peers only push mutations for tracks/collections inside their scope or already replicated
            if (!peer.allMedia && !isEntityInPeerScope(peer, entity, key, payload)) continue
            val pending = g.dao.pending(peer.id, entity, key)
            val base = pending?.base ?: g.dao.replica(peer.id, entity, key)?.revision ?: 0
            g.dao.deletePending(peer.id, entity, key)
            g.dao.putOutbox(
                Outbox(
                    peer = peer.id,
                    entity = entity,
                    key = key,
                    base = base,
                    payload =
                        (if (entity == "members" && payload is JsonObject)
                                JsonObject(payload.filterKeys { it != "position" })
                            else payload)
                            ?.toString(),
                )
            )
        }
    }

    private suspend fun isEntityInPeerScope(
        peer: Peer,
        entity: String,
        key: String,
        payload: JsonElement?,
    ): Boolean {
        if (g.dao.replica(peer.id, entity, key) != null) return true
        val scope = dev.sillyplayer.sync.parseSelectedScope(peer.selected)
        return when (entity) {
            "tracks", "likes", "lyrics" -> key in scope.trackIds ||
                g.dao.membersForTrack(key).any { it.collection in scope.collectionIds }
            "collections", "orders" -> key in scope.collectionIds
            "members" -> {
                val col = (payload as? JsonObject)?.get("collection")?.jsonPrimitive?.contentOrNull
                    ?: g.dao.member(key)?.collection
                col != null && col in scope.collectionIds
            }
            "counters", "plays" -> {
                val trackId = (payload as? JsonObject)?.get("track")?.jsonPrimitive?.contentOrNull.orEmpty()
                trackId.isNotBlank() && (trackId in scope.trackIds ||
                    g.dao.membersForTrack(trackId).any { it.collection in scope.collectionIds })
            }
            else -> false
        }
    }

    suspend fun order(collection: String) {
        val payload =
            if (g.dao.collection(collection) == null) null
            else
                buildJsonObject {
                    put("id", collection)
                    put(
                        "entries",
                        JsonArray(g.dao.members(collection).map { JsonPrimitive(it.id) }),
                    )
                }
        journal("orders", collection, payload)
    }

    suspend fun saveTrack(value: Track, rehashArt: Boolean = true) {
        val payload = trackWire(value, rehashArt)
        val normalized =
            value.copy(artHash = payload["artHash"]?.jsonPrimitive?.content ?: value.artHash)
        g.db.withTransaction {
            g.dao.putTrack(normalized)
            journal("tracks", value.id, if (normalized.deleted) null else payload)
        }
    }

    suspend fun modifiers(
        id: String,
        speed: Float? = null,
        nightcore: Boolean? = null,
        volume: Float? = null,
    ) {
        val t = g.dao.track(id) ?: return
        require(speed == null || speed.isFinite() && speed in .5f..2f)
        require(volume == null || volume.isFinite() && volume in 0f..300f)
        val changed =
            t.copy(
                speed = speed ?: t.speed,
                nightcore = nightcore ?: t.nightcore,
                volumePercent = volume ?: t.volumePercent,
            )
        if (changed == t) return
        saveTrack(changed, rehashArt = false)
        withContext(Dispatchers.Main) { g.engine.value?.updateTrack(changed) }
    }

    suspend fun collection(
        name: String,
        kind: String = "playlist",
        id: String = uuid(),
        art: String = "",
    ): String {
        require(name.isNotBlank())
        val hash =
            if (art.isNotBlank()) g.input(art).use { it.sha256() }
            else g.dao.collection(id)?.artHash ?: ""
        val c = Collection(id, name.trim(), kind, art, hash)
        g.db.withTransaction {
            g.dao.putCollection(c)
            journal(
                "collections",
                id,
                buildJsonObject {
                    put("id", id)
                    put("name", c.name)
                    put("kind", kind)
                    put("artHash", hash)
                },
            )
        }
        order(id)
        return id
    }

    suspend fun deleteCollection(id: String) {
        g.db.withTransaction {
            for (m in g.dao.members(id)) {
                g.dao.deleteMember(m.id)
                journal("members", m.id, null)
            }
            g.dao.deleteAttachments(id)
            g.dao.deleteCollection(id)
            journal("collections", id, null)
            order(id)
        }
    }

    data class PlaylistAddResult(val added: Int, val skipped: Int)

    suspend fun addToCollection(
        collection: String,
        ids: List<String>,
        allowDuplicates: Boolean? = null,
    ): PlaylistAddResult {
        if (collection == "liked") {
            return g.db.withTransaction {
                val distinct = ids.distinct()
                var added = 0
                for (id in distinct) {
                    val t = g.dao.track(id)
                    if (t == null || t.deleted) continue
                    if (!g.dao.isLiked(id)) {
                        g.dao.putLike(Like(id))
                        journal("likes", id, buildJsonObject { put("track", id) })
                        added++
                    }
                }
                PlaylistAddResult(added, ids.size - added)
            }
        }
        val allow = allowDuplicates ?: g.prefs.state.value.allowPlaylistDuplicates
        return g.db.withTransaction {
            require(g.dao.collection(collection)?.kind in listOf("playlist", "custom")) { "This collection cannot be edited" }
            val candidates = if (allow) ids else ids.distinct()
            require(candidates.all { g.dao.track(it)?.let { track -> !track.deleted } == true }) { "A selected song is no longer available" }
            val existing = g.dao.members(collection)
            val existingTracks = existing.asSequence().map { it.track }.toHashSet()
            val toAdd = if (allow) candidates else candidates.filter { it !in existingTracks }
            val skipped = ids.size - toAdd.size
            if (toAdd.isEmpty()) return@withTransaction PlaylistAddResult(0, skipped)
            var pos = (existing.maxOfOrNull { it.position } ?: -1) + 1
            for (id in toAdd) {
                val m = Member(collection = collection, track = id, position = pos++)
                g.dao.putMember(m)
                journal("members", m.id, JsonCodec.encodeToJsonElement(m))
            }
            order(collection)
            PlaylistAddResult(toAdd.size, skipped)
        }
    }

    suspend fun add(
        collection: String,
        ids: List<String>,
        allowDuplicates: Boolean = false,
    ): Boolean {
        val result = addToCollection(collection, ids, allowDuplicates)
        return allowDuplicates || result.added > 0 || ids.isEmpty()
    }

    suspend fun removeDuplicates(collection: String): Int {
        return g.db.withTransaction {
            require(g.dao.collection(collection)?.kind in listOf("playlist", "custom")) { "This collection cannot be edited" }
            val existing = g.dao.members(collection)
            val seen = HashSet<String>()
            val kept = mutableListOf<Member>()
            val duplicates = mutableListOf<Member>()
            for (m in existing) {
                if (seen.add(m.track)) kept += m else duplicates += m
            }
            if (duplicates.isEmpty()) return@withTransaction 0
            for (m in duplicates) {
                g.dao.deleteMember(m.id)
                journal("members", m.id, null)
            }
            kept.forEachIndexed { index, m ->
                if (m.position != index) g.dao.putMember(m.copy(position = index))
            }
            order(collection)
            duplicates.size
        }
    }

    suspend fun removeMember(id: String) {
        g.db.withTransaction {
            val member = g.dao.member(id)
            g.dao.deleteMember(id)
            journal("members", id, null)
            member?.let { order(it.collection) }
        }
    }

    suspend fun reorder(values: List<Member>) {
        g.db.withTransaction {
            values.forEachIndexed { index, m ->
                val value = m.copy(position = index)
                g.dao.putMember(value)
            }
            for (collection in values.map { it.collection }.distinct()) order(collection)
        }
    }

    suspend fun like(id: String) {
        g.db.withTransaction {
            if (g.dao.isLiked(id)) {
                g.dao.deleteLike(id)
                journal("likes", id, null)
            } else {
                g.dao.putLike(Like(id))
                journal("likes", id, buildJsonObject { put("track", id) })
            }
        }
    }

    suspend fun unlikeAll(ids: List<String>): Int =
        g.db.withTransaction {
            var removed = 0
            for (id in ids.distinct()) {
                if (g.dao.isLiked(id)) {
                    g.dao.deleteLike(id)
                    journal("likes", id, null)
                    removed++
                }
            }
            removed
        }

    // move songs from one watched folder into recoverable in-app Trash without wiping them permanently
    suspend fun clearWatchedFolderToTrash(rootId: String): Pair<Int, Int> {
        val root = g.dao.roots().firstOrNull { it.id == rootId } ?: error("Watched folder not found")
        // compare exact tree document ids so Music never matches Music2
        val rootTreeId =
            if (root.uri.isNotBlank())
                runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(root.uri)) }.getOrNull()
            else null
        val targetTracks =
            g.dao.tracks().filter { t ->
                t.root == rootId ||
                    (rootTreeId != null &&
                        runCatching {
                            DocumentsContract.getTreeDocumentId(Uri.parse(t.uri)) == rootTreeId
                        }.getOrDefault(false))
            }
        if (targetTracks.isEmpty()) return 0 to 0
        var trashed = 0
        var failed = 0
        for (track in targetTracks) {
            runCatching { trash(listOf(track.id)) }
                .onSuccess { trashed++ }
                .onFailure {
                    if (it is CancellationException) throw it
                    failed++
                }
        }
        return trashed to failed
    }

    fun requireMusicFolder(folder: String = g.prefs.state.value.musicDir): DocumentFile {
        require(folder.isNotBlank()) { "Choose an audio folder in Settings first" }
        val uri = Uri.parse(folder)
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault("")
        require(
            !Regex("(^|:)Android/(data|obb)(/|$)", RegexOption.IGNORE_CASE)
                .containsMatchIn(documentId)
        ) {
            "Choose a public folder such as Music, outside Android/data"
        }
        require(
            g.context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        ) {
            "Choose the audio folder again and allow folder access"
        }
        val root =
            DocumentFile.fromTreeUri(g.context, uri)
                ?: error("Audio folder is unavailable; choose it again in Settings")
        require(root.isDirectory && root.canRead() && root.canWrite()) {
            "Audio folder access was lost; choose it again in Settings"
        }
        return root
    }

    suspend fun chooseMusicFolder(uri: Uri) {
        grant(uri)
        requireMusicFolder(uri.toString())
        recovery.prepareFolder(uri.toString())
        g.prefs.update { it.copy(musicDir = uri.toString()) }
        register(uri)
    }

    fun appStoredAudio(track: Track): File? =
        runCatching {
                if (!track.uri.startsWith("file:")) return null
                val file = File(java.net.URI(track.uri)).canonicalFile
                val root = File(g.context.filesDir, "music/Synced").canonicalFile
                file.takeIf { it.isFile && it.path.startsWith(root.path + File.separator) }
            }
            .getOrNull()

    val copyingMusic = MutableStateFlow(false)
    val copyMusicStatus = MutableStateFlow("")
    val clearingFolder = MutableStateFlow(false)
    val clearFolderStatus = MutableStateFlow("")

    // permanently deletes all audio files and SillyPlayer Trash inside the selected folder without journaling deletions to desktop
    suspend fun clearMusicFolder() {
        check(clearingFolder.compareAndSet(false, true)) { "Folder clearing is already running" }
        clearFolderStatus.value = "Preparing to clear audio folder…"
        try {
            g.withExclusiveDownloads {
                g.syncGate.withLock {
                    g.fileGate.withLock {
                        check(!g.resetting.value) { "Library reset is in progress" }
                        check(!g.sync.state.value.busy && !g.backup.state.value.busy && !isIndexing) {
                            "Finish or cancel sync, backup, and folder scanning before clearing the audio folder"
                        }
                        val folder = requireMusicFolder()
                        val folderName = folder.name ?: "audio folder"

                        fun deleteDocumentUri(uri: Uri): Boolean =
                            runCatching { DocumentsContract.deleteDocument(g.context.contentResolver, uri) }
                                .getOrDefault(false) ||
                                runCatching { DocumentFile.fromSingleUri(g.context, uri)?.delete() == true }
                                    .getOrDefault(false)

                        val projection =
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                            )

                        val coroutineCtx = currentCoroutineContext()
                        val result =
                            clearFolderTree(
                                rootUri = folder.uri.toString(),
                                rootKey = documentKey(folder.uri.toString()),
                                rootName = folderName,
                                audioExtensions = audio,
                                listChildren = { dirUriString ->
                                    try {
                                        val dirUri = Uri.parse(dirUriString)
                                        val childrenUri =
                                            DocumentsContract.buildChildDocumentsUriUsingTree(
                                                dirUri,
                                                DocumentsContract.getDocumentId(dirUri),
                                            )
                                        val cursor =
                                            g.context.contentResolver.query(
                                                childrenUri,
                                                projection,
                                                null,
                                                null,
                                                null,
                                            ) ?: return@clearFolderTree null
                                        val entries = mutableListOf<ClearFolderEntry>()
                                        cursor.use { c ->
                                            while (c.moveToNext()) {
                                                val docId = c.getString(0) ?: continue
                                                val name = c.getString(1) ?: ""
                                                val mime = c.getString(2) ?: ""
                                                val child =
                                                    DocumentsContract.buildDocumentUriUsingTree(
                                                        dirUri,
                                                        docId,
                                                    )
                                                entries +=
                                                    ClearFolderEntry(
                                                        uri = child.toString(),
                                                        key = documentKey(child.toString()),
                                                        name = name,
                                                        mime = mime,
                                                        isDirectory =
                                                            mime == DocumentsContract.Document.MIME_TYPE_DIR,
                                                    )
                                            }
                                        }
                                        entries
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: SecurityException) {
                                        null
                                    } catch (_: IllegalArgumentException) {
                                        null
                                    } catch (_: android.os.RemoteException) {
                                        null
                                    } catch (_: RuntimeException) {
                                        null
                                    }
                                },
                                deleteUri = { uriString -> deleteDocumentUri(Uri.parse(uriString)) },
                                onProgress = { deleted ->
                                    if (deleted % 5 == 0 || deleted == 1) {
                                        clearFolderStatus.value = "Deleting songs ($deleted)…"
                                    }
                                },
                                checkActive = { coroutineCtx.ensureActive() },
                            )

                        // only prune tracks and trash records whose files were confirmed deleted
                        val plan =
                            planClearFolderCleanup(
                                tracks = g.dao.recoveryTracks(),
                                trashEntries = g.dao.trash(),
                                deletedKeys = result.deletedKeys,
                                keyOf = ::documentKey,
                            )

                        if (plan.confirmedTrackIds.isNotEmpty() || plan.confirmedTrashTrackIds.isNotEmpty()) {
                            if (plan.confirmedTrackIds.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    g.engine.value?.removeTracks(plan.confirmedTrackIds)
                                }
                            }
                            g.db.withTransaction {
                                for (chunk in plan.confirmedTrashTrackIds.chunked(400)) {
                                    g.dao.deleteTrashByTrackIds(chunk)
                                }
                                for (chunk in plan.confirmedTrackIds.chunked(400)) {
                                    g.dao.deleteMembersByTrackIds(chunk)
                                    g.dao.deleteLikesByTrackIds(chunk)
                                    g.dao.deleteLyricsByTrackIds(chunk)
                                    g.dao.deleteTrashByTrackIds(chunk)
                                    g.dao.deleteOutboxForKeys(chunk)
                                    g.dao.deleteReplicasForKeys(chunk)
                                    g.dao.deleteConflictsForKeys(chunk)
                                    g.dao.deleteTracksByIds(chunk)
                                }
                                if (plan.confirmedTrackIds.isNotEmpty()) {
                                    g.dao.resetPeerCursors()
                                }
                            }
                        }
                        runCatching { recovery.saveNow(allowEmpty = !result.incompleteTraversal && result.errors.isEmpty()) }
                            .onFailure { if (it is CancellationException) throw it }
                        val summary =
                            if (result.incompleteTraversal) {
                                "Cleared ${result.deletedFiles} audio files from $folderName (some folders could not be read; remaining library data kept)"
                            } else {
                                "Cleared ${result.deletedFiles} audio files from $folderName"
                            }
                        clearFolderStatus.value =
                            summary + if (result.errors.isEmpty()) "" else "\n" + result.errors.joinToString("\n")
                    }
                }
            }
        } finally {
            clearingFolder.value = false
        }
    }

    suspend fun copyAppStoredMusic() {
        check(copyingMusic.compareAndSet(false, true)) { "Music copy is already running" }
        try {
            g.withExclusiveDownloads {
                g.syncGate.withLock {
                    g.fileGate.withLock {
                        check(!g.resetting.value) { "Library reset is in progress" }
                        requireMusicFolder()
                        val root =
                            g.dao.roots().firstOrNull { it.uri == g.prefs.state.value.musicDir }
                        val tracks =
                            g.dao.tracks().filter {
                                !it.deleted && it.mergedInto.isBlank() && appStoredAudio(it) != null
                            }
                        var copied = 0
                        val errors = mutableListOf<String>()
                        for ((index, track) in tracks.withIndex()) {
                            currentCoroutineContext().ensureActive()
                            copyMusicStatus.value =
                                "Saving ${index + 1}/${tracks.size}: ${track.title}"
                            try {
                                val source = appStoredAudio(track) ?: continue
                                val name =
                                    track.fileName.ifBlank {
                                        safeName(track.title) + "." + source.extension
                                    }
                                val uri =
                                    publish(source, name, dev.sillyplayer.sync.syncAudioMime(name))
                                val updated =
                                    track.copy(
                                        uri = uri,
                                        root = root?.id.orEmpty(),
                                        available = true,
                                    )
                                try {
                                    g.dao.putTrack(updated)
                                } catch (e: Exception) {
                                    DocumentFile.fromSingleUri(g.context, Uri.parse(uri))?.delete()
                                    throw e
                                }
                                // keep the private original so a playing/queued decoder isn't interrupted future app sessions use the verified public copy, IDs and playlists stay intact
                                withContext(Dispatchers.Main) {
                                    g.engine.value?.updateTrack(updated)
                                }
                                copied++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                errors += "${track.title}: ${e.message}"
                            }
                        }
                        copyMusicStatus.value =
                            "$copied songs saved to selected folder" +
                                if (errors.isEmpty()) ""
                                else "\n" + errors.take(5).joinToString("\n")
                    }
                }
            }
        } finally {
            copyingMusic.value = false
        }
    }

    suspend fun destination(
        name: String,
        mime: String,
        folder: String = g.prefs.state.value.musicDir,
    ): DocumentFile {
        val root = requireMusicFolder(folder)
        // preserve file extension if a long song title gets trimmed down to 150 chars
        val rawDot = name.lastIndexOf('.')
        val rawExt = if (rawDot in 1 until name.length - 1) name.substring(rawDot + 1) else ""
        val cleanExt = rawExt.replace(Regex("[^A-Za-z0-9]"), "").take(8).lowercase()
        val clean =
            if (cleanExt.isNotEmpty()) {
                val base = safeName(name.substring(0, rawDot)).take(150 - cleanExt.length - 1).trimEnd('.', ' ').ifBlank { "Audio" }
                "$base.$cleanExt"
            } else safeName(name)
        // match mime to extension so Android SAF doesn't append a duplicate extension on createFile
        val ext = clean.substringAfterLast('.', "").lowercase()
        val resolvedMime =
            if (ext.isNotEmpty())
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            else mime
        return root.createFile(resolvedMime, clean) ?: error("Could not create destination file")
    }

    // publish and index under one gate, so folder observers cannot index a partial download
    suspend fun publishDownload(file: File, name: String, mime: String, folder: String,
        source: Source?, cover: File?, indexed: (Track) -> Unit): String = g.fileGate.withLock {
        val uri = publish(file, name, mime, folder)
        val matchedRoot = g.dao.roots().firstOrNull { it.uri == folder }?.id.orEmpty()
        if (source != null) {
            var track = indexUnlocked(uri, source, force = true, rootId = matchedRoot)
            if (track.art.isBlank() && cover?.isFile == true) {
                val target = File(g.context.filesDir, "art/downloads/${track.id}.jpg")
                target.parentFile?.mkdirs()
                cover.copyTo(target, overwrite = true)
                track = track.copy(art = target.toURI().toString())
                saveTrack(track)
            }
            indexed(track)
        }
        uri
    }

    suspend fun repairTrackUri(trackId: String): Track? = g.fileGate.withLock {
        val track = g.dao.track(trackId) ?: return@withLock null
        val readable =
            track.uri.isNotBlank() &&
                runCatching { g.input(track.uri).use { it.read() >= 0 } }.getOrDefault(false)
        if (readable) return@withLock track
        val candidates = LinkedHashSet<String>()
        if (g.prefs.state.value.musicDir.isNotBlank()) candidates += g.prefs.state.value.musicDir
        for (root in g.dao.roots()) candidates += root.uri
        val wantName = track.fileName.ifBlank {
            runCatching {
                DocumentsContract.getDocumentId(Uri.parse(track.uri)).substringAfterLast('/')
            }.getOrDefault("")
        }
        val wantStem = wantName.substringBeforeLast('.', wantName)
        var matchUri: String? = null
        var matchRootId = track.root
        for (folderUri in candidates) {
            val root = DocumentFile.fromTreeUri(g.context, Uri.parse(folderUri)) ?: continue
            if (!root.canRead()) continue
            val rootId = g.dao.roots().firstOrNull { it.uri == folderUri }?.id.orEmpty()
            val files = runCatching { root.listFiles() }.getOrDefault(emptyArray())
            val exactMatch = files.firstOrNull { f ->
                f.isFile &&
                    f.name == wantName &&
                    (track.hash.isBlank() ||
                        runCatching { g.input(f.uri.toString()).use { it.sha256() } == track.hash }.getOrDefault(false))
            }
            val prefixMatch =
                if (exactMatch == null && wantStem.isNotBlank())
                    files.firstOrNull { f ->
                        val fname = f.name ?: return@firstOrNull false
                        val ext = fname.substringAfterLast('.', "").lowercase()
                        f.isFile &&
                            ext in audio &&
                            fname.startsWith(wantStem) &&
                            (track.hash.isBlank() ||
                                runCatching { g.input(f.uri.toString()).use { it.sha256() } == track.hash }.getOrDefault(false))
                    }
                else null
            val byName = exactMatch ?: prefixMatch
            if (byName != null) {
                matchUri = byName.uri.toString()
                matchRootId = rootId.ifBlank { matchRootId }
                break
            }
            if (track.hash.isNotBlank()) {
                val byHash = files.firstOrNull { f ->
                    f.isFile && (track.size <= 0L || f.length() == track.size) &&
                        runCatching { g.input(f.uri.toString()).use { it.sha256() } == track.hash }.getOrDefault(false)
                }
                if (byHash != null) {
                    matchUri = byHash.uri.toString()
                    matchRootId = rootId.ifBlank { matchRootId }
                    break
                }
            }
        }
        if (matchUri != null) {
            val repaired = indexUnlocked(matchUri, force = true, rootId = matchRootId, knownTrack = track)
            withContext(Dispatchers.Main) { g.engine.value?.updateTrack(repaired) }
            repaired
        } else {
            val unavailable = track.copy(available = false)
            g.dao.putTrack(unavailable)
            withContext(Dispatchers.Main) { g.engine.value?.updateTrack(unavailable) }
            null
        }
    }

    data class DocumentMeta(val name: String, val size: Long, val modified: Long)

    fun documentMeta(uri: String): DocumentMeta {
        var name = Uri.parse(uri).lastPathSegment ?: "Audio"
        var size = 0L
        var modified = 0L
        if (uri.startsWith("content:")) {
            runCatching {
                g.context.contentResolver.query(Uri.parse(uri), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            .takeIf { it >= 0 }
                            ?.let { name = c.getString(it) ?: name }
                        c.getColumnIndex(OpenableColumns.SIZE)
                            .takeIf { it >= 0 }
                            ?.let { size = c.getLong(it) }
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            .takeIf { it >= 0 }
                            ?.let { modified = c.getLong(it) }
                    }
                }
            }
        } else {
            val f = File(Uri.parse(uri).path ?: uri)
            name = f.name
            size = f.length()
            modified = f.lastModified()
        }
        return DocumentMeta(name, size, modified)
    }

    suspend fun publish(
        file: File,
        name: String,
        mime: String,
        folder: String = g.prefs.state.value.musicDir,
        created: (String) -> Unit = {},
        expectedHash: String? = null,
    ): String {
        val target = destination(name, mime, folder)
        try {
            created(target.uri.toString())
            val sourceHash =
                g.output(target.uri.toString()).use { out ->
                    file.inputStream().use { it.copyAndSha256(out) }
                }
            if (expectedHash != null) {
                require(sourceHash == expectedHash && target.length() == file.length()) {
                    "Published file failed checksum verification"
                }
            } else {
                require(g.input(target.uri.toString()).use { it.sha256() } == sourceHash) {
                    "Published file failed checksum verification"
                }
            }
            return target.uri.toString()
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    suspend fun replaceContent(uri: String, file: File) =
        g.fileGate.withLock { replaceContentUnlocked(uri, file) }

    internal suspend fun replaceContentUnlocked(uri: String, file: File) {
        val stage = File(g.context.filesDir, "edits/" + uuid()).also { it.mkdirs() }
        val original = File(stage, "original")
        val originalHash = g.input(uri).use { input -> original.outputStream().use { input.copyAndSha256(it) } }
        File(stage, "recovery.json")
            .writeText(
                buildJsonObject {
                        put("uri", uri)
                        put("hash", originalHash)
                    }
                    .toString()
            )
        try {
            val replacementHash =
                g.output(uri).use { out -> file.inputStream().use { it.copyAndSha256(out) } }
            require(g.input(uri).use { it.sha256() } == replacementHash) {
                "Replacement checksum mismatch"
            }
            stage.deleteRecursively()
        } catch (e: Exception) {
            runCatching {
                g.output(uri).use { out -> original.inputStream().use { it.copyTo(out) } }
            }
            throw IOException("Cannot update this audio file: ${e.message}", e)
        }
    }

    suspend fun editTags(
        id: String,
        title: String,
        artist: String,
        album: String,
        albumArtist: String,
        cover: String = "",
    ) =
        g.fileGate.withLock {
            val t = g.dao.track(id) ?: return@withLock
            val stage = File(g.context.filesDir, "edits/" + uuid()).also { it.mkdirs() }
            val original = File(stage, "original")
            val edited =
                File(stage, "edited." + (document(t.uri)?.name?.substringAfterLast('.') ?: "mp3"))
            val originalHash = g.input(t.uri).use { input -> original.outputStream().use { input.copyAndSha256(it) } }
            original.copyTo(edited)
            val coverFile =
                if (cover.isNotEmpty())
                    File(stage, "cover").also { f ->
                        g.input(cover).use { input -> f.outputStream().use { input.copyTo(it) } }
                    }
                else null
            val tags =
                buildJsonObject {
                        put("title", title)
                        put("artist", artist)
                        put("album", album)
                        put("albumArtist", albumArtist)
                    }
                    .toString()
            require(NativeMedia.edit(edited.path, tags, coverFile?.path ?: "")) {
                "This format cannot be safely edited"
            }
            File(stage, "recovery.json")
                .writeText(
                    buildJsonObject {
                            put("uri", t.uri)
                            put("hash", originalHash)
                        }
                        .toString()
                )
            try {
                val editedHash =
                    g.output(t.uri).use { out ->
                        edited.inputStream().use { it.copyAndSha256(out) }
                    }
                require(g.input(t.uri).use { it.sha256() } == editedHash) {
                    "Tag write verification failed"
                }
                val updated = indexUnlocked(t.uri, force = true)
                withContext(Dispatchers.Main) { g.engine.value?.updateTrack(updated) }
                stage.deleteRecursively()
            } catch (e: Exception) {
                runCatching {
                    g.output(t.uri).use { out -> original.inputStream().use { it.copyTo(out) } }
                }
                throw IOException(
                    "Could not save embedded tags: ${e.message}. Original recovery copy retained.",
                    e,
                )
            }
        }

    suspend fun batchEditTags(
        ids: List<String>,
        artist: String?,
        album: String?,
        albumArtist: String?,
        cover: String?,
    ): String {
        val uniqueIds = ids.distinct()
        var updated = 0
        var fallbackDbOnly = 0
        var skippedCovers = 0
        for (id in uniqueIds) {
            val t = g.dao.track(id) ?: continue
            if (t.deleted) continue
            val newArtist = artist?.takeIf { it.isNotBlank() } ?: t.artist
            val newAlbum = album?.takeIf { it.isNotBlank() } ?: t.album
            val newAlbumArtist = albumArtist?.takeIf { it.isNotBlank() } ?: t.albumArtist
            val newCover = cover?.takeIf { it.isNotBlank() } ?: ""
            val wroteEmbedded =
                t.available &&
                    t.uri.isNotBlank() &&
                    runCatching {
                        editTags(id, t.title, newArtist, newAlbum, newAlbumArtist, newCover)
                    }.onFailure { if (it is CancellationException) throw it }.isSuccess
            if (wroteEmbedded) {
                updated++
            } else {
                val patched = t.copy(
                    artist = newArtist,
                    album = newAlbum,
                    albumArtist = newAlbumArtist,
                )
                saveTrack(patched)
                withContext(Dispatchers.Main) { g.engine.value?.updateTrack(patched) }
                updated++
                fallbackDbOnly++
                if (newCover.isNotBlank()) skippedCovers++
            }
        }
        val coverNote =
            if (skippedCovers > 0) ", $skippedCovers cover${if (skippedCovers == 1) "" else "s"} skipped"
            else ""
        return "Updated tags for $updated " +
            (if (updated == 1) "song" else "songs") +
            if (fallbackDbOnly > 0) " ($fallbackDbOnly saved in library only$coverNote)" else ""
    }

    suspend fun cleanTitles(ids: List<String>): String {
        val uniqueIds = ids.distinct()
        var cleaned = 0
        for (id in uniqueIds) {
            val t = g.dao.track(id) ?: continue
            if (t.deleted) continue
            val nextTitle = cleanSongTitle(t.title)
            if (nextTitle == t.title) continue
            val wroteEmbedded =
                t.available &&
                    t.uri.isNotBlank() &&
                    runCatching {
                        editTags(id, nextTitle, t.artist, t.album, t.albumArtist, "")
                    }.onFailure { if (it is CancellationException) throw it }.isSuccess
            if (!wroteEmbedded) {
                val patched = t.copy(title = nextTitle)
                saveTrack(patched)
                withContext(Dispatchers.Main) { g.engine.value?.updateTrack(patched) }
            }
            cleaned++
        }
        return if (cleaned == 0) "All selected titles are already clean"
        else "Cleaned $cleaned " + if (cleaned == 1) "title" else "titles"
    }

    suspend fun exportPlaylistM3u(collectionId: String, destUri: String): String {
        val allTracks = g.dao.tracks()
        val trackById = allTracks.associateBy { it.id }
        val tracks =
            when (collectionId) {
                "liked" -> {
                    val likedIds = g.dao.likes().mapTo(HashSet()) { it.track }
                    allTracks.filter { it.id in likedIds }
                }
                "recent" -> {
                    g.dao.plays()
                        .sortedByDescending { it.playedAt }
                        .map { it.track }
                        .distinct()
                        .take(100)
                        .mapNotNull { trackById[it] }
                }
                else -> g.dao.members(collectionId).mapNotNull { trackById[it.track] }
            }
        require(tracks.isNotEmpty()) { "No songs to export in this playlist" }
        val content = formatM3u(tracks)
        g.output(destUri).use { out -> out.write(content.toByteArray(Charsets.UTF_8)) }
        return "Exported ${tracks.size} " + if (tracks.size == 1) "song" else "songs"
    }

    suspend fun importPlaylistM3u(sourceUri: String): String {
        val content =
            g.input(sourceUri).use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }
        val entries = parseM3u(content)
        require(entries.isNotEmpty()) { "No songs found in that M3U playlist" }

        val allTracks = g.dao.tracks()
        val byUri = HashMap<String, String>()
        val byFileName = HashMap<String, String>()
        val byArtistTitle = HashMap<String, String>()
        val byTitle = HashMap<String, String>()
        for (t in allTracks) {
            if (t.uri.isNotBlank()) byUri[t.uri.lowercase(java.util.Locale.ROOT)] = t.id
            val fn = t.fileName.ifBlank { document(t.uri)?.name.orEmpty() }.lowercase(java.util.Locale.ROOT)
            if (fn.isNotBlank() && fn !in byFileName) byFileName[fn] = t.id
            val titleKey = t.title.trim().lowercase(java.util.Locale.ROOT)
            val artistKey = t.artist.trim().lowercase(java.util.Locale.ROOT)
            if (titleKey.isNotEmpty()) {
                if (titleKey !in byTitle) byTitle[titleKey] = t.id
                if (artistKey.isNotEmpty()) byArtistTitle["$artistKey|$titleKey"] = t.id
            }
        }

        val matched = ArrayList<String>()
        var unmatched = 0
        for (entry in entries) {
            val rawPath = entry.path.trim()
            val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\').lowercase(java.util.Locale.ROOT)
            var found = byUri[rawPath.lowercase(java.util.Locale.ROOT)]
            if (found == null && fileName.isNotEmpty()) found = byFileName[fileName]
            if (found == null && entry.title.isNotBlank()) {
                val tKey = entry.title.trim().lowercase(java.util.Locale.ROOT)
                val aKey = entry.artist.trim().lowercase(java.util.Locale.ROOT)
                if (aKey.isNotEmpty()) found = byArtistTitle["$aKey|$tKey"]
                if (found == null) found = byTitle[tKey]
            }
            if (found != null) matched += found else unmatched++
        }
        require(matched.isNotEmpty()) {
            "None of the ${entries.size} songs in this playlist matched your library"
        }
        val docName =
            document(sourceUri)?.name?.substringBeforeLast('.')?.trim().orEmpty()
                .ifEmpty { "Imported Playlist" }
        val cid = uuid()
        collection(docName, "playlist", cid, "")
        add(cid, matched, allowDuplicates = true)
        return "Imported \"$docName\" · ${matched.size} " +
            (if (matched.size == 1) "song" else "songs") +
            if (unmatched > 0) " · $unmatched not in library" else ""
    }

    private suspend fun recoverTrash() {
        for (entry in g.dao.trash()) {
            val track = g.dao.track(entry.track) ?: continue
            if (track.deleted) continue
            if (document(entry.original)?.exists() == true) {
                document(entry.stored)?.delete()
                g.dao.deleteTrash(entry.track)
            } else if (
                runCatching { g.input(entry.stored).use { it.sha256() } }.getOrNull() == entry.hash
            ) {
                g.db.withTransaction {
                    g.dao.putTrack(track.copy(deleted = true, available = false))
                    journal("tracks", track.id, null)
                }
            }
        }
    }

    private suspend fun recoverWrites() {
        val publication = File(g.context.filesDir, "restore-publish.json")
        if (publication.exists())
            runCatching {
                    val journal = readRestorePublications(publication)
                    for (uri in journal.uris) if (g.dao.byUri(uri) == null) {
                        val file = document(uri)
                        require(file == null || !file.exists() || file.delete()) {
                            "Cannot remove an interrupted restore file"
                        }
                    }
                    require(journal.problem == null) { journal.problem.orEmpty() }
                    publication.delete()
                }
                .onFailure {
                    status.value = "Interrupted restore cleanup needs attention: ${it.message}"
                }

        val root = File(g.context.filesDir, "edits")
        for (dir in root.listFiles().orEmpty()) {
            val record = File(dir, "recovery.json")
            if (!record.isFile) continue
            runCatching {
                    val j = JSONObject(record.readText())
                    val original = File(dir, "original")
                    require(original.inputStream().use { it.sha256() } == j.getString("hash"))
                    g.output(j.getString("uri")).use { out ->
                        original.inputStream().use { it.copyTo(out) }
                    }
                    dir.deleteRecursively()
                }
                .onFailure {
                    status.value = "A metadata recovery copy needs attention: ${it.message}"
                }
        }
    }

    suspend fun trash(ids: List<String>) {
        g.fileGate.withLock { trashUnlocked(ids) }
    }

    private suspend fun trashUnlocked(ids: List<String>, removeFromEngine: Boolean = true): Set<String> {
        val trashed = LinkedHashSet<String>()
        var bin: DocumentFile? = null
        for (id in ids.distinct()) {
            val t = g.dao.track(id) ?: continue
            if (t.deleted) continue
            val original = if (t.uri.isBlank()) null else runCatching { document(t.uri) }.getOrNull()
            val readable = original != null && runCatching {
                original.exists() && original.canRead() && g.input(t.uri).use { it.read() >= 0 }
            }.getOrDefault(false)
            if (t.removeWithoutAudio(readable)) {
                // no audio lives here: removing the record needs no folder/storage grant
                g.db.withTransaction {
                    g.dao.putTrack(t.removedFromLibrary())
                    journal("tracks", id, null)
                }
                if (removeFromEngine) withContext(Dispatchers.Main) { g.engine.value?.removeTracks(setOf(id)) }
                trashed += id
                continue
            }
            requireNotNull(original)
            require(original.canWrite()) { "${t.title}: file is read-only; grant write access to its folder" }
            if (bin == null) {
                val root = requireMusicFolder()
                bin = root.findFile(".sillyplayer-trash") ?: root.createDirectory(".sillyplayer-trash")
                    ?: error("Cannot create Trash")
            }
            val originalName = original.name ?: t.title
            val stored =
                requireNotNull(bin).createFile(
                    original.type ?: "application/octet-stream",
                    id + "-" + safeName(original.name ?: t.title),
                ) ?: error("Cannot create Trash file")
            var originalRemoved = false
            try {
                val sourceHash =
                    g.input(t.uri).use { input ->
                        g.output(stored.uri.toString()).use { input.copyAndSha256(it) }
                    }
                val hash = g.input(stored.uri.toString()).use { it.sha256() }
                require(hash == sourceHash)
                g.dao.putTrash(TrashEntry(id, t.uri, stored.uri.toString(), originalName, hash))
                require(original.delete()) {
                    "Provider refused to remove the original; it was left in place"
                }
                originalRemoved = true
                g.db.withTransaction {
                    g.dao.putTrash(
                        TrashEntry(id, t.uri, stored.uri.toString(), originalName, hash)
                    )
                    g.dao.putTrack(t.removedFromLibrary())
                    journal("tracks", id, null)
                }
                if (removeFromEngine) withContext(Dispatchers.Main) { g.engine.value?.removeTracks(setOf(id)) }
                trashed += id
            } catch (e: Exception) {
                if (!originalRemoved) {
                    withContext(NonCancellable) {
                        runCatching { stored.delete() }
                        runCatching { g.dao.deleteTrash(id) }
                    }
                }
                throw e
            }
        }
        return trashed
    }

    suspend fun restoreTrash(entry: TrashEntry) =
        g.fileGate.withLock {
            val stored = document(entry.stored) ?: error("Trash file is unavailable")
            require(g.input(entry.stored).use { it.sha256() } == entry.hash) {
                "Trash file checksum changed"
            }
            val target = destination(entry.name, stored.type ?: "audio/mpeg")
            try {
                g.input(entry.stored).use { input ->
                    g.output(target.uri.toString()).use { input.copyTo(it) }
                }
                if (g.input(target.uri.toString()).use { it.sha256() } != entry.hash) {
                    error("Trash restore failed its checksum; original kept in Trash")
                }
                val meta = documentMeta(target.uri.toString())
                val matchedRoot =
                    g.prefs.state.value.musicDir.takeIf { it.isNotBlank() }?.let { dir ->
                        g.dao.roots().firstOrNull { it.uri == dir }?.id.orEmpty()
                    }.orEmpty()
                val old = g.dao.track(entry.track) ?: error("Song record missing")
                saveTrack(
                    old.copy(
                        uri = target.uri.toString(),
                        root = matchedRoot.ifBlank { old.root },
                        fileName = meta.name.ifBlank { old.fileName },
                        size = if (meta.size > 0L) meta.size else old.size,
                        modified = if (meta.modified > 0L) meta.modified else old.modified,
                        available = true,
                        deleted = false,
                        mergedInto = "",
                    )
                )
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            if (stored.delete() || !stored.exists()) {
                g.dao.deleteTrash(entry.track)
            }
        }

    suspend fun emptyTrash() =
        g.fileGate.withLock {
            for (entry in g.dao.trash()) {
                val f = document(entry.stored)
                if (f != null && f.exists()) {
                    require(f.delete()) { "Could not empty ${entry.name}" }
                }
                g.dao.deleteTrash(entry.track)
            }
        }

    suspend fun duplicates(): List<List<Track>> {
        val rows = g.dao.tracks()
        val fresh =
            rows.mapNotNull { track ->
                if (!track.available || track.uri.isBlank()) return@mapNotNull null
                val hash =
                    if (track.hash.matches(Regex("[a-f0-9]{64}"))) {
                        // reuse the cached hash when the file is still readable and unmodified
                        val readable = runCatching { g.input(track.uri).use { it.read() >= 0 } }.getOrDefault(false)
                        if (!readable) return@mapNotNull null
                        track.hash
                    } else {
                        runCatching { g.input(track.uri).use { it.sha256() } }.getOrNull() ?: return@mapNotNull null
                    }
                if (hash != track.hash) track.copy(hash = hash).also { g.dao.putTrack(it) }
                else track
            }
        return fresh
            .filter { it.hash.isNotBlank() && it.available }
            .groupBy { it.hash }
            .values
            .filter { it.size > 1 }
    }

    suspend fun consolidate(keep: String, remove: List<String>) = g.fileGate.withLock {
        require(keep !in remove)
        val targets = remove.distinct()
        val keeper = g.dao.track(keep) ?: error("Kept song is unavailable")
        val loaded = withContext(Dispatchers.Main) { g.engine.value?.state?.value?.music?.id }
        require(loaded !in targets) { "Keep the loaded song before consolidating this group" }
        require(g.input(keeper.uri).use { it.sha256() } == keeper.hash) {
            "The kept file changed; scan again"
        }
        for (id in targets) {
            val track = g.dao.track(id) ?: error("Duplicate no longer exists")
            require(
                track.hash == keeper.hash && g.input(track.uri).use { it.sha256() } == keeper.hash
            ) {
                "A duplicate changed; scan again"
            }
        }
        // trash duplicates before migrating metadata so failed deletes never leave orphaned merges
        val actuallyRemoved = LinkedHashSet<String>()
        var trashFailure: Exception? = null
        for (id in targets) {
            try {
                actuallyRemoved += trashUnlocked(listOf(id), removeFromEngine = false)
            } catch (e: Exception) {
                trashFailure = e
                break
            }
        }
        if (actuallyRemoved.isNotEmpty()) {
            withContext(NonCancellable) {
                g.db.withTransaction {
                    var keepLyrics = g.dao.lyrics(keep)
                    for (id in actuallyRemoved) {
                        for (m in g.dao.membersForTrack(id)) {
                            val value = m.copy(track = keep)
                            g.dao.putMember(value)
                            journal("members", value.id, JsonCodec.encodeToJsonElement(value))
                        }
                        if (g.dao.isLiked(id)) {
                            if (!g.dao.isLiked(keep)) {
                                g.dao.putLike(Like(keep))
                                journal("likes", keep, buildJsonObject { put("track", keep) })
                            }
                            g.dao.deleteLike(id)
                            journal("likes", id, null)
                        }
                        for (c in g.dao.countersForTrack(id)) {
                            val value = c.copy(track = keep)
                            g.dao.putCounter(value)
                            if (value.device == g.prefs.deviceId)
                                journal(
                                    "counters",
                                    value.device + ":" + value.component,
                                    JsonCodec.encodeToJsonElement(value),
                                )
                        }
                        for (play in g.dao.playsForTrack(id)) {
                            val value = play.copy(track = keep)
                            g.dao.putPlay(value)
                            journal("plays", value.session, JsonCodec.encodeToJsonElement(value))
                        }
                        val dupLyrics = g.dao.lyrics(id)
                        if (dupLyrics != null && dupLyrics.lyrics.isNotBlank()) {
                            val shouldTransfer =
                                keepLyrics == null ||
                                    keepLyrics.lyrics.isBlank() ||
                                    (dupLyrics.picked && !keepLyrics.picked)
                            if (shouldTransfer) {
                                val transferred = dupLyrics.copy(track = keep, updatedAt = System.currentTimeMillis())
                                g.dao.putLyrics(transferred)
                                journal("lyrics", keep, JsonCodec.encodeToJsonElement(transferred))
                                keepLyrics = transferred
                            }
                        }
                        g.dao.track(id)?.let { g.dao.putTrack(it.copy(mergedInto = keep)) }
                    }
                }
                withContext(Dispatchers.Main) {
                    g.engine.value?.remapTracks(actuallyRemoved.associateWith { keeper })
                }
                g.prefs.update { prefs ->
                    if (prefs.excludedShuffleTracks.any { it in actuallyRemoved }) {
                        prefs.copy(
                            excludedShuffleTracks =
                                prefs.excludedShuffleTracks
                                    .map { id -> if (id in actuallyRemoved) keep else id }
                                    .distinct()
                        )
                    } else prefs
                }
            }
        }
        if (trashFailure != null) throw trashFailure
    }

    suspend fun reinstateFolder(treeUri: Uri): String {
        if (g.resetting.value) return "Wait for the current task to finish"
        val folder = DocumentFile.fromTreeUri(g.context, treeUri)
            ?: return "Could not open the selected folder"
        if (!folder.canRead()) return "Selected folder is not readable"

        val known = HashMap<String, Track>()
        val knownHashes = HashMap<String, MutableList<Track>>()
        for (track in g.dao.recoveryTracks()) {
            known[documentKey(track.uri)] = track
            if (!track.deleted && track.mergedInto.isBlank() && track.hash.isNotBlank())
                knownHashes.getOrPut(track.hash) { mutableListOf() }.add(track)
        }
        val knownTrash = g.dao.trash().mapTo(HashSet()) { it.track }
        val matchedRootId = g.dao.roots().firstOrNull { it.uri == treeUri.toString() }?.id.orEmpty()

        var checked = 0
        var reinstated = 0
        var linksRestored = 0
        var coversRestored = 0
        var failed = 0
        val visited = mutableSetOf<String>()

        // walk the picked folder, force-recheck tags/art/links, reinstate missing songs, and save to db mirror
        suspend fun walk(uri: Uri, depth: Int = 0) {
            if (depth >= 64 || !visited.add(documentKey(uri.toString()))) return
            val children =
                DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri,
                    DocumentsContract.getDocumentId(uri),
                )
            val projection =
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                )
            val cursor =
                g.context.contentResolver.query(children, projection, null, null, null) ?: return
            cursor.use { c ->
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val name = c.getString(1) ?: ""
                    if (name.startsWith(".sillyplayer")) continue
                    val docId = c.getString(0) ?: continue
                    val child = DocumentsContract.buildDocumentUriUsingTree(uri, docId)
                    val mime = c.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(child, depth + 1)
                    } else if (name.substringAfterLast('.').lowercase() in audio || mime.startsWith("audio/")) {
                        ++checked
                        val key = documentKey(child.toString())
                        val prev = known[key]
                        if (prev != null && (prev.id in knownTrash || prev.mergedInto == "sync-deleted")) continue
                        try {
                            g.fileGate.withLock {
                                val updated =
                                    indexUnlocked(
                                        child.toString(),
                                        force = true,
                                        rootId = matchedRootId,
                                        knownTrack = prev,
                                        knownHashes = knownHashes,
                                        knownTrash = knownTrash,
                                    )
                                known[key] = updated
                                knownHashes[updated.hash]?.removeAll { it.id == updated.id }
                                if (prev == null || prev.deleted) ++reinstated
                                if (prev?.sourceUrl.isNullOrBlank() && updated.sourceUrl.isNotBlank()) ++linksRestored
                                if (prev?.art.isNullOrBlank() && updated.art.isNotBlank()) ++coversRestored
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            ++failed
                        }
                        status.value = "Reinstating folder… $checked files checked"
                    }
                }
            }
        }

        walk(folder.uri)
        if (checked == 0) return "No audio files found in that folder"
        val savedDb =
            runCatching {
                    recovery.saveNow(allowEmpty = false)
                    g.prefs.state.value.musicDir.isNotBlank()
                }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
        status.value = "Library up to date"
        val parts = mutableListOf("Checked $checked ${if (checked == 1) "file" else "files"}")
        if (reinstated > 0) parts += "$reinstated reinstated"
        if (linksRestored > 0) parts += "$linksRestored source ${if (linksRestored == 1) "link" else "links"} restored"
        if (coversRestored > 0) parts += "$coversRestored ${if (coversRestored == 1) "cover" else "covers"} restored"
        if (failed > 0) parts += "$failed unreadable"
        if (reinstated == 0 && linksRestored == 0 && coversRestored == 0 && failed == 0)
            parts += "everything already up to date"
        if (savedDb) parts += "Database saved"
        return parts.joinToString(" · ")
    }

    suspend fun locate(id: String, uri: String) =
        g.fileGate.withLock {
            val old = g.dao.track(id) ?: error("Song not found")
            val hash = g.input(uri).use { it.sha256() }
            require(old.hash.isBlank() || hash == old.hash) {
                "The selected file is not an exact match"
            }
            val meta = documentMeta(uri)
            val matchedRoot =
                g.dao.roots().firstOrNull { root ->
                    val rootKey = documentKey(root.uri)
                    uri.startsWith(root.uri) || (rootKey.isNotBlank() && documentKey(uri).startsWith(rootKey))
                }?.id.orEmpty()
            saveTrack(
                old.copy(
                    uri = uri,
                    root = matchedRoot.ifBlank { old.root },
                    fileName = meta.name.ifBlank { old.fileName },
                    size = if (meta.size > 0L) meta.size else old.size,
                    modified = if (meta.modified > 0L) meta.modified else old.modified,
                    available = true,
                    deleted = false,
                    mergedInto = "",
                    hash = hash,
                )
            )
        }
}

internal data class ClearFolderEntry(
    val uri: String,
    val key: String,
    val name: String,
    val mime: String,
    val isDirectory: Boolean,
)

internal data class ClearFolderResult(
    val deletedKeys: Set<String>,
    val deletedFiles: Int,
    val errors: List<String>,
    val incompleteTraversal: Boolean,
)

internal data class ClearFolderCleanupPlan(
    val confirmedTrackIds: Set<String>,
    val confirmedTrashTrackIds: Set<String>,
)

internal fun clearFolderTree(
    rootUri: String,
    rootKey: String,
    rootName: String,
    audioExtensions: Set<String>,
    listChildren: (String) -> List<ClearFolderEntry>?,
    deleteUri: (String) -> Boolean,
    onProgress: (Int) -> Unit = {},
    checkActive: () -> Unit = {},
): ClearFolderResult {
    val deletedKeys = HashSet<String>()
    val visited = HashSet<String>()
    val errors = mutableListOf<String>()
    var deletedFiles = 0
    var incompleteTraversal = false

    fun walk(uri: String, key: String, label: String, depth: Int, insideTrash: Boolean): Boolean {
        if (depth >= 64 || !visited.add(key)) {
            incompleteTraversal = true
            if (errors.size < 5) errors += "$label: folder cycle or excessive nesting"
            return false
        }
        val children = listChildren(uri)
        if (children == null) {
            incompleteTraversal = true
            if (errors.size < 5) errors += "$label: could not list folder"
            return false
        }
        var allChildrenRemoved = true
        for (child in children) {
            checkActive()
            // preserve the folder's saved database files, they will be updated cleanly below
            if (!insideTrash && child.name.startsWith(".sillyplayer-library-")) {
                allChildrenRemoved = false
                continue
            }
            if (child.isDirectory) {
                val isTrashDir = insideTrash || child.name == ".sillyplayer-trash"
                val emptied =
                    walk(child.uri, child.key, child.name.ifBlank { label }, depth + 1, isTrashDir)
                if (emptied && (isTrashDir || depth > 0 || child.name != ".sillyplayer-trash")) {
                    if (!deleteUri(child.uri)) allChildrenRemoved = false
                } else {
                    allChildrenRemoved = false
                }
            } else if (
                insideTrash ||
                    child.name.substringAfterLast('.', "").lowercase() in audioExtensions ||
                    child.mime.startsWith("audio/")
            ) {
                if (deleteUri(child.uri)) {
                    deletedKeys += child.key
                    deletedFiles++
                    onProgress(deletedFiles)
                } else {
                    allChildrenRemoved = false
                    if (errors.size < 5) errors += "${child.name}: could not delete"
                }
            } else {
                allChildrenRemoved = false
            }
        }
        return allChildrenRemoved
    }

    walk(rootUri, rootKey, rootName, 0, false)
    return ClearFolderResult(deletedKeys, deletedFiles, errors, incompleteTraversal)
}

internal fun planClearFolderCleanup(
    tracks: List<Track>,
    trashEntries: List<TrashEntry>,
    deletedKeys: Set<String>,
    keyOf: (String) -> String,
): ClearFolderCleanupPlan {
    val confirmedTrackIds = HashSet<String>()
    val confirmedTrashTrackIds = HashSet<String>()
    val tracksById = tracks.associateBy { it.id }
    for (track in tracks) {
        if (keyOf(track.uri) in deletedKeys) {
            confirmedTrackIds += track.id
        }
    }
    for (entry in trashEntries) {
        val storedDeleted = keyOf(entry.stored) in deletedKeys
        val originalDeleted = keyOf(entry.original) in deletedKeys
        if (storedDeleted || entry.stored.isBlank()) {
            confirmedTrashTrackIds += entry.track
        }
        val track = tracksById[entry.track]
        // only drop the track row when its active file was deleted or its trashed copy was deleted
        if (originalDeleted || (storedDeleted && track != null && track.deleted)) {
            confirmedTrackIds += entry.track
        }
    }
    return ClearFolderCleanupPlan(confirmedTrackIds, confirmedTrashTrackIds)
}
