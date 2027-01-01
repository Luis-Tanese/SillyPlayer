package dev.sillyplayer.sync

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.room.withTransaction
import androidx.work.*
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import dev.sillyplayer.graph
import dev.sillyplayer.online.workNotification
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

data class SyncState(
    val busy: Boolean = false,
    val stage: String = "",
    val progress: Float = -1f,
    val message: String = "",
    val transferred: Long = 0,
)

data class SyncResolutionSummary(
    val resolved: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val total: Int = 0,
    val cancelled: Boolean = false,
    val message: String = "",
)

internal const val SYNC_DISCOVERY_PORT = 43818

internal class DiscoveryProbe(credential: String, timestamp: Long = System.currentTimeMillis() / 1000,
                              nonce: ByteArray = ByteArray(16).also(java.security.SecureRandom()::nextBytes)) {
    private val key = javax.crypto.spec.SecretKeySpec(
        MessageDigest.getInstance("SHA-256").digest(credential.toByteArray()), "HmacSHA256"
    )

    private fun sign(bytes: ByteArray) = javax.crypto.Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(bytes)
    }

    val packet: ByteArray = java.nio.ByteBuffer.allocate(28)
        .put("SP2?".toByteArray()).putLong(timestamp).put(nonce).array().let { it + sign(it) }

    fun replyPort(reply: ByteArray): Int? {
        if (reply.size != 38 || !reply.copyOfRange(0, 4).contentEquals("SP2!".toByteArray())) return null
        val expected = sign(reply.copyOfRange(0, 6) + packet)
        if (!MessageDigest.isEqual(expected, reply.copyOfRange(6, 38))) return null
        return (java.nio.ByteBuffer.wrap(reply).getShort(4).toInt() and 0xffff).takeIf { it != 0 }
    }
}

internal fun snapshotSongChoices(snapshot: List<SyncConflict>): List<SyncConflict> {
    val peer = snapshot.firstOrNull { it.entity == "tracks" }?.peer ?: return emptyList()
    return snapshot.filter { it.entity == "tracks" && it.peer == peer }.distinctBy { it.id }
}

internal fun usbLoopbackHost(host: String): String {
    val port = host.substringAfterLast(':', "43817").toIntOrNull()?.takeIf { it in 1..65535 } ?: 43817
    return "127.0.0.1:$port"
}

private class SyncReviewRequired : RuntimeException()

class SyncClient(private val g: Graph) {
    val state = MutableStateFlow(SyncState())
    val busy: StateFlow<Boolean> =
        state
            .map { it.busy }
            .distinctUntilChanged()
            .stateIn(g.scope, SharingStarted.Eagerly, false)
    val resolvingChoices: StateFlow<Boolean> =
        state
            .map { it.busy && it.stage.startsWith("Applying song choices") }
            .distinctUntilChanged()
            .stateIn(g.scope, SharingStarted.Eagerly, false)
    val resolutionSummary = MutableStateFlow(SyncResolutionSummary())
    @Volatile private var resolutionJob: Job? = null
    @Volatile private var activeSyncJob: Job? = null
    @Volatile var lastSyncCompletedAt: Long = 0L
        private set
    val connectedPeer = MutableStateFlow<String?>(null)
    private val acceptedChanges = mutableSetOf<Pair<String, String>>()
    private val pendingMediaSyncPeers = ConcurrentHashMap.newKeySet<String>()
    private val hashLocks = ConcurrentHashMap<String, Mutex>()
    val pendingLink = MutableStateFlow("")
    val peers = g.dao.observePeers().stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyList())
    val conflicts = g.dao.observeConflicts().stateIn(g.scope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun isSyncing(): Boolean = state.value.busy

    private fun hashLock(hash: String): Mutex = hashLocks.computeIfAbsent(hash) { Mutex() }

    private fun secretKey(): javax.crypto.SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey("sillyplayer-pairing", null) as? javax.crypto.SecretKey)
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply {
                    init(
                        KeyGenParameterSpec.Builder(
                                "sillyplayer-pairing",
                                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                            )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .build()
                    )
                }
                .generateKey()
    }

    private fun protect(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
            ":" +
            Base64.encodeToString(cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private val credentialCache = ConcurrentHashMap<String, String>()

    private fun reveal(value: String): String =
        // cache decrypted peer credentials in memory so chunked sync transfers dont hit AndroidKeyStore TEE on every HTTP request
        credentialCache.computeIfAbsent(value) { encoded ->
            val parts = encoded.split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }

    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    private fun client(fingerprint: String): OkHttpClient =
        clients.computeIfAbsent(fingerprint) { createClient(it) }

    private fun createClient(fingerprint: String): OkHttpClient {
        require(fingerprint.matches(Regex("[a-f0-9]{64}"))) { "Invalid certificate fingerprint" }
        val expected = fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trust =
            object : X509TrustManager {
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()

                override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) {}

                override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                    require(
                        chain.isNotEmpty() &&
                            MessageDigest.isEqual(
                                MessageDigest.getInstance("SHA-256").digest(chain[0].encoded),
                                expected,
                            )
                    ) {
                        "Desktop certificate changed; pair again"
                    }
                    chain[0].checkValidity()
                }
            }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val dispatcher =
            Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 12
            }
        return OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                .cipherSuites(
                    CipherSuite.TLS_AES_128_GCM_SHA256, CipherSuite.TLS_AES_256_GCM_SHA384,
                    CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                    CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                    CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                    CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
                ).build()))
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 35, TimeUnit.SECONDS))
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, session ->
                val certificate = session.peerCertificates.firstOrNull() as? X509Certificate
                certificate != null &&
                    MessageDigest.isEqual(
                        MessageDigest.getInstance("SHA-256").digest(certificate.encoded),
                        expected,
                    )
            }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    suspend fun pair(link: String): Peer = withContext(Dispatchers.IO) {
        val u = Uri.parse(link.trim())
        require(u.scheme == "sillyplayer" && u.host == "pair" && u.getQueryParameter("v") == "1") {
            "Paste a SillyPlayer pairing link"
        }
        val host = u.getQueryParameter("host") ?: error("Missing desktop address")
        val hostParts = host.split(':')
        val ipParts = hostParts.getOrNull(0)?.split('.').orEmpty()
        val hostPort = hostParts.getOrNull(1)?.toIntOrNull() ?: -1
        require(
            hostParts.size == 2 &&
                hostPort in 1..65535 &&
                ipParts.size == 4 &&
                ipParts.all { it.isNotBlank() && it.all(Char::isDigit) && it.toInt() in 0..255 }
        ) { "Invalid desktop address" }
        val fingerprint = u.getQueryParameter("fp") ?: error("Missing certificate fingerprint")
        require(fingerprint.matches(Regex("[a-f0-9]{64}"))) { "Invalid certificate fingerprint" }
        val token = u.getQueryParameter("token") ?: error("Missing pairing token")
        require(token.matches(Regex("[A-Za-z0-9_-]{16,512}"))) { "Invalid pairing token" }
        val job = currentCoroutineContext().job
        activeSyncJob = job
        state.value = SyncState(true, "Pairing desktop")
        try {
            val previous = g.dao.peers().firstOrNull { it.fingerprint == fingerprint }
            val body = buildJsonObject {
                if (g.prefs.deviceKey.isNotEmpty()) put("deviceKey", g.prefs.deviceKey)
                previous?.let { put("previousCredential", reveal(it.credential)) }
                put("deviceId", g.prefs.deviceId)
                put("name", Build.MANUFACTURER + " " + Build.MODEL)
                put("token", token)
            }
            // pairing tokens are single-use: never automatically replay a successful pair
            val response = syncResponse(client(fingerprint),
                Request.Builder().url("https://$host/sync/v1/pair")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build(),
            ) { syncJson(it) }
            // preserve a saved wifi host when re-pairing over adb loopback
            val savedHost =
                if (host.startsWith("127.0.0.1:") && previous != null && !previous.host.startsWith("127.0.0.1:"))
                    previous.host
                else host
            val peer =
                Peer(
                    response.getValue("deviceId").jsonPrimitive.content,
                    response.getValue("name").jsonPrimitive.content,
                    savedHost,
                    fingerprint,
                    protect(response.getValue("credential").jsonPrimitive.content),
                    allMedia = previous?.allMedia ?: false,
                    selected = previous?.selected ?: "[]",
                    cursor = previous?.cursor ?: 0L,
                )
            g.dao.putPeer(peer)
            // defer seeding until the user confirms either full-library or selective scope
            pendingLink.value = ""
            state.value = SyncState(message = "Paired with ${peer.name} · choose music to sync")
            peer
        } catch (e: CancellationException) {
            state.value = SyncState(message = "Pairing cancelled")
            throw e
        } catch (e: Exception) {
            state.value = SyncState(message = e.message ?: "Pairing failed")
            throw e
        } finally {
            if (activeSyncJob == job) activeSyncJob = null
        }
    }

    suspend fun fetchCatalog(peer: Peer): RemoteCatalog = withContext(Dispatchers.IO) {
        val stored = g.dao.peers().firstOrNull { it.id == peer.id } ?: peer
        val http = client(stored.fingerprint)
        var (current, _) = resolveActivePeer(stored, http, allowRediscover = true)
        val obj =
            try {
                syncResponse(http, request(current, "GET", "/catalog")) { syncJson(it) }
            } catch (e: java.io.IOException) {
                val rediscovered = refreshPeerHost(stored)
                if (rediscovered != null && rediscovered.host != current.host) {
                    current = rediscovered
                    syncResponse(http, request(current, "GET", "/catalog")) { syncJson(it) }
                } else {
                    throw e
                }
            }
        parseRemoteCatalog(obj)
    }

    private suspend fun seed(peer: Peer) {
        // precompute track and collection wire payloads outside the SQLite write transaction so art file I/O never holds the DB write lock
        val tracks = g.dao.tracks()
        val collections = g.dao.collections()
        val trackPayloads = HashMap<String, String>(tracks.size)
        for (t in tracks) {
            if (g.dao.replica(peer.id, "tracks", t.id) == null) {
                trackPayloads[t.id] = g.library.trackWire(t, rehashArt = t.artHash.isBlank()).toString()
            }
        }
        val collectionPayloads = HashMap<String, String>(collections.size)
        for (c in collections) {
            if (g.dao.replica(peer.id, "collections", c.id) == null) {
                collectionPayloads[c.id] = collectionWire(c, rehashArt = c.artHash.isBlank()).toString()
            }
        }
        g.db.withTransaction {
            g.dao.adoptUnpairedOutbox(peer.id)
            for ((id, payload) in trackPayloads) if (g.dao.replica(peer.id, "tracks", id) == null && g.dao.pending(peer.id, "tracks", id) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "tracks",
                        key = id,
                        base = 0,
                        payload = payload,
                    )
                )
            for (c in collections) if (g.dao.replica(peer.id, "collections", c.id) == null && g.dao.pending(peer.id, "collections", c.id) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "collections",
                        key = c.id,
                        base = 0,
                        payload = collectionPayloads[c.id] ?: collectionWire(c, rehashArt = false).toString(),
                    )
                )
            for (m in g.dao.members()) if (g.dao.replica(peer.id, "members", m.id) == null && g.dao.pending(peer.id, "members", m.id) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "members",
                        key = m.id,
                        base = 0,
                        payload = JsonCodec.encodeToJsonElement(m).toString(),
                    )
                )
            for (c in collections) if (g.dao.replica(peer.id, "orders", c.id) == null && g.dao.pending(peer.id, "orders", c.id) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "orders",
                        key = c.id,
                        base = 0,
                        payload =
                            buildJsonObject {
                                put("id", c.id)
                                put(
                                    "entries",
                                    JsonArray(g.dao.members(c.id).map { JsonPrimitive(it.id) }),
                                )
                            }.toString(),
                    )
                )
            for (l in g.dao.likes()) if (g.dao.replica(peer.id, "likes", l.track) == null && g.dao.pending(peer.id, "likes", l.track) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "likes",
                        key = l.track,
                        base = 0,
                        payload = JsonCodec.encodeToJsonElement(l).toString(),
                    )
                )
            for (ly in g.dao.allLyrics()) if (g.dao.replica(peer.id, "lyrics", ly.track) == null && g.dao.pending(peer.id, "lyrics", ly.track) == null)
                g.dao.putOutbox(
                    Outbox(
                        peer = peer.id,
                        entity = "lyrics",
                        key = ly.track,
                        base = 0,
                        payload = JsonCodec.encodeToJsonElement(ly).toString(),
                    )
                )
            for (c in g.dao.counters().filter { it.device == g.prefs.deviceId })
                if (g.dao.pending(peer.id, "counters", c.device + ":" + c.component) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "counters",
                            key = c.device + ":" + c.component,
                            base = 0,
                            payload = JsonCodec.encodeToJsonElement(c).toString(),
                        )
                    )
            for (p in g.dao.plays())
                if (g.dao.replica(peer.id, "plays", p.session) == null && g.dao.pending(peer.id, "plays", p.session) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "plays",
                            key = p.session,
                            base = 0,
                            payload = JsonCodec.encodeToJsonElement(p).toString(),
                        )
                    )
        }
    }

    private suspend fun seedSelected(peer: Peer, selection: Set<String>, pruneOutbox: Boolean = true) {
        val rawSelected = JsonArray(selection.map { JsonPrimitive(it) }).toString()
        val scope = parseSelectedScope(rawSelected)
        val localCollections = g.dao.collections().filter { it.id in scope.collectionIds }
        val localMembers = localCollections.flatMap { g.dao.members(it.id) }
        val trackIds = LinkedHashSet<String>(scope.trackIds)
        for (m in localMembers) trackIds += m.track
        val localTracks = g.dao.tracks().filter { it.id in trackIds && it.available }
        val trackPayloads = HashMap<String, String>(localTracks.size)
        for (t in localTracks) {
            if (g.dao.replica(peer.id, "tracks", t.id) == null) {
                trackPayloads[t.id] = g.library.trackWire(t, rehashArt = t.artHash.isBlank()).toString()
            }
        }
        val collectionPayloads = HashMap<String, String>(localCollections.size)
        for (c in localCollections) {
            if (g.dao.replica(peer.id, "collections", c.id) == null) {
                collectionPayloads[c.id] = collectionWire(c, rehashArt = c.artHash.isBlank()).toString()
            }
        }
        val allowedMemberIds = localMembers.map { it.id }.toSet()
        g.db.withTransaction {
            if (pruneOutbox) {
                // drop stale outbox rows outside the selected scope while keeping member tombstones and in-scope listening rows
                for (row in g.dao.outbox(peer.id)) {
                    val keep =
                        when (row.entity) {
                            "tracks", "likes", "lyrics" -> row.key in trackIds
                            "collections", "orders" -> row.key in scope.collectionIds
                            "members" -> row.key in allowedMemberIds || row.payload == null
                            "counters" -> {
                                val obj = row.payload?.let {
                                    runCatching { JsonCodec.parseToJsonElement(it) as? JsonObject }.getOrNull()
                                }
                                val component = obj?.get("component")?.jsonPrimitive?.contentOrNull
                                val track = obj?.get("track")?.jsonPrimitive?.contentOrNull
                                component == "" || (component == null && row.key.endsWith(":")) ||
                                    (track != null && track in trackIds) ||
                                    (track == null && row.key.substringAfter(':', "") in trackIds)
                            }
                            "plays" -> {
                                val obj = row.payload?.let {
                                    runCatching { JsonCodec.parseToJsonElement(it) as? JsonObject }.getOrNull()
                                }
                                val track = obj?.get("track")?.jsonPrimitive?.contentOrNull
                                track != null && track in trackIds
                            }
                            else -> false
                        }
                    if (!keep) g.dao.deleteOutbox(row.opId)
                }
            }
            for ((id, payload) in trackPayloads)
                if (g.dao.replica(peer.id, "tracks", id) == null && g.dao.pending(peer.id, "tracks", id) == null)
                    g.dao.putOutbox(Outbox(peer = peer.id, entity = "tracks", key = id, base = 0, payload = payload))
            for (c in localCollections)
                if (g.dao.replica(peer.id, "collections", c.id) == null && g.dao.pending(peer.id, "collections", c.id) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "collections",
                            key = c.id,
                            base = 0,
                            payload = collectionPayloads[c.id] ?: collectionWire(c, rehashArt = false).toString(),
                        )
                    )
            for (m in localMembers)
                if (g.dao.replica(peer.id, "members", m.id) == null && g.dao.pending(peer.id, "members", m.id) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "members",
                            key = m.id,
                            base = 0,
                            payload = JsonCodec.encodeToJsonElement(m).toString(),
                        )
                    )
            for (c in localCollections)
                if (g.dao.replica(peer.id, "orders", c.id) == null && g.dao.pending(peer.id, "orders", c.id) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "orders",
                            key = c.id,
                            base = 0,
                            payload =
                                buildJsonObject {
                                    put("id", c.id)
                                    put(
                                        "entries",
                                        JsonArray(g.dao.members(c.id).map { JsonPrimitive(it.id) }),
                                    )
                                }.toString(),
                        )
                    )
            for (l in g.dao.likes())
                if (l.track in trackIds && g.dao.replica(peer.id, "likes", l.track) == null && g.dao.pending(peer.id, "likes", l.track) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "likes",
                            key = l.track,
                            base = 0,
                            payload = JsonCodec.encodeToJsonElement(l).toString(),
                        )
                    )
            for (ly in g.dao.allLyrics())
                if (ly.track in trackIds && g.dao.replica(peer.id, "lyrics", ly.track) == null && g.dao.pending(peer.id, "lyrics", ly.track) == null)
                    g.dao.putOutbox(
                        Outbox(
                            peer = peer.id,
                            entity = "lyrics",
                            key = ly.track,
                            base = 0,
                            payload = JsonCodec.encodeToJsonElement(ly).toString(),
                        )
                    )
        }
    }

    private suspend fun collectionWire(c: dev.sillyplayer.data.Collection, rehashArt: Boolean = true): JsonObject {
        val hash =
            if (rehashArt && c.art.isNotBlank())
                runCatching { g.input(c.art).use { it.sha256() } }.getOrDefault(c.artHash)
            else c.artHash
        return buildJsonObject {
            put("id", c.id)
            put("name", c.name)
            put("kind", c.kind)
            put("artHash", hash)
        }
    }

    suspend fun scope(peer: Peer, all: Boolean, selection: Set<String>) = withContext(Dispatchers.IO) {
        val updated =
            (g.dao.peers().firstOrNull { it.id == peer.id } ?: error("Desktop is no longer paired"))
                .copy(
                    allMedia = all,
                    selected = JsonArray(selection.map { JsonPrimitive(it) }).toString(),
                )
        g.dao.putPeer(updated)
        if (all) seed(updated) else seedSelected(updated, selection, pruneOutbox = true)
    }

    fun start(peer: Peer) {
        check(!g.resetting.value) { "Library reset is in progress" }
        val request =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf("peer" to peer.id))
                .build()
        WorkManager.getInstance(g.context)
            .enqueueUniqueWork("sillyplayer-sync", ExistingWorkPolicy.KEEP, request)
    }

    fun cancel() {
        connectedPeer.value = null
        activeSyncJob?.cancel(CancellationException("Sync cancelled"))
        resolutionJob?.cancel(CancellationException("Song choices cancelled"))
        WorkManager.getInstance(g.context).cancelUniqueWork("sillyplayer-sync")
    }

    suspend fun unpair(peer: Peer) = withContext(Dispatchers.IO) {
        cancel()
        g.syncGate.withLock {
            if (connectedPeer.value == peer.id) connectedPeer.value = null
            pendingMediaSyncPeers.remove(peer.id)
            credentialCache.remove(peer.credential)
            peerCaps.remove(peer.id)
            g.db.withTransaction {
                g.dao.deletePeer(peer.id)
                g.dao.clearPeerOutbox(peer.id)
                g.dao.clearPeerReplicas(peer.id)
                g.dao.clearPeerConflicts(peer.id)
            }
            val remainingPeers = g.dao.peers()
            if (remainingPeers.none { it.fingerprint == peer.fingerprint }) {
                clients.remove(peer.fingerprint)?.let { client ->
                    client.connectionPool.evictAll()
                }
            }
        }
    }

    private suspend fun discoverDesktop(peer: Peer, timeoutMs: Long = 1600): String? =
        withContext(Dispatchers.IO) {
            val probe = DiscoveryProbe(reveal(peer.credential))
            runCatching {
                java.net.DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 350
                    val targets = LinkedHashSet<java.net.InetAddress>()
                    runCatching { targets += java.net.InetAddress.getByName("255.255.255.255") }
                    runCatching {
                        val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
                        while (ifaces != null && ifaces.hasMoreElements()) {
                            val iface = ifaces.nextElement()
                            if (!iface.isUp || iface.isLoopback) continue
                            for (addr in iface.interfaceAddresses) {
                                addr.broadcast?.let { targets += it }
                            }
                        }
                    }
                    for (addr in targets) {
                        runCatching {
                            socket.send(
                                java.net.DatagramPacket(probe.packet, probe.packet.size, addr, SYNC_DISCOVERY_PORT)
                            )
                        }
                    }
                    val deadline = System.currentTimeMillis() + timeoutMs
                    val buf = ByteArray(2048)
                    while (System.currentTimeMillis() < deadline) {
                        currentCoroutineContext().ensureActive()
                        val packet = java.net.DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(packet)
                            if (packet.address !is java.net.Inet4Address) continue
                            val port = probe.replyPort(packet.data.copyOfRange(0, packet.length)) ?: continue
                            return@withContext "${packet.address.hostAddress}:$port"
                        } catch (_: java.net.SocketTimeoutException) {
                            currentCoroutineContext().ensureActive()
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            null
        }

    suspend fun refreshPeerHost(peer: Peer): Peer? {
        val host = discoverDesktop(peer) ?: return null
        val probeTarget = peer.copy(host = host)
        val caps = probeCaps(probeTarget, client(peer.fingerprint), 3000L) ?: return null
        return g.db.withTransaction {
            val current = g.dao.peers().firstOrNull { it.id == peer.id } ?: return@withTransaction null
            peerCaps[current.id] = caps
            if (host == current.host) current
            else current.copy(host = host).also { g.dao.putPeer(it) }
        }
    }

    suspend fun rediscover(peer: Peer): String {
        val updated = refreshPeerHost(peer)
        if (updated != null) {
            return if (updated.host != peer.host)
                "Updated ${updated.name} address to ${updated.host}"
            else "${updated.name} is reachable at ${updated.host}"
        }
        val usbHost = usbLoopbackHost(peer.host)
        if (probeCaps(peer.copy(host = usbHost), client(peer.fingerprint), 600L) != null) {
            return "${peer.name} is reachable over USB cable"
        }
        return "Can’t find ${peer.name}. Check that both devices use the same Wi-Fi and turn on Wi-Fi discovery on your computer, or plug in a USB cable."
    }

    // always try adb-reverse loopback first across every sync operation so USB beats flaky wifi without overwriting saved wifi host
    private suspend fun resolveActivePeer(
        peer: Peer,
        http: OkHttpClient,
        allowRediscover: Boolean = false,
    ): Pair<Peer, String> {
        val usbHost = usbLoopbackHost(peer.host)
        val alreadyUsb = peer.host == usbHost
        val usbCaps = probeCaps(peer.copy(host = usbHost), http, if (alreadyUsb) 1200L else 500L)
        if (usbCaps != null) {
            peerCaps[peer.id] = usbCaps
            return peer.copy(host = usbHost) to "USB"
        }
        if (!alreadyUsb) {
            val lanCaps = probeCaps(peer, http, 2000L)
            if (lanCaps != null) {
                peerCaps[peer.id] = lanCaps
                return peer to ""
            }
        }
        if (allowRediscover) {
            val rediscovered = refreshPeerHost(peer)
            if (rediscovered != null) return rediscovered to ""
        }
        return peer to (if (alreadyUsb) "USB" else "")
    }

    private val peerCaps = ConcurrentHashMap<String, Set<String>>()
    private fun parseCaps(raw: String?) = raw.orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    private suspend fun probeCaps(peer: Peer, http: OkHttpClient, connectTimeoutMs: Long): Set<String>? = withContext(Dispatchers.IO) {
        val ioTimeoutMs = connectTimeoutMs.coerceAtLeast(1500L)
        val probe = http.newBuilder().connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(ioTimeoutMs, TimeUnit.MILLISECONDS).writeTimeout(ioTimeoutMs, TimeUnit.MILLISECONDS).build()
        runCatching {
            syncResponse(probe, request(peer, "GET", "/ping")) { resp ->
                when {
                    resp.isSuccessful -> {
                        val caps = parseCaps(resp.header("X-Sync-Caps")).toMutableSet()
                        runCatching {
                            JsonCodec.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["caps"]?.jsonArray?.forEach {
                                it.jsonPrimitive.contentOrNull?.lowercase()?.let { c -> caps += c }
                            }
                        }
                        caps
                    }
                    resp.code == 404 -> emptySet() // older v1.3 desktop without /ping is still reachable
                    else -> null
                }
            }
        }.getOrNull()
    }

    private fun request(peer: Peer, method: String, path: String, data: JsonElement? = null): Request {
        val builder = Request.Builder().url("https://${peer.host}/sync/v1$path")
            .header("Authorization", "Bearer " + reveal(peer.credential))
        val body = if (method == "POST" || method == "PUT") {
            val raw = (data ?: buildJsonObject {}).toString().toByteArray(Charsets.UTF_8)
            val gz = if (raw.size >= 1024 && "gzip" in peerCaps[peer.id].orEmpty()) gzipBytes(raw).takeIf { it.size < raw.size } else null
            if (gz != null) builder.header("Content-Encoding", "gzip")
            (gz ?: raw).toRequestBody("application/json".toMediaType())
        } else null
        return builder.method(method, body).build()
    }

    private suspend fun exchange(
        peer: Peer,
        client: OkHttpClient,
        method: String,
        path: String,
        data: JsonElement? = null,
    ): JsonObject {
        val preparationStarted = System.nanoTime()
        var preparationAttempt = 0
        while (true) {
            var busyDetail: String? = null
            val result = retrySyncNetwork(onRetry = { retry ->
                state.value = state.value.copy(stage = "Connection interrupted · retry $retry/10")
            }) {
                syncResponse(client, request(peer, method, path, data)) { response ->
                    parseCaps(response.header("X-Sync-Caps")).takeIf { it.isNotEmpty() }?.let { peerCaps[peer.id] = it }
                    if (response.code == 503) {
                        val txt = response.body?.string().orEmpty()
                        busyDetail =
                            runCatching {
                                JsonCodec.parseToJsonElement(txt).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                            }.getOrNull()
                        null
                    } else syncJson(response)
                }
            }
            if (result != null) return result
            check(System.nanoTime() - preparationStarted < TimeUnit.MINUTES.toNanos(30)) {
                "Desktop library preparation timed out; tap Sync to continue"
            }
            state.value = state.value.copy(stage = busyDetail?.ifBlank { null } ?: "Preparing desktop library")
            delay(minOf(15_000L, 1_000L shl minOf(preparationAttempt++, 4)))
        }
    }

    suspend fun synchronize(id: String) = withContext(Dispatchers.IO) {
        g.syncGate.withLock { synchronizeUnlocked(id) }
    }

    private suspend fun synchronizeUnlocked(id: String) {
        g.prefs.loaded.await()
        g.library.ready.await()
        check(!g.resetting.value) { "Library reset is in progress" }
        var peer = g.dao.peers().firstOrNull { it.id == id } ?: error("Desktop is no longer paired")
        val http = client(peer.fingerprint)
        val job = currentCoroutineContext().job
        activeSyncJob = job
        state.value = SyncState(true, "Connecting to ${peer.name}…")
        var transportTag = ""
        try {
            val (resolvedPeer, resolvedTag) = resolveActivePeer(peer, http, allowRediscover = false)
            peer = resolvedPeer
            transportTag = resolvedTag
            if (transportTag == "USB") {
                state.value = state.value.copy(stage = "Connected to ${peer.name} via USB")
            }
            var sessionHost = peer.host
            var cursor = peer.cursor
            try {
                fetchConflicts(peer, http)
            } catch (e: java.io.IOException) {
                state.value = state.value.copy(stage = "Searching for ${peer.name} on Wi-Fi…")
                val rediscovered = refreshPeerHost(peer)
                if (rediscovered != null && rediscovered.host != peer.host) {
                    peer = rediscovered
                    sessionHost = peer.host
                    transportTag = ""
                    state.value = state.value.copy(stage = "Found ${peer.name} at ${peer.host}")
                    fetchConflicts(peer, http)
                } else {
                    throw e
                }
            }
            connectedPeer.value = peer.id
            val selective = !peer.allMedia
            var usedScopedPull = false
            if (selective) {
                val scope = parseSelectedScope(peer.selected)
                // ensure local phone items in the selection are seeded into outbox without wiping pending tombstones or history
                seedSelected(peer, scope.trackIds.map { "track:$it" }.toSet() + scope.collectionIds.map { "collection:$it" }, pruneOutbox = false)
                usedScopedPull = scopedReceiveChanges(peer, http, scope, reportProgress = true)
                if (!usedScopedPull) {
                    cursor = receiveChanges(peer, http, cursor, reportProgress = true)
                }
            } else {
                // receive desktop changes before sending phone edits so stale phone edits never overwrite desktop deletions
                cursor = receiveChanges(peer, http, cursor, reportProgress = true)
            }

            // push local changes (only selected scope in selective mode)
            val totalOutbox = g.dao.syncPendingCount(peer.id)
            var sentOutbox = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val rawPending = g.dao.syncBatch(peer.id)
                val batch = nextSyncBatch(rawPending, scoped = selective && usedScopedPull)
                val pending = batch.entries
                if (pending.isEmpty()) break
                val totalToSend = maxOf(totalOutbox, sentOutbox + pending.size)
                state.value = state.value.copy(
                    stage = "Sending library changes ($sentOutbox/$totalToSend)",
                    progress = if (totalToSend > 0) (sentOutbox.toFloat() / totalToSend).coerceIn(0f, 1f) else -1f,
                )
                val response = exchange(peer, http, "POST", "/changes", batch.body)
                val results = response["results"] as? JsonArray
                    ?: error("Desktop returned no sync results; pending changes are kept")
                val hasError = results.any { it.jsonObject["status"]?.jsonPrimitive?.contentOrNull == "error" }
                val aliases = response["aliases"]?.jsonArray ?: JsonArray(emptyList())
                val alreadyRemapped = mutableSetOf<Triple<String, String, String>>()
                for (v in aliases) {
                    val a = v.jsonObject
                    val triple = Triple(
                        a.getValue("entity").jsonPrimitive.content,
                        a.getValue("remote").jsonPrimitive.content,
                        a.getValue("canonical").jsonPrimitive.content,
                    )
                    if (alreadyRemapped.add(triple)) {
                        remap(triple.first, triple.second, triple.third, peerId = peer.id, cleanupOutbox = !hasError)
                    }
                }
                // refresh peer in case remap updated its selection while keeping the active USB sessionHost intact
                peer = (g.dao.peers().firstOrNull { it.id == peer.id } ?: error("Desktop is no longer paired")).copy(host = sessionHost)
                val pendingById = pending.associateBy { it.opId }
                require(results.isNotEmpty()) { "Desktop acknowledged no changes; pending changes are kept" }
                val acknowledged = mutableSetOf<String>()
                val updates = mutableMapOf<String, Track>()
                val removals = mutableSetOf<String>()
                val remapsAfter = mutableListOf<Triple<String, String, String>>()
                g.db.withTransaction {
                    for (v in results) {
                        val r = v.jsonObject
                        val op = r.getValue("opId").jsonPrimitive.content
                        require(acknowledged.add(op)) { "Desktop acknowledged the same change twice" }
                        val sent = pendingById[op] ?: error("Desktop acknowledged an unknown change")
                        val canonical = r["key"]?.jsonPrimitive?.content
                        if (canonical != null && canonical != sent.key && sent.entity in listOf("tracks", "collections")) {
                            val triple = Triple(sent.entity, sent.key, canonical)
                            if (triple !in alreadyRemapped) remapsAfter += triple
                        }
                        when (r.getValue("status").jsonPrimitive.content) {
                            "error" ->
                                error(r["error"]?.jsonPrimitive?.content ?: "A sync change failed")
                            "conflict" -> {
                                g.dao.putConflict(
                                    SyncConflict(
                                        r.getValue("conflict").jsonPrimitive.content,
                                        r.getValue("entity").jsonPrimitive.content,
                                        r.getValue("key").jsonPrimitive.content,
                                        r["local"]?.toString(),
                                        r["remote"]?.toString(),
                                        r.getValue("revision").jsonPrimitive.long,
                                        r["fields"]?.toString() ?: "[]",
                                        peer.id,
                                    )
                                )
                                g.dao.deleteOutbox(op)
                            }
                            "applied" -> {
                                apply(
                                    peer,
                                    r.getValue("entity").jsonPrimitive.content,
                                    r.getValue("key").jsonPrimitive.content,
                                    r["payload"],
                                    r.getValue("revision").jsonPrimitive.long,
                                    reviewDesktop = false,
                                    updates = updates,
                                    removals = removals,
                                )
                                g.dao.deleteOutbox(op)
                            }
                            else -> error("Desktop returned an unknown sync outcome; pending changes are kept")
                        }
                    }
                }
                for ((entity, remoteKey, canonKey) in remapsAfter) {
                    if (alreadyRemapped.add(Triple(entity, remoteKey, canonKey))) {
                        remap(entity, remoteKey, canonKey, peerId = peer.id, cleanupOutbox = true)
                    }
                }
                if (remapsAfter.isNotEmpty()) {
                    peer = (g.dao.peers().firstOrNull { it.id == peer.id } ?: error("Desktop is no longer paired")).copy(host = sessionHost)
                }
                publishTrackChanges(updates, removals)
                sentOutbox += pending.size
                val denom = maxOf(totalOutbox, sentOutbox)
                state.value = state.value.copy(
                    stage = "Sending library changes ($sentOutbox/$denom)",
                    progress = if (denom > 0) (sentOutbox.toFloat() / denom).coerceIn(0f, 1f) else 1f,
                )
            }

            fetchConflicts(peer, http)
            if (!usedScopedPull) {
                cursor = receiveChanges(peer, http, cursor, reportProgress = true)
            }
            val blockedTracks = g.dao.conflictsForPeer(peer.id).filter { it.entity == "tracks" }.map { it.key }.toSet()
            val scope = parseSelectedScope(peer.selected)
            val tracks = selectedSyncTracks(peer, g.dao.tracks(), g.dao.members()).filter { it.id !in blockedTracks }
            val selectedCollections =
                g.dao.collections().filter {
                    it.artHash.isNotBlank() && (peer.allMedia || it.id in scope.collectionIds)
                }
            state.value = state.value.copy(stage = "Checking synced media…", progress = 0f)
            val hashRegex = Regex("[a-f0-9]{64}")
            val candidateHashes = LinkedHashSet<String>(tracks.size * 2 + selectedCollections.size)
            for (t in tracks) {
                if (t.hash.matches(hashRegex)) candidateHashes += t.hash
                if (t.artHash.matches(hashRegex)) candidateHashes += t.artHash
            }
            for (c in selectedCollections) {
                if (c.artHash.matches(hashRegex)) candidateHashes += c.artHash
            }
            val missingOnDesktop = checkMissingBlobs(peer, http, candidateHashes)
            val downloaded = AtomicInteger(0)
            val uploaded = AtomicInteger(0)
            val missingAudio = AtomicInteger(0)
            val missingSamples = java.util.Collections.synchronizedList(mutableListOf<String>())
            val failures = AtomicInteger(0)
            val failureSamples = java.util.Collections.synchronizedList(mutableListOf<String>())
            fun recordFailure(message: String) {
                failures.incrementAndGet()
                synchronized(failureSamples) {
                    if (failureSamples.size < 3) failureSamples += message.take(500)
                }
            }
            val bytes = AtomicLong(0L)
            val completed = AtomicInteger(0)
            val totalMedia = tracks.size + selectedCollections.size
            val pacer = SyncTransferPacer(preferFastStart = transportTag == "USB")
            val transferGate = AdaptiveTransferGate(pacer)
            val streamBlobs = "stream" in (peerCaps[peer.id].orEmpty())
            val activeFractions = ConcurrentHashMap<String, Float>()
            val lastProgressPost = AtomicLong(0L)
            fun publishMediaProgress(label: String, force: Boolean = false) {
                val now = System.currentTimeMillis()
                val prev = lastProgressPost.get()
                if (!force && now - prev < 250L) return
                if (!force && !lastProgressPost.compareAndSet(prev, now)) return
                if (force) lastProgressPost.set(now)
                val inFlight = activeFractions.values.sum()
                val frac = if (totalMedia > 0) ((completed.get() + inFlight) / totalMedia).coerceIn(0f, 1f) else 1f
                val speed = pacer.speedLabel()
                val prefix = if (transportTag.isNotEmpty()) "$transportTag · " else ""
                val suffix = if (speed.isNotEmpty()) " · $speed" else ""
                state.value = state.value.copy(stage = "$prefix$label$suffix", progress = frac, transferred = bytes.get())
            }
            if (totalMedia > 0) publishMediaProgress("Syncing audio 0/$totalMedia", force = true)

            val uploadedHashes = ConcurrentHashMap.newKeySet<String>()
            val artSyncDir = File(g.context.filesDir, "art/sync").also { it.mkdirs() }
            val matchedMusicRoot =
                g.prefs.state.value.musicDir.takeIf { it.isNotBlank() }?.let { dir ->
                    g.dao.roots().firstOrNull { it.uri == dir }?.id.orEmpty()
                }.orEmpty()

            // batch Room track writes every 10 songs or 1.5s so scrolling MusicScreen stays silky smooth
            val pendingTrackWrites = java.util.Collections.synchronizedMap(LinkedHashMap<String, Track>())
            val lastBatchFlush = AtomicLong(SystemClock.elapsedRealtime())
            val flushMutex = Mutex()
            suspend fun flushTrackWrites(force: Boolean = false) {
                val count = pendingTrackWrites.size
                if (count == 0) return
                val now = SystemClock.elapsedRealtime()
                if (!force && count < 10 && now - lastBatchFlush.get() < 1500L) return
                flushMutex.withLock {
                    val snapshot =
                        synchronized(pendingTrackWrites) {
                            if (pendingTrackWrites.isEmpty()) return@withLock
                            val copy = pendingTrackWrites.values.toList()
                            pendingTrackWrites.clear()
                            copy
                        }
                    lastBatchFlush.set(SystemClock.elapsedRealtime())
                    g.db.withTransaction {
                        for (track in snapshot) g.dao.putTrack(track)
                    }
                    withContext(Dispatchers.Main) {
                        g.engine.value?.updateTracks(snapshot)
                    }
                }
            }

            try {
                coroutineScope {
                    tracks.map { t ->
                        async(Dispatchers.IO) {
                            transferGate.withPermit {
                                currentCoroutineContext().ensureActive()
                                val needsAudioUpload =
                                    t.hash.matches(hashRegex) &&
                                        (missingOnDesktop == null || t.hash in missingOnDesktop)
                                val needsAudioDownload = t.hash.matches(hashRegex) && (!t.available || t.uri.isBlank())
                                val needsAudioCheck = needsAudioUpload || needsAudioDownload
                                val artFileCached =
                                    t.artHash.matches(hashRegex) && File(artSyncDir, "${t.artHash}.img").let { it.isFile && it.length() > 0L }
                                val needsArtUpload =
                                    t.artHash.matches(hashRegex) &&
                                        (missingOnDesktop == null || t.artHash in missingOnDesktop)
                                val needsArtDownload = t.artHash.matches(hashRegex) && t.art.isBlank()
                                val needsArtCheck = needsArtUpload || needsArtDownload
                                var updatedTrack: Track? = null
                                try {
                                    if (needsAudioCheck) {
                                        val readable =
                                            t.uri.isNotBlank() &&
                                                runCatching { g.input(t.uri).use { it.read() >= 0 } }
                                                    .getOrDefault(false)
                                        val verifiedLocal =
                                            readable &&
                                                (t.available ||
                                                    runCatching { g.input(t.uri).use { it.sha256() } == t.hash }
                                                        .getOrDefault(false))
                                        if (verifiedLocal) {
                                            if (!t.available) {
                                                updatedTrack = (g.dao.track(t.id) ?: t).copy(available = true)
                                            }
                                            if (needsAudioUpload && uploadedHashes.add(t.hash)) {
                                                val skipHead = missingOnDesktop != null && t.hash in missingOnDesktop
                                                val sentBytes =
                                                    hashLock(t.hash).withLock {
                                                        upload(peer, http, t.hash, t.uri, t.size, skipHeadCheck = skipHead, pacer = pacer) { done, total ->
                                                            if (total > 0) {
                                                                activeFractions[t.id] = (done.toFloat() / total).coerceIn(0f, 1f)
                                                                publishMediaProgress("Uploading ${t.title} · ${done / 1024} / ${total / 1024} KiB")
                                                            }
                                                        }
                                                    }
                                                if (sentBytes > 0L) {
                                                    uploaded.incrementAndGet()
                                                    bytes.addAndGet(sentBytes)
                                                }
                                            }
                                        } else {
                                            val downloadedInfo =
                                                hashLock(t.hash).withLock {
                                                    val file =
                                                        download(peer, http, t.hash, streamFull = streamBlobs, pacer = pacer) { done, total ->
                                                            if (total > 0) {
                                                                activeFractions[t.id] = (done.toFloat() / total).coerceIn(0f, 1f)
                                                                publishMediaProgress("Downloading ${t.title} · ${done / 1024} / ${total / 1024} KiB")
                                                            }
                                                        }
                                                    val wire =
                                                        g.dao.replica(peer.id, "tracks", t.id)?.payload?.let {
                                                            JsonCodec.parseToJsonElement(it).jsonObject
                                                        }
                                                    val filename =
                                                        wire?.get("fileName")?.jsonPrimitive?.content
                                                            ?: safeName(t.title) + ".mp3"
                                                    val sizeBytes = file.length()
                                                    val publishedUri =
                                                        g.fileGate.withLock {
                                                            if (readable) {
                                                                g.library.replaceContentUnlocked(t.uri, file)
                                                                t.uri
                                                            } else {
                                                                g.library.publish(
                                                                    file,
                                                                    filename,
                                                                    syncAudioMime(filename),
                                                                    expectedHash = t.hash,
                                                                )
                                                            }
                                                        }
                                                    file.delete()
                                                    publishedUri to sizeBytes
                                                }
                                            val meta = g.library.documentMeta(downloadedInfo.first)
                                            val baseTrack = updatedTrack ?: g.dao.track(t.id) ?: t
                                            updatedTrack =
                                                baseTrack.copy(
                                                    uri = downloadedInfo.first,
                                                    root = baseTrack.root.ifBlank { matchedMusicRoot },
                                                    available = true,
                                                    deleted = false,
                                                    managed = true,
                                                    size = if (meta.size > 0L) meta.size else downloadedInfo.second,
                                                    modified = meta.modified,
                                                    fileName = meta.name.ifBlank { baseTrack.fileName },
                                                )
                                            downloaded.incrementAndGet()
                                            bytes.addAndGet(downloadedInfo.second)
                                        }
                                    } else if (!t.hash.matches(hashRegex) && (!t.available || t.uri.isBlank())) {
                                        missingAudio.incrementAndGet()
                                        synchronized(missingSamples) {
                                            if (missingSamples.size < 3) missingSamples += t.title
                                        }
                                    }

                                    if (needsArtCheck) {
                                        val cachedTarget = File(artSyncDir, "${t.artHash}.img")
                                        val localArt =
                                            when {
                                                t.art.isNotBlank() &&
                                                    runCatching { g.input(t.art).use { it.read() >= 0 } }.getOrDefault(false) -> t.art
                                                artFileCached -> cachedTarget.toURI().toString()
                                                else -> null
                                            }
                                        if (localArt != null) {
                                            if (t.art.isBlank()) {
                                                updatedTrack = (updatedTrack ?: g.dao.track(t.id) ?: t).copy(art = localArt)
                                            }
                                            if (needsArtUpload && uploadedHashes.add(t.artHash)) {
                                                val skipHead = missingOnDesktop != null && t.artHash in missingOnDesktop
                                                val sentBytes =
                                                    hashLock(t.artHash).withLock {
                                                        upload(peer, http, t.artHash, localArt, skipHeadCheck = skipHead, pacer = pacer)
                                                    }
                                                bytes.addAndGet(sentBytes)
                                            }
                                        } else {
                                            val target =
                                                hashLock(t.artHash).withLock {
                                                    if (cachedTarget.isFile && cachedTarget.length() > 0L) {
                                                        cachedTarget
                                                    } else {
                                                        val file = download(peer, http, t.artHash, streamFull = streamBlobs, pacer = pacer)
                                                        val published = publishSyncBlob(file, artSyncDir, t.artHash, "img", alreadyVerified = true)
                                                        bytes.addAndGet(published.length())
                                                        if (file.exists()) file.delete()
                                                        published
                                                    }
                                                }
                                            updatedTrack =
                                                (updatedTrack ?: g.dao.track(t.id) ?: t).copy(art = target.toURI().toString())
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: SyncPausedException) {
                                    throw e
                                } catch (e: Exception) {
                                    recordFailure("${t.title}: ${e.message ?: "Media transfer failed"}")
                                } finally {
                                    if (updatedTrack != null) {
                                        pendingTrackWrites[updatedTrack.id] = updatedTrack
                                    }
                                    activeFractions.remove(t.id)
                                }
                                if (updatedTrack != null) {
                                    flushTrackWrites(force = false)
                                }
                                val doneCount = completed.incrementAndGet()
                                if (needsAudioCheck || needsArtCheck || doneCount == 1 || doneCount % 15 == 0 || doneCount == totalMedia) {
                                    publishMediaProgress("Syncing audio $doneCount/$totalMedia: ${t.title}", force = doneCount == totalMedia)
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                withContext(NonCancellable) { flushTrackWrites(force = true) }
            }

            val pendingCollectionWrites = ConcurrentHashMap<String, Pair<String, String>>()
            try {
                coroutineScope {
                    selectedCollections.map { c ->
                        async(Dispatchers.IO) {
                            transferGate.withPermit {
                                try {
                                    val cachedTarget = File(artSyncDir, "${c.artHash}.img")
                                    val localArt =
                                        when {
                                            c.art.isNotBlank() &&
                                                runCatching { g.input(c.art).use { it.read() >= 0 } }.getOrDefault(false) -> c.art
                                            cachedTarget.isFile && cachedTarget.length() > 0L -> cachedTarget.toURI().toString()
                                            else -> null
                                        }
                                    if (localArt != null) {
                                        if (localArt != c.art) pendingCollectionWrites[c.id] = c.artHash to localArt
                                        if ((missingOnDesktop == null || c.artHash in missingOnDesktop) && uploadedHashes.add(c.artHash)) {
                                            val skipHead = missingOnDesktop != null && c.artHash in missingOnDesktop
                                            hashLock(c.artHash).withLock {
                                                upload(peer, http, c.artHash, localArt, skipHeadCheck = skipHead, pacer = pacer)
                                            }
                                        }
                                    } else {
                                        val target =
                                            hashLock(c.artHash).withLock {
                                                if (cachedTarget.isFile && cachedTarget.length() > 0L) cachedTarget
                                                else {
                                                    val file = download(peer, http, c.artHash, streamFull = streamBlobs, pacer = pacer)
                                                    val published = publishSyncBlob(file, artSyncDir, c.artHash, "img", alreadyVerified = true)
                                                    if (file.exists()) file.delete()
                                                    published
                                                }
                                            }
                                        val targetUri = target.toURI().toString()
                                        if (targetUri != c.art) pendingCollectionWrites[c.id] = c.artHash to targetUri
                                    }
                                    val doneCount = completed.incrementAndGet()
                                    publishMediaProgress("Syncing artwork $doneCount/$totalMedia: ${c.name}", force = doneCount == totalMedia)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: SyncPausedException) {
                                    throw e
                                } catch (e: Exception) {
                                    completed.incrementAndGet()
                                    recordFailure("${c.name} artwork: ${e.message}")
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                withContext(NonCancellable) {
                    if (pendingCollectionWrites.isNotEmpty()) {
                        g.db.withTransaction {
                            for ((id, entry) in pendingCollectionWrites) {
                                val (expectedArtHash, art) = entry
                                val current = g.dao.collection(id) ?: continue
                                if (current.artHash == expectedArtHash && art != current.art) {
                                    g.dao.putCollection(current.copy(art = art))
                                }
                            }
                        }
                    }
                }
            }
            if (missingAudio.get() > 0)
                recordFailure("${missingAudio.get()} songs have no transferable desktop audio: ${missingSamples.joinToString()}")
            // always sync EQ presets and notify desktop that this sync pass finished, even if one file needs retry
            runCatching { syncEqPresets(peer, http) }
            runCatching {
                exchange(peer, http, "POST", "/ack", buildJsonObject {
                    put("cursor", if (usedScopedPull) 0L else cursor)
                })
            }
            if (!usedScopedPull) {
                g.dao.peers().firstOrNull { it.id == peer.id }?.let {
                    g.dao.putPeer(it.copy(cursor = cursor))
                }
            }
            require(failures.get() == 0) {
                "${failures.get()} media transfers need retry. ${failureSamples.joinToString("; ")}"
            }
            pendingMediaSyncPeers.remove(peer.id)
            connectedPeer.value = peer.id
            val reviews = g.dao.conflictsForPeer(peer.id).size
            val dl = downloaded.get()
            val ul = uploaded.get()
            val parts = mutableListOf("Sync complete")
            if (transportTag.isNotEmpty()) parts += transportTag
            if (dl > 0) parts += "$dl downloaded"
            if (ul > 0) parts += "$ul uploaded"
            if (dl == 0 && ul == 0) parts += "up to date"
            parts += "${tracks.size} in scope"
            if (reviews > 0) parts += "$reviews changes need your choice"
            state.value =
                SyncState(
                    false,
                    "Completed",
                    1f,
                    parts.joinToString(" · "),
                    bytes.get(),
                )
        } catch (e: CancellationException) {
            connectedPeer.value = null
            state.value = SyncState(message = "Sync interrupted; tap Sync to continue")
            throw e
        } catch (e: Exception) {
            connectedPeer.value = null
            state.value = SyncState(
                message = e.message ?: "Sync failed",
                stage = if (e is SyncPausedException) "Paused" else "Failed",
            )
            throw e
        } finally {
            lastSyncCompletedAt = SystemClock.elapsedRealtime()
            if (activeSyncJob == job) activeSyncJob = null
        }
    }

    private suspend fun scopedReceiveChanges(
        peer: Peer,
        http: OkHttpClient,
        scope: SyncScopeSelection,
        reportProgress: Boolean = false,
    ): Boolean {
        if (scope.trackIds.isEmpty() && scope.collectionIds.isEmpty()) return true
        val body = buildJsonObject {
            put("trackIds", JsonArray(scope.trackIds.map { JsonPrimitive(it) }))
            put("collectionIds", JsonArray(scope.collectionIds.map { JsonPrimitive(it) }))
            put("includeLikes", true)
        }
        val response =
            try {
                exchange(peer, http, "POST", "/scoped-pull", body)
            } catch (e: SyncHttpException) {
                if (e.status == 404 || e.status == 405) return false
                throw e
            }
        val pageChanges = response["changes"]?.jsonArray ?: JsonArray(emptyList())
        val updates = mutableMapOf<String, Track>()
        val removals = mutableSetOf<String>()
        val returnedCollections = mutableSetOf<String>()
        val returnedMembersByCollection = mutableMapOf<String, MutableSet<String>>()
        val newlyCreatedTracks = mutableSetOf<String>()
        try {
            var received = 0
            val total = pageChanges.size
            for (chunk in pageChanges.chunked(50)) {
                currentCoroutineContext().ensureActive()
                val canBatch = chunk.none { value ->
                    val row = value.jsonObject
                    val key = row.getValue("key").jsonPrimitive.content
                    row.getValue("entity").jsonPrimitive.content == "tracks" &&
                        ("tracks" to key) !in acceptedChanges &&
                        key !in newlyCreatedTracks &&
                        g.dao.track(key) != null
                }
                val chunkUpdates = mutableMapOf<String, Track>()
                val chunkRemovals = mutableSetOf<String>()
                suspend fun applyChunk(batched: Boolean) {
                    for (value in chunk) {
                        val row = value.jsonObject
                        val entity = row.getValue("entity").jsonPrimitive.content
                        val key = row.getValue("key").jsonPrimitive.content
                        val payload = row["payload"]
                        if (entity == "tracks" && key !in newlyCreatedTracks && g.dao.track(key) == null) {
                            newlyCreatedTracks += key
                        }
                        if (entity == "collections" && payload != null && payload != JsonNull) {
                            returnedCollections += key
                        } else if (entity == "members" && payload is JsonObject) {
                            val col = payload["collection"]?.jsonPrimitive?.contentOrNull
                            if (!col.isNullOrBlank()) {
                                returnedMembersByCollection.getOrPut(col) { mutableSetOf() }.add(key)
                            }
                        }
                        val shouldReview =
                            (entity to key) !in acceptedChanges &&
                                !(entity == "tracks" && key in newlyCreatedTracks)
                        apply(
                            peer,
                            entity,
                            key,
                            payload,
                            row.getValue("revision").jsonPrimitive.long,
                            reviewDesktop = shouldReview,
                            updates = if (batched) chunkUpdates else updates,
                            removals = if (batched) chunkRemovals else removals,
                            deferReview = batched,
                        )
                    }
                }
                if (canBatch) {
                    try {
                        g.db.withTransaction { applyChunk(true) }
                    } catch (_: SyncReviewRequired) {
                        applyChunk(false)
                        continue
                    }
                    updates.putAll(chunkUpdates)
                    for (key in chunkUpdates.keys) removals.remove(key)
                    for (key in chunkRemovals) { updates.remove(key); removals += key }
                } else {
                    applyChunk(false)
                }
                received += chunk.size
                if (reportProgress && total > 0) {
                    state.value = state.value.copy(
                        stage = "Receiving selected items ($received/$total)",
                        progress = (received.toFloat() / total).coerceIn(0f, 1f),
                    )
                }
            }
            // reconcile members removed from selected desktop playlists
            if (returnedCollections.isNotEmpty()) {
                g.db.withTransaction {
                    for (colId in returnedCollections) {
                        val keep = returnedMembersByCollection[colId].orEmpty()
                        for (m in g.dao.members(colId)) {
                            if (m.id in keep) continue
                            if (g.dao.pending(peer.id, "members", m.id) != null) continue
                            if (g.dao.replica(peer.id, "members", m.id) != null) {
                                g.dao.deleteMember(m.id)
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { publishTrackChanges(updates, removals) }
        }
        acceptedChanges.clear()
        return true
    }

    private suspend fun apply(
        peer: Peer,
        entity: String,
        key: String,
        payload: JsonElement?,
        revision: Long,
        reviewDesktop: Boolean = true,
        reviewed: Boolean = false,
        updates: MutableMap<String, Track>? = null,
        removals: MutableSet<String>? = null,
        deferReview: Boolean = false,
    ) {
        val previous = g.dao.replica(peer.id, entity, key)
        if (!reviewed && previous != null && previous.revision >= revision) return
        val remote = payload.takeUnless { it == JsonNull }
        val pending = g.dao.pending(peer.id, entity, key)
        val old = if (entity == "tracks") g.dao.track(key) else null
        val phone = if (reviewDesktop) old?.takeUnless { it.deleted }?.let { g.library.trackWire(it) } else null
        val prior = previous?.payload?.let { JsonCodec.parseToJsonElement(it) }
        if (reviewDesktop && entity == "tracks" && old != null && needsDesktopReview(prior, remote, phone)) {
            if (deferReview) throw SyncReviewRequired()
            val response = exchange(peer, client(peer.fingerprint), "POST", "/review", buildJsonObject {
                put("key", key); put("revision", revision); put("phone", phone ?: JsonNull)
            })
            val id = response["conflict"]?.jsonPrimitive?.content
            if (id == null) {
                apply(peer, entity, key, payload, revision, reviewDesktop = false,
                    updates = updates, removals = removals)
            } else g.db.withTransaction {
                val latest = response["desktop"].takeUnless { it == JsonNull }
                val latestRevision = response.getValue("revision").jsonPrimitive.long
                g.dao.putConflict(SyncConflict(id, entity, key,
                    latest?.toString(), phone?.toString(), latestRevision,
                    JsonArray(changedTrackFields(latest, phone).map { JsonPrimitive(it) }).toString(), peer.id))
                g.dao.putReplica(Replica(peer.id, entity, key, latestRevision, latest?.toString()))
            }
            return
        }
        val base = previous?.payload?.let { JsonCodec.parseToJsonElement(it).jsonObject } ?: buildJsonObject {}
        val shown = visibleSyncPayload(remote, base, pending)
        // precompute local audio SHA-256 outside the SQLite write transaction when needed
        val precheckedLocalMatch: Boolean? =
            if (shown != null && entity == "tracks") {
                val oldPre = g.dao.track(key)
                val pPre = shown.jsonObject
                val advertisedHash = pPre["audioHash"]?.jsonPrimitive?.content.orEmpty()
                val desiredHash = advertisedHash.ifBlank { oldPre?.hash.orEmpty() }
                if (oldPre == null || oldPre.uri.isBlank() || desiredHash.isBlank()) false
                else if (oldPre.available && oldPre.hash == desiredHash) true
                else runCatching { g.input(oldPre.uri).use { it.sha256() } == desiredHash }.getOrDefault(false)
            } else null
        var singleTrackUpdate: Track? = null
        g.db.withTransaction {
            if (shown == null) {
                when (entity) {
                    "tracks" ->
                        g.dao.track(key)?.let {
                            g.dao.putTrack(it.removedFromLibrary())
                        }
                    "collections" -> {
                        for (m in g.dao.members(key)) g.dao.deleteMember(m.id)
                        g.dao.deleteCollection(key)
                        if (pending?.payload == null && g.dao.pending("", "collections", key)?.payload == null) {
                            val currentPeer = g.dao.peers().firstOrNull { it.id == peer.id }
                            if (currentPeer != null) {
                                val entries =
                                    runCatching {
                                        JsonCodec.parseToJsonElement(currentPeer.selected).jsonArray
                                            .mapNotNull { it.jsonPrimitive.contentOrNull }
                                    }.getOrNull()
                                val target = "collection:$key"
                                if (entries != null && target in entries) {
                                    val updated =
                                        JsonArray(entries.filter { it != target }.map { JsonPrimitive(it) }).toString()
                                    g.dao.putPeer(currentPeer.copy(selected = updated))
                                }
                            }
                        }
                    }
                    "members" -> g.dao.deleteMember(key)
                    "likes" -> g.dao.deleteLike(key)
                    "lyrics" -> g.dao.deleteLyrics(key)
                }
            } else {
                val p = shown.jsonObject
                when (entity) {
                    "tracks" -> {
                        val existing = g.dao.track(key)
                        val values = p.toMutableMap()
                        values["id"] = JsonPrimitive(key)
                        values["uri"] = JsonPrimitive(existing?.uri ?: "")
                        values["root"] = JsonPrimitive(existing?.root ?: "")
                        values["managed"] = JsonPrimitive(existing?.managed ?: false)
                        // preserve local file mtime so reconcile skips re-indexing synced tracks
                        values["modified"] = JsonPrimitive(existing?.modified ?: 0L)
                        if (values["fileName"] == null && !existing?.fileName.isNullOrBlank()) {
                            values["fileName"] = JsonPrimitive(existing!!.fileName)
                        }
                        values["art"] =
                            JsonPrimitive(
                                if (existing?.artHash == p["artHash"]?.jsonPrimitive?.content)
                                    existing?.art ?: ""
                                else ""
                            )
                        val advertisedHash = p["audioHash"]?.jsonPrimitive?.content.orEmpty()
                        val desiredHash = advertisedHash.ifBlank { existing?.hash.orEmpty() }
                        val localMatches =
                            precheckedLocalMatch
                                ?: (existing != null && existing.uri.isNotBlank() && desiredHash.isNotBlank() &&
                                    existing.available && existing.hash == desiredHash)
                        values["hash"] = JsonPrimitive(advertisedHash.ifBlank { existing?.hash.orEmpty() })
                        values["size"] = p["audioSize"] ?: JsonPrimitive(existing?.size ?: 0)
                        values["artHash"] = p["artHash"] ?: JsonPrimitive("")
                        values["available"] = JsonPrimitive(localMatches)
                        values["deleted"] = JsonPrimitive(false)
                        val track = JsonCodec.decodeFromJsonElement<Track>(JsonObject(values))
                        g.dao.putTrack(track)
                        if (updates != null) updates[key] = track
                        else singleTrackUpdate = track
                    }
                    "collections" -> {
                        val existing = g.dao.collection(key)
                        g.dao.putCollection(
                            dev.sillyplayer.data.Collection(
                                key,
                                p.getValue("name").jsonPrimitive.content,
                                p.getValue("kind").jsonPrimitive.content,
                                if (existing?.artHash == p["artHash"]?.jsonPrimitive?.content)
                                    existing?.art ?: ""
                                else "",
                                p["artHash"]?.jsonPrimitive?.content ?: "",
                            )
                        )
                    }
                    "members" -> {
                        val existing = g.dao.member(key)
                        val collection = p.getValue("collection").jsonPrimitive.content
                        g.dao.putMember(
                            Member(
                                key,
                                collection,
                                p.getValue("track").jsonPrimitive.content,
                                existing?.position
                                    ?: ((g.dao.members(collection).maxOfOrNull { it.position }
                                        ?: -1) + 1),
                            )
                        )
                    }
                    "orders" -> {
                        val requested =
                            p.getValue("entries").jsonArray.map { it.jsonPrimitive.content }
                        for (m in normalizedOrder(requested, g.dao.members(key))) g.dao.putMember(m)
                    }
                    "likes" -> g.dao.putLike(Like(p["track"]?.jsonPrimitive?.content ?: key))
                    "lyrics" -> {
                        val tid = p["track"]?.jsonPrimitive?.contentOrNull ?: key
                        val incoming =
                            TrackLyrics(
                                track = tid,
                                lyrics = p["lyrics"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                isSynced = (p["isSynced"]?.jsonPrimitive?.booleanOrNull ?: (p["isSynced"]?.jsonPrimitive?.intOrNull == 1)),
                                source = p["source"]?.jsonPrimitive?.contentOrNull.orEmpty().take(64),
                                offsetMs = (p["offsetMs"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(-30000, 30000),
                                picked = (p["picked"]?.jsonPrimitive?.booleanOrNull ?: (p["picked"]?.jsonPrimitive?.intOrNull == 1)),
                                suppressed = (p["suppressed"]?.jsonPrimitive?.booleanOrNull ?: (p["suppressed"]?.jsonPrimitive?.intOrNull == 1)),
                                fetchedAt = p["fetchedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                                updatedAt = p["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                            )
                        val existing = g.dao.lyrics(tid)
                        val keepExisting =
                            existing != null &&
                                ((existing.picked && !incoming.picked) ||
                                    (existing.picked == incoming.picked && existing.updatedAt > incoming.updatedAt))
                        if (!keepExisting) {
                            g.dao.putLyrics(incoming)
                            if (g.lyrics.state.value.trackId == tid) g.lyrics.reloadCurrent()
                        }
                    }
                    "counters" -> {
                        val c = JsonCodec.decodeFromJsonElement<Counter>(shown)
                        val existing = g.dao.counterComponent(c.device, c.component)
                        g.dao.putCounter(mergeCounter(existing, c))
                    }
                    "plays" -> g.dao.putPlay(JsonCodec.decodeFromJsonElement<Play>(shown))
                }
            }
            if (entity == "tracks" && remote == null) {
                // discard stale edits for the deleting peer, and forward the deletion only to other paired desktops that still know a live version of this record
                g.dao.deletePending(peer.id, entity, key)
                g.dao.deletePending("", entity, key)
                for (other in g.dao.peers().filter { it.id != peer.id }) {
                    val edit = g.dao.pending(other.id, entity, key)
                    val known = g.dao.replica(other.id, entity, key)
                    if (edit?.payload != null || known?.payload != null) {
                        g.dao.deletePending(other.id, entity, key)
                        g.dao.putOutbox(Outbox(peer = other.id, entity = entity, key = key,
                            base = edit?.base ?: known?.revision ?: 0, payload = null))
                    }
                }
            }
            g.dao.putReplica(Replica(peer.id, entity, key, revision, remote?.toString()))
        }
        // dispatch UI/engine updates outside SQLite transactions
        singleTrackUpdate?.let { track ->
            withContext(Dispatchers.Main) { g.engine.value?.updateTrack(track) }
        }
        if (entity == "tracks" && shown == null) {
            updates?.remove(key)
            if (removals != null) removals += key
            else withContext(Dispatchers.Main) { g.engine.value?.removeTracks(setOf(key)) }
        } else if (entity == "tracks") removals?.remove(key)
    }

    private suspend fun remap(
        entity: String,
        remote: String,
        canonical: String,
        peerId: String? = null,
        cleanupOutbox: Boolean = true,
    ) {
        if (remote == canonical) return
        var remappedTrack: Track? = null
        var remappedCollection = false
        var lyricsChanged = false
        g.db.withTransaction {
            if (entity == "tracks") {
                val old = g.dao.track(remote)
                val alreadyTombstoned = old != null && old.deleted && old.mergedInto == canonical
                if (old != null && !alreadyTombstoned) {
                    val existing = g.dao.track(canonical)
                    val merged =
                        old.copy(
                            id = canonical,
                            uri = existing?.uri?.takeIf { it.isNotBlank() } ?: old.uri,
                            available = existing?.available == true || old.available,
                            modified = existing?.modified?.takeIf { it > 0L } ?: old.modified,
                        )
                    g.dao.putTrack(merged)
                    g.dao.putTrack(old.copy(deleted = true, mergedInto = canonical))
                    for (m in g.dao.membersForTrack(remote)) g.dao.putMember(m.copy(track = canonical))
                    if (g.dao.isLiked(remote)) {
                        g.dao.deleteLike(remote)
                        g.dao.putLike(Like(canonical))
                    }
                    for (c in g.dao.countersForTrack(remote)) g.dao.putCounter(c.copy(track = canonical))
                    for (play in g.dao.playsForTrack(remote)) g.dao.putPlay(play.copy(track = canonical))
                    remappedTrack = g.dao.track(canonical) ?: merged
                }
                g.dao.lyrics(remote)?.let { oldLyrics ->
                    val existingLyrics = g.dao.lyrics(canonical)
                    val keepExisting =
                        existingLyrics != null &&
                            ((existingLyrics.picked && !oldLyrics.picked) ||
                                (existingLyrics.picked == oldLyrics.picked && existingLyrics.updatedAt >= oldLyrics.updatedAt))
                    if (!keepExisting) {
                        g.dao.putLyrics(oldLyrics.copy(track = canonical))
                        lyricsChanged = true
                    }
                    g.dao.deleteLyrics(remote)
                }
                g.dao.trash().firstOrNull { it.track == remote }?.let { oldTrash ->
                    g.dao.deleteTrash(remote)
                    if (g.dao.trash().none { it.track == canonical }) {
                        g.dao.putTrash(oldTrash.copy(track = canonical))
                    }
                }
                if (peerId != null) {
                    val db = g.db.openHelper.writableDatabase
                    db.execSQL(
                        "DELETE FROM replicas WHERE peer=? AND entity IN ('tracks','likes','lyrics') AND `key`=?",
                        arrayOf<Any>(peerId, remote),
                    )
                    db.execSQL(
                        "DELETE FROM conflicts WHERE peer=? AND entity IN ('tracks','likes','lyrics') AND `key`=?",
                        arrayOf<Any>(peerId, remote),
                    )
                    if (cleanupOutbox) {
                        db.execSQL(
                            "DELETE FROM outbox WHERE (peer=? OR peer='') AND entity='tracks' AND `key`=?",
                            arrayOf<Any>(peerId, remote),
                        )
                        for (childEntity in listOf("likes", "lyrics")) {
                            if (g.dao.pending(peerId, childEntity, canonical) != null) {
                                db.execSQL(
                                    "DELETE FROM outbox WHERE (peer=? OR peer='') AND entity=? AND `key`=?",
                                    arrayOf<Any>(peerId, childEntity, remote),
                                )
                            } else {
                                db.execSQL(
                                    "UPDATE outbox SET `key`=? WHERE (peer=? OR peer='') AND entity=? AND `key`=?",
                                    arrayOf<Any>(canonical, peerId, childEntity, remote),
                                )
                            }
                        }
                    }
                }
            } else if (entity == "members") {
                g.dao.member(remote)?.let { old ->
                    if (g.dao.member(canonical) == null) g.dao.putMember(old.copy(id = canonical))
                    g.dao.deleteMember(remote)
                }
            } else if (entity == "collections") {
                val old = g.dao.collection(remote)
                if (old != null) {
                    val existing = g.dao.collection(canonical)
                    g.dao.putCollection(
                        old.copy(
                            id = canonical,
                            art = existing?.art?.takeIf { it.isNotBlank() } ?: old.art,
                            artHash = existing?.artHash?.takeIf { it.isNotBlank() } ?: old.artHash,
                        )
                    )
                    for (m in g.dao.members(remote)) g.dao.putMember(m.copy(collection = canonical))
                    g.dao.deleteCollection(remote)
                }
                val db = g.db.openHelper.writableDatabase
                db.execSQL(
                    "UPDATE download_members SET collection=? WHERE collection=?",
                    arrayOf<Any>(canonical, remote),
                )
                if (peerId != null) {
                    db.execSQL(
                        "DELETE FROM replicas WHERE peer=? AND entity IN ('collections','orders') AND `key`=?",
                        arrayOf<Any>(peerId, remote),
                    )
                    db.execSQL(
                        "DELETE FROM conflicts WHERE peer=? AND entity IN ('collections','orders') AND `key`=?",
                        arrayOf<Any>(peerId, remote),
                    )
                    if (cleanupOutbox) {
                        db.execSQL(
                            "DELETE FROM outbox WHERE (peer=? OR peer='') AND entity='collections' AND `key`=?",
                            arrayOf<Any>(peerId, remote),
                        )
                        if (g.dao.pending(peerId, "orders", canonical) != null) {
                            db.execSQL(
                                "DELETE FROM outbox WHERE (peer=? OR peer='') AND entity='orders' AND `key`=?",
                                arrayOf<Any>(peerId, remote),
                            )
                        } else {
                            db.execSQL(
                                "UPDATE outbox SET `key`=? WHERE (peer=? OR peer='') AND entity='orders' AND `key`=?",
                                arrayOf<Any>(canonical, peerId, remote),
                            )
                        }
                    }
                }
                remappedCollection = true
            }
            // keep selective sync peer scopes aligned with remapped canonical IDs
            if (entity == "tracks" || entity == "collections") {
                for (p in g.dao.peers()) {
                    val updatedSelected = remapSelectedScope(p.selected, entity, remote, canonical)
                    if (updatedSelected != p.selected) g.dao.putPeer(p.copy(selected = updatedSelected))
                }
            }
        }
        if (lyricsChanged && g.lyrics.state.value.trackId == canonical) {
            g.lyrics.reloadCurrent()
        }
        // update PlaybackEngine and DataStore outside the SQLite write transaction
        remappedTrack?.let { merged ->
            withContext(Dispatchers.Main) {
                g.engine.value?.remapTracks(mapOf(remote to merged))
            }
            g.prefs.update {
                val remappedExcluded =
                    if (remote in it.excludedShuffleTracks)
                        it.excludedShuffleTracks.map { id -> if (id == remote) canonical else id }.distinct()
                    else it.excludedShuffleTracks
                it.copy(
                    queue =
                        it.queue.copy(
                            entries =
                                it.queue.entries.map { e ->
                                    if (e.trackId == remote)
                                        e.copy(
                                            track = e.track.copy(id = canonical),
                                            trackId = canonical,
                                        )
                                    else e
                                }
                        ),
                    excludedShuffleTracks = remappedExcluded,
                )
            }
        }
        if (remappedCollection) {
            // keep pinned playlists pointing at the remapped collection id so sync doesnt unpin them
            g.prefs.update { prefs ->
                if (remote in prefs.pinnedPlaylists) {
                    prefs.copy(
                        pinnedPlaylists = prefs.pinnedPlaylists.map { if (it == remote) canonical else it }.distinct()
                    )
                } else prefs
            }
        }
    }

    private suspend fun syncEqPresets(peer: Peer, http: OkHttpClient) {
        val snap = g.prefs.state.value
        val localState =
            EqStateSync(
                enabled = snap.eqEnabled,
                preset = snap.eqPreset,
                gains = normalizeEqGains(snap.eq),
                updatedAt = snap.eqStateUpdatedAt,
            )
        val response =
            try {
                exchange(
                    peer,
                    http,
                    "POST",
                    "/presets",
                    buildJsonObject {
                        put("eqPresets", JsonCodec.encodeToJsonElement(snap.eqPresets))
                        put("eqState", JsonCodec.encodeToJsonElement(localState))
                        if (snap.syncShuffleBlacklist) {
                            put(
                                "shuffleBlacklist",
                                JsonCodec.encodeToJsonElement(
                                    ShuffleBlacklistSync(
                                        tracks = snap.excludedShuffleTracks,
                                        artists = snap.excludedShuffleArtists,
                                        updatedAt = snap.shuffleBlacklistUpdatedAt,
                                    )
                                ),
                            )
                        }
                    },
                )
            } catch (error: SyncHttpException) {
                if (error.status == 404 || error.status == 405) return
                throw error
            }
        val remote =
            runCatching {
                val arr = response["eqPresets"]?.jsonArray ?: return@runCatching emptyList<EqPreset>()
                JsonCodec.decodeFromJsonElement<List<EqPreset>>(arr)
            }.getOrDefault(emptyList())
        val remoteState =
            response["eqState"]?.let { elem ->
                runCatching { JsonCodec.decodeFromJsonElement<EqStateSync>(elem) }.getOrNull()
            }
        val remoteBlacklist =
            response["shuffleBlacklist"]?.let { elem ->
                runCatching { JsonCodec.decodeFromJsonElement<ShuffleBlacklistSync>(elem) }.getOrNull()
            }
        g.prefs.update { prefs ->
            val merged = mergeEqPresets(prefs.eqPresets, remote)
            val currentState =
                EqStateSync(
                    enabled = prefs.eqEnabled,
                    preset = prefs.eqPreset,
                    gains = normalizeEqGains(prefs.eq),
                    updatedAt = prefs.eqStateUpdatedAt,
                )
            val mergedState = mergeEqState(currentState, remoteState, merged)
            val currentBlacklist =
                ShuffleBlacklistSync(
                    tracks = prefs.excludedShuffleTracks,
                    artists = prefs.excludedShuffleArtists,
                    updatedAt = prefs.shuffleBlacklistUpdatedAt,
                )
            val mergedBlacklist =
                if (prefs.syncShuffleBlacklist && remoteBlacklist != null)
                    mergeShuffleBlacklist(currentBlacklist, remoteBlacklist, preferRemoteOnTie = true)
                else currentBlacklist
            if (merged == prefs.eqPresets && mergedState == currentState && mergedBlacklist == currentBlacklist) prefs
            else prefs.copy(
                eqPresets = merged,
                eqEnabled = mergedState.enabled,
                eqPreset = mergedState.preset,
                eq = mergedState.gains,
                eqStateUpdatedAt = mergedState.updatedAt,
                excludedShuffleTracks = mergedBlacklist.tracks,
                excludedShuffleArtists = mergedBlacklist.artists,
                shuffleBlacklistUpdatedAt = mergedBlacklist.updatedAt,
            )
        }
    }

    // batch-check which content hashes desktop does not yet have so null falls back to per-file HEAD
    private suspend fun checkMissingBlobs(
        peer: Peer,
        http: OkHttpClient,
        hashes: Set<String>,
    ): Set<String>? {
        if (hashes.isEmpty()) return emptySet()
        val missing = HashSet<String>()
        var checked = 0
        for (chunk in hashes.chunked(500)) {
            val response =
                try {
                    exchange(
                        peer,
                        http,
                        "POST",
                        "/blobs/check",
                        buildJsonObject {
                            put("hashes", JsonArray(chunk.map { JsonPrimitive(it) }))
                        },
                    )
                } catch (error: SyncHttpException) {
                    if (error.status == 404 || error.status == 405) return null
                    throw error
                }
            val array = response["missing"] as? JsonArray ?: return null
            for (item in array) missing += item.jsonPrimitive.content
            checked += chunk.size
            state.value = state.value.copy(
                stage = "Checking synced media ($checked/${hashes.size})",
                progress = (checked.toFloat() / hashes.size).coerceIn(0f, 1f),
            )
        }
        return missing
    }

    private suspend fun upload(
        peer: Peer,
        http: OkHttpClient,
        hash: String,
        uri: String,
        expectedSize: Long = 0L,
        skipHeadCheck: Boolean = false,
        pacer: SyncTransferPacer? = null,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Long {
        if (!skipHeadCheck) {
            val exists = retrySyncNetwork(onRetry = { retry ->
                pacer?.recordTransientError()
                showRetry(retry)
            }) {
                syncResponse(http, request(peer, "HEAD", "/blobs/$hash")) {
                    when {
                        it.isSuccessful -> true
                        it.code == 404 -> false
                        else -> throw SyncHttpException(it.code, "Cannot check content: HTTP ${it.code}")
                    }
                }
            }
            if (exists) return 0
        }
        var offset = 0L
        var sent = 0L
        var conflictResets = 0
        var resetStage = false
        var restartedForShortSource = false
        var stream = g.input(uri)
        var position = 0L
        var data = ByteArray(256 * 1024)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (offset < position) {
                    stream.close()
                    stream = g.input(uri)
                    position = 0
                }
                if (position < offset) {
                    var sourceEnded = false
                    while (position < offset) {
                        val skipped = stream.skip(offset - position)
                        if (skipped > 0) position += skipped
                        else {
                            if (stream.read() == -1) {
                                sourceEnded = true
                                break
                            }
                            position++
                        }
                    }
                    if (sourceEnded) {
                        // handle oversized desktop stage when caller did not know expectedSize (like art)
                        require(!restartedForShortSource) { "Source ended before resume position" }
                        restartedForShortSource = true
                        require(++conflictResets <= 5) { "Upload resume conflicted repeatedly; tap Sync to retry" }
                        offset = 0L
                        resetStage = true
                        continue
                    }
                }
                val chunkLimit = (pacer?.uploadChunkBytes() ?: (1024 * 1024)).coerceIn(64 * 1024, 4 * 1024 * 1024)
                if (data.size < chunkLimit) data = ByteArray(chunkLimit)
                var n = 0
                while (n < chunkLimit) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(data, n, chunkLimit - n)
                    if (read < 0) break
                    n += read
                }
                position += n
                val complete = n < chunkLimit
                val upload =
                    request(peer, "PUT", "/blobs/$hash")
                        .newBuilder()
                        .put(data.toRequestBody("application/octet-stream".toMediaType(), 0, n))
                        .header("X-Offset", offset.toString())
                        .header("X-Complete", if (complete) "1" else "0")
                        .apply { if (offset == 0L && resetStage) header("X-Reset", "1") }
                        .build()
                var retryingCompletion = false
                val chunkStartNs = System.nanoTime()
                val result = retrySyncNetwork(onRetry = {
                    pacer?.recordTransientError()
                    showRetry(it)
                    retryingCompletion = complete
                }) {
                    // the desktop can publish the file then lose its final reply
                    // in that case the .part offset no longer exists, avoid restarting the file
                    val alreadyPublished = retryingCompletion && syncResponse(http,
                        request(peer, "HEAD", "/blobs/$hash"),
                    ) {
                        when {
                            it.isSuccessful -> true
                            it.code == 404 -> false
                            else -> throw SyncHttpException(it.code, "Cannot verify upload: HTTP ${it.code}")
                        }
                    }
                    if (alreadyPublished) buildJsonObject { put("offset", offset + n) } to true
                    else syncResponse(http, upload) { response ->
                        if (response.code == 409) {
                            val body = JsonCodec.parseToJsonElement(response.body!!.string()).jsonObject
                            body to false
                        } else syncJson(response) to true
                    }
                }
                val (body, accepted) = result
                if (!accepted) {
                    require(++conflictResets <= 5) { "Upload resume conflicted repeatedly; tap Sync to retry" }
                    val serverOffset = body.getValue("offset").jsonPrimitive.long
                    require(serverOffset >= 0) { "Invalid resume position" }
                    if (expectedSize > 0L && serverOffset > expectedSize) {
                        // ask desktop to truncate the oversized stage and restart cleanly from byte 0
                        offset = 0L
                        resetStage = true
                    } else {
                        offset = serverOffset
                        resetStage = false
                    }
                } else {
                    conflictResets = 0
                    resetStage = false
                    val next = body["offset"]?.jsonPrimitive?.long ?: offset + n
                    require(next == offset + n) { "Desktop returned an invalid upload offset" }
                    pacer?.recordTransfer(n.toLong(), (System.nanoTime() - chunkStartNs).coerceAtLeast(1L))
                    offset = next
                    sent += n
                    if (expectedSize > 0L) onProgress?.invoke(offset, expectedSize)
                    if (complete) return sent
                }
            }
        } finally {
            stream.close()
        }
    }

    private fun showRetry(attempt: Int) {
        state.value = state.value.copy(stage = "Connection interrupted · retry $attempt/10")
    }

    private suspend fun download(
        peer: Peer,
        http: OkHttpClient,
        hash: String,
        streamFull: Boolean = false,
        pacer: SyncTransferPacer? = null,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): File {
        return retrySyncNetwork(onRetry = {
            pacer?.recordTransientError()
            showRetry(it)
        }) {
            downloadSyncBlob(
                http,
                { request(peer, "GET", "/blobs/$hash") },
                hash,
                File(g.context.filesDir, "sync"),
                streamFull = streamFull,
                onSample = { chunkBytes, elapsedNs -> pacer?.recordTransfer(chunkBytes, elapsedNs) },
            ) { done, total ->
                onProgress?.invoke(done, total)
            }
        }
    }

    private suspend fun publishTrackChanges(updates: Map<String, Track>, removals: Set<String>) {
        if (updates.isEmpty() && removals.isEmpty()) return
        withContext(Dispatchers.Main) {
            if (updates.isNotEmpty()) g.engine.value?.updateTracks(updates.values)
            if (removals.isNotEmpty()) g.engine.value?.removeTracks(removals)
        }
    }

    private suspend fun receiveChanges(
        peer: Peer,
        http: OkHttpClient,
        initial: Long,
        reportProgress: Boolean = false,
    ): Long {
        var cursor = initial
        var received = 0
        val newlyCreatedTracks = mutableSetOf<String>()
        do {
            val response = exchange(peer, http, "GET", "/changes?cursor=$cursor")
            val latest = response["latest"]?.jsonPrimitive?.longOrNull ?: -1L
            val pageChanges = response.getValue("changes").jsonArray
            val updates = mutableMapOf<String, Track>()
            val removals = mutableSetOf<String>()
            try {
                for (chunk in pageChanges.chunked(50)) {
                    // reviews can perform a network exchange
                    // keep those outside a Room transaction, new records and non-track pages can commit together
                    val canBatch = chunk.none { value ->
                        val row = value.jsonObject
                        val key = row.getValue("key").jsonPrimitive.content
                        row.getValue("entity").jsonPrimitive.content == "tracks" &&
                            ("tracks" to key) !in acceptedChanges &&
                            key !in newlyCreatedTracks &&
                            g.dao.track(key) != null
                    }
                    val chunkUpdates = mutableMapOf<String, Track>()
                    val chunkRemovals = mutableSetOf<String>()
                    suspend fun applyChunk(batched: Boolean) {
                        for (value in chunk) {
                            val row = value.jsonObject
                            val entity = row.getValue("entity").jsonPrimitive.content
                            val key = row.getValue("key").jsonPrimitive.content
                            if (entity == "tracks" && key !in newlyCreatedTracks && g.dao.track(key) == null) {
                                newlyCreatedTracks += key
                            }
                            val shouldReview =
                                (entity to key) !in acceptedChanges &&
                                    !(entity == "tracks" && key in newlyCreatedTracks)
                            apply(peer, entity, key, row["payload"], row.getValue("revision").jsonPrimitive.long,
                                reviewDesktop = shouldReview,
                                updates = if (batched) chunkUpdates else updates,
                                removals = if (batched) chunkRemovals else removals,
                                deferReview = batched)
                        }
                    }
                    if (canBatch) {
                        try {
                            g.db.withTransaction { applyChunk(true) }
                            updates.putAll(chunkUpdates)
                            for (key in chunkUpdates.keys) removals.remove(key)
                            for (key in chunkRemovals) { updates.remove(key); removals += key }
                        } catch (_: SyncReviewRequired) {
                            // a local import raced the preparation check
                            // roll back and review individually, without holding a database transaction
                            applyChunk(false)
                        }
                    } else applyChunk(false)
                    received += chunk.size
                    if (reportProgress && latest > initial) {
                        val lastChunkRev = chunk.lastOrNull()?.jsonObject?.get("revision")?.jsonPrimitive?.longOrNull ?: cursor
                        val frac = ((lastChunkRev - initial).toFloat() / (latest - initial)).coerceIn(0f, 1f)
                        state.value = state.value.copy(
                            stage = "Receiving library changes ($received)",
                            progress = frac,
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) { publishTrackChanges(updates, removals) }
            }
            val next = response.getValue("cursor").jsonPrimitive.long
            require(next >= cursor && (!response.getValue("more").jsonPrimitive.boolean || next > cursor)) {
                "Desktop returned an invalid sync cursor"
            }
            cursor = next
            g.dao.peers().firstOrNull { it.id == peer.id }?.let { g.dao.putPeer(it.copy(cursor = cursor)) }
            if (reportProgress && (latest > initial || received > 0)) {
                val frac = when {
                    latest > initial -> ((cursor - initial).toFloat() / (latest - initial)).coerceIn(0f, 1f)
                    !response.getValue("more").jsonPrimitive.boolean -> 1f
                    else -> -1f
                }
                state.value = state.value.copy(
                    stage = "Receiving library changes ($received)",
                    progress = frac,
                )
            }
        } while (response.getValue("more").jsonPrimitive.boolean)
        acceptedChanges.clear()
        return cursor
    }

    // only active while the app is visible, after an explicit successful connection
    suspend fun watchReviews() {
        var interval = 5_000L
        while (currentCoroutineContext().isActive) {
            delay(interval)
            val id = connectedPeer.value ?: continue
            if (state.value.busy || g.resetting.value) continue
            var triggerWorkerPeer: Peer? = null
            g.syncGate.withLock {
                if (connectedPeer.value != id || state.value.busy) return@withLock
                val storedPeer = g.dao.peers().firstOrNull { it.id == id } ?: return@withLock
                try {
                    val http = client(storedPeer.fingerprint)
                    // probe USB here too or watchReviews wakes up 5s after a USB sync and screams desktop disconnected
                    val (peer, _) = resolveActivePeer(storedPeer, http, allowRediscover = false)
                    fetchConflicts(peer, http)
                    val resolved = acceptedChanges.isNotEmpty()
                    if (resolved) pendingMediaSyncPeers.add(id)
                    var cursorChanged = false
                    if (peer.allMedia) {
                        val cursor = receiveChanges(peer, http, peer.cursor)
                        cursorChanged = cursor != peer.cursor
                        g.dao.peers().firstOrNull { it.id == id }?.let { g.dao.putPeer(it.copy(cursor = cursor)) }
                        exchange(peer, http, "POST", "/ack", buildJsonObject { put("cursor", cursor) })
                    }
                    // mirror new phone edits into existing shared choices before a desktop click
                    for (c in g.dao.conflictsForPeer(id).filter { it.entity == "tracks" }) {
                        val phone = g.dao.track(c.key)?.takeUnless { it.deleted }?.let { g.library.trackWire(it, rehashArt = false) }
                        val saved = c.remote?.let { JsonCodec.parseToJsonElement(it) }
                        if (changedTrackFields(saved, phone).isNotEmpty()) {
                            exchange(peer, http, "POST", "/review", buildJsonObject {
                                put("key", c.key); put("revision", c.revision); put("phone", phone ?: JsonNull)
                            })
                        }
                    }
                    fetchConflicts(peer, http)
                    val remainingConflicts = g.dao.conflictsForPeer(id)
                    val edits = g.dao.syncBatch(id).any { it.entity !in listOf("counters", "plays") }
                    interval = if (resolved || edits || remainingConflicts.isNotEmpty() || cursorChanged)
                        5_000L else minOf(30_000L, interval + 5_000L)
                    // delegate auto-sync to WorkManager so locking the screen or tapping Cancel handles it cleanly
                    if (remainingConflicts.isEmpty() && (id in pendingMediaSyncPeers || edits)) {
                        triggerWorkerPeer = peer
                    }
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    connectedPeer.value = null
                    state.value = SyncState(message = "Desktop disconnected: ${e.message}. Pending choices are kept; tap Sync now to reconnect.")
                }
            }
            triggerWorkerPeer?.let { start(it) }
        }
    }

    private suspend fun fetchConflicts(peer: Peer, http: OkHttpClient) {
        val response = exchange(peer, http, "GET", "/conflicts")
        val remote = response.getValue("conflicts").jsonArray.map { value ->
            val c = value.jsonObject
            SyncConflict(c.getValue("id").jsonPrimitive.content,
                c.getValue("entity").jsonPrimitive.content, c.getValue("key").jsonPrimitive.content,
                c["local"]?.jsonPrimitive?.content, c["remote"]?.jsonPrimitive?.content,
                c.getValue("revision").jsonPrimitive.long, c["fields"]?.jsonPrimitive?.content ?: "[]", peer.id)
        }
        val remoteIds = remote.map { it.id }.toSet()
        val known = g.dao.conflictsForPeer(peer.id).associateBy { it.id }
        val removed = known.values.filter { it.id !in remoteIds }
        g.db.withTransaction {
            for (c in removed) {
                discardReviewedPending(c)
                g.dao.deleteConflict(c.id)
            }
            for (c in remote) if (known[c.id] != c) g.dao.putConflict(c)
        }
        for (c in removed) acceptedChanges += c.entity to c.key
    }

    private suspend fun discardReviewedPending(conflict: SyncConflict) {
        val pending = g.dao.pending(conflict.peer, conflict.entity, conflict.key)
        val baseline = conflict.remote ?: "null"
        val matches = pending == null || runCatching {
            JsonCodec.parseToJsonElement(pending.payload ?: "null") == JsonCodec.parseToJsonElement(baseline)
        }.getOrDefault(false)
        if (matches) g.dao.deletePending(conflict.peer, conflict.entity, conflict.key)
    }

    suspend fun resolveMany(snapshot: List<SyncConflict>, usePhone: Boolean): SyncResolutionSummary =
        withContext(Dispatchers.IO) {
            g.syncGate.withLock {
                val choices = snapshotSongChoices(snapshot)
                if (choices.isEmpty()) return@withLock SyncResolutionSummary(message = "No song choices selected")
                val storedPeer = g.dao.peers().firstOrNull { it.id == choices.first().peer }
                    ?: error("Desktop is not paired")
                val http = client(storedPeer.fingerprint)
                val (peer, _) = resolveActivePeer(storedPeer, http, allowRediscover = true)
                val sessionHost = peer.host
                var resolved = 0
                var skipped = snapshot.size - choices.size
                var failed = 0
                val total = snapshot.size
                val oldServerPending = mutableListOf<SyncConflict>()
                var batchSupported = true
                var processed = skipped
                val appliedBatch = mutableListOf<SyncConflict>()
                val job = currentCoroutineContext().job
                resolutionJob = job
                fun summary(cancelled: Boolean = false, detail: String = ""): SyncResolutionSummary {
                    val text = "$resolved song choices applied · $skipped skipped · $failed failed" +
                        if (detail.isBlank()) "" else " · $detail"
                    return SyncResolutionSummary(resolved, skipped, failed, total, cancelled, text)
                }
                fun publish() {
                    resolutionSummary.value = summary()
                    state.value = SyncState(true, "Applying song choices $processed/$total",
                        if (total > 0) processed.toFloat() / total else 1f)
                }
                fun recordResolved(conflict: SyncConflict) {
                    appliedBatch += conflict
                    resolved++
                }
                suspend fun commitResolved() {
                    if (appliedBatch.isEmpty()) return
                    g.db.withTransaction {
                        for (conflict in appliedBatch) {
                            discardReviewedPending(conflict)
                            g.dao.deleteConflict(conflict.id)
                        }
                    }
                    for (conflict in appliedBatch) acceptedChanges += conflict.entity to conflict.key
                    appliedBatch.clear()
                }
                publish()
                try {
                    for (group in choices.chunked(100)) {
                        currentCoroutineContext().ensureActive()
                        val pending = group
                        val body = buildJsonObject {
                            put("usePhone", usePhone)
                            put("choices", JsonArray(pending.map { choice -> buildJsonObject {
                                put("id", choice.id); put("revision", choice.revision)
                                put("phoneVersion", choice.remote ?: "null")
                            } }))
                        }
                        require(body.toString().toByteArray().size <= 8 * 1024 * 1024) {
                            "The selected song choices exceed the desktop request limit; choose fewer songs"
                        }
                        var response: JsonObject? = null
                        if (batchSupported) {
                            try {
                                response = exchange(peer, http, "POST", "/resolve-batch", body)
                            } catch (error: SyncHttpException) {
                                if (error.status == 404 || error.status == 405) batchSupported = false
                                else throw error
                            }
                        }
                        if (batchSupported) {
                            val results = response?.get("results") as? JsonArray
                                ?: error("Desktop returned no choice results; remaining choices are kept")
                            val byId = pending.associateBy { it.id }
                            val reported = mutableSetOf<String>()
                            for (value in results) {
                                val result = value.jsonObject
                                val id = result.getValue("id").jsonPrimitive.content
                                val choice = byId[id] ?: error("Desktop returned an unknown song choice")
                                require(reported.add(id)) { "Desktop returned a duplicate song choice" }
                                when (result.getValue("status").jsonPrimitive.content) {
                                    "resolved" -> recordResolved(choice)
                                    "stale", "missing", "skipped" -> skipped++
                                    else -> failed++
                                }
                            }
                            skipped += pending.size - reported.size
                            processed += pending.size
                        } else {
                            // older v1 desktops expose only /resolve
                            // keep the same captured baselines, show progress, and remain cancellable between choices
                            for (choice in pending) {
                                currentCoroutineContext().ensureActive()
                                try {
                                    val result = exchange(peer, http, "POST", "/resolve", buildJsonObject {
                                        put("id", choice.id); put("usePhone", usePhone)
                                        put("revision", choice.revision); put("phoneVersion", choice.remote ?: "null")
                                    })
                                    when (result["status"]?.jsonPrimitive?.content) {
                                        "resolved" -> recordResolved(choice)
                                        "stale", "missing", "skipped" -> skipped++
                                        "error" -> failed++
                                        else -> oldServerPending += choice
                                    }
                                } catch (error: SyncHttpException) {
                                    if (error.status == 404) skipped++ else throw error
                                }
                                processed++
                                publish()
                            }
                        }
                        commitResolved()
                        publish()
                    }
                    fetchConflicts(peer, http)
                    val remaining = g.dao.conflictsForPeer(peer.id).map { it.id }.toSet()
                    for (choice in oldServerPending) {
                        if (choice.id in remaining) skipped++ else resolved++
                    }
                    if (resolved > 0) {
                        val latestPeer = g.dao.peers().firstOrNull { it.id == peer.id }
                        if (latestPeer != null && latestPeer.allMedia) {
                            val activeLatest = latestPeer.copy(host = sessionHost)
                            val nextCursor = receiveChanges(activeLatest, http, latestPeer.cursor)
                            g.dao.peers().firstOrNull { it.id == peer.id }?.let { g.dao.putPeer(it.copy(cursor = nextCursor)) }
                            exchange(activeLatest, http, "POST", "/ack", buildJsonObject { put("cursor", nextCursor) })
                        }
                        if (latestPeer != null) pendingMediaSyncPeers.add(peer.id)
                    }
                    val result = summary(detail = "Changed and new choices remain for review")
                    resolutionSummary.value = result
                    state.value = SyncState(message = result.message, stage = "Choices applied", progress = 1f)
                    if (resolved > 0 && remaining.isEmpty() && g.dao.peers().any { it.id == peer.id }) start(peer)
                    result
                } catch (error: CancellationException) {
                    withContext(NonCancellable) { commitResolved() }
                    val result = summary(cancelled = true, detail = "Remaining choices are kept")
                    resolutionSummary.value = result
                    state.value = SyncState(message = result.message, stage = "Paused")
                    throw error
                } catch (error: Exception) {
                    withContext(NonCancellable) { commitResolved() }
                    val result = summary(detail = error.message ?: "Remaining choices are kept")
                    resolutionSummary.value = result
                    state.value = SyncState(message = result.message,
                        stage = if (error is SyncPausedException) "Paused" else "Failed")
                    throw error
                } finally {
                    if (resolutionJob == job) resolutionJob = null
                }
            }
        }

    suspend fun resolve(conflict: SyncConflict, usePhone: Boolean) = withContext(Dispatchers.IO) {
        g.syncGate.withLock {
            val storedPeer = g.dao.peers().firstOrNull { it.id == conflict.peer } ?: error("Desktop is not paired")
            val current = g.dao.conflictsForPeer(storedPeer.id).firstOrNull { it.id == conflict.id } ?: return@withLock
            require(current.revision == conflict.revision) { "Desktop changed again; review the updated choice" }
            val http = client(storedPeer.fingerprint)
            val (peer, _) = resolveActivePeer(storedPeer, http, allowRediscover = true)
            val sessionHost = peer.host
            val response = exchange(peer, http, "POST", "/resolve", buildJsonObject {
                put("id", conflict.id); put("usePhone", usePhone); put("revision", conflict.revision)
                put("phoneVersion", conflict.remote ?: "null")
            })
            val outcome = response["status"]?.jsonPrimitive?.contentOrNull
            if (outcome == "error" || outcome == "stale") {
                fetchConflicts(peer, http)
                error(response["message"]?.jsonPrimitive?.contentOrNull ?: "Desktop changed again; review the updated choice")
            }
            fetchConflicts(peer, http)
            val remaining = g.dao.conflictsForPeer(peer.id)
            require(remaining.none { it.id == conflict.id }) {
                "Desktop changed again; review the updated choice"
            }
            val latestPeer = g.dao.peers().firstOrNull { it.id == peer.id } ?: return@withLock
            if (latestPeer.allMedia) {
                val activeLatest = latestPeer.copy(host = sessionHost)
                val nextCursor = receiveChanges(activeLatest, http, latestPeer.cursor)
                g.dao.peers().firstOrNull { it.id == peer.id }?.let { g.dao.putPeer(it.copy(cursor = nextCursor)) }
                exchange(activeLatest, http, "POST", "/ack", buildJsonObject { put("cursor", nextCursor) })
            }
            pendingMediaSyncPeers.add(peer.id)
            if (remaining.isEmpty()) {
                start(latestPeer)
            } else {
                state.value =
                    SyncState(
                        message = "Choice applied · ${remaining.size} changes remaining (changed audio transfers once reviewed)",
                    )
            }
        }
    }
}

class SyncWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        setForeground(
            workNotification(applicationContext, 43817, "SillyPlayer Sync", "Syncing library")
        )
        val sync = applicationContext.graph.sync
        // keep the foreground notification fresh during long transfers without spamming Android's NotificationManager
        val notifier = launch {
            var lastText = ""
            var lastSent = 0L
            sync.state.collect { st ->
                val text = st.stage.ifBlank { "Syncing library" }
                val now = SystemClock.elapsedRealtime()
                if (st.busy && text != lastText && now - lastSent >= 1500L) {
                    lastText = text
                    lastSent = now
                    runCatching {
                        setForeground(workNotification(applicationContext, 43817, "SillyPlayer Sync", text))
                    }
                }
            }
        }
        try {
            sync.synchronize(
                inputData.getString("peer") ?: return@withContext Result.failure()
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            applicationContext.graph.errorLog.record("sync", e)
            Result.failure()
        } finally {
            notifier.cancel()
        }
    }
}
