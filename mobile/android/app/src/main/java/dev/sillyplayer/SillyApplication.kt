package dev.sillyplayer

import android.app.Application
import android.content.Context
import androidx.room.Room
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import dev.sillyplayer.data.*
import dev.sillyplayer.media.PlaybackEngine
import dev.sillyplayer.online.OnlineRepository
import dev.sillyplayer.sync.SyncClient
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.withLock

class SillyApplication : Application(), SingletonImageLoader.Factory {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
    }

    // share the app OkHttp client with Coil so image loading doesnt spin up a duplicate pool
    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { graph.online.http }))
            }
            .build()
}

class Graph(val context: Context) {
    internal val errorLog = ErrorLog(File(context.noBackupFilesDir, "errors.log"), BuildConfig.VERSION_NAME)
    val fileGate = kotlinx.coroutines.sync.Mutex()
    val resetting = MutableStateFlow(false)
    val foreground = MutableStateFlow(false)
    val syncGate = kotlinx.coroutines.sync.Mutex()
    val downloadMutex = kotlinx.coroutines.sync.Mutex()
    val downloadSlots = kotlinx.coroutines.sync.Semaphore(4)

    suspend fun <T> withExclusiveDownloads(block: suspend () -> T): T =
        downloadMutex.withLock {
            var acquired = 0
            try {
                while (acquired < 4) {
                    downloadSlots.acquire()
                    acquired++
                }
                block()
            } finally {
                repeat(acquired) { downloadSlots.release() }
            }
        }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val db =
        Room.databaseBuilder(context, LibraryDatabase::class.java, "library.sqlite3")
            .addMigrations(LibraryDatabase.MIGRATION_1_2, LibraryDatabase.MIGRATION_2_3, LibraryDatabase.MIGRATION_3_4)
            .build()
    val dao = db.dao()
    val prefs = PreferenceStore(context, scope)
    val message = MutableStateFlow("")
    val localeRevision = MutableStateFlow(0)
    val openPlayer = MutableStateFlow(false)
    val playbackError = MutableStateFlow("")
    val library = LibraryRepository(this)
    val lyrics by lazy { LyricsRepository(this) }
    val online by lazy { OnlineRepository(this) }
    val updates by lazy { dev.sillyplayer.online.UpdateChecker(this) }
    val backup by lazy { BackupRepository(this) }
    val sync by lazy { SyncClient(this) }
    val autoEq by lazy { dev.sillyplayer.media.AutoEqRepository(this) }
    val scrobbler by lazy { dev.sillyplayer.online.Scrobbler(this) }
    val developer by lazy { LibraryReset(this) }
    val engine = MutableStateFlow<PlaybackEngine?>(null)

    init {
        errorLog.installCrashHandler(context)
        errorLog.breadcrumb("startup", "Android API ${android.os.Build.VERSION.SDK_INT} v${BuildConfig.VERSION_NAME}")
        library.observeRecovery()
        // keep cold-start disk I/O and one-time legacy WorkManager cleanup off the main thread
        scope.launch {
            errorLog.clean()
            errorLog.recordHistoricalExitIfNeeded(context)
            runCatching { LogCleanupWorker.schedule(context) }.onFailure { errorLog.record("log schedule", it) }
            val savedError =
                runCatching { File(context.filesDir, "last-playback-error.txt").readText().take(16000) }
                    .getOrDefault("")
            if (savedError.isNotEmpty() && playbackError.value.isEmpty()) {
                playbackError.value = savedError
            }
            val flags = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
            if (!flags.getBoolean("legacy_rhythm_cancelled", false)) {
                runCatching {
                    val wm = androidx.work.WorkManager.getInstance(context)
                    wm.cancelUniqueWork("rhythm-analysis")
                    wm.cancelUniqueWork("rhythm-analysis-v2")
                }
                flags.edit().putBoolean("legacy_rhythm_cancelled", true).apply()
            }
        }
    }

    fun trimMemory() {
        errorLog.breadcrumb("memory", "trimMemory")
        runCatching { coil3.SingletonImageLoader.get(context).memoryCache?.clear() }
        System.gc()
    }

    suspend fun exportDiagnosticsLines(): List<String> {
        val d = diagnosticsSnapshot()
        return listOf(
            "Version: ${d["version"].orEmpty()}",
            "OS: ${d["os"].orEmpty()} | ABI ${android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
            "Memory: ${d["memory"].orEmpty()}",
            "Library: ${d["library"].orEmpty()}",
            "Last Scan: ${d["scanDetail"].orEmpty().ifBlank { "none" }}",
            "Audio: ${d["audio"].orEmpty()}",
            "Sync: ${d["sync"].orEmpty()}",
        )
    }

    suspend fun diagnosticsSnapshot(): Map<String, String> = withContext(Dispatchers.IO) {
        val rt = Runtime.getRuntime()
        val jvmUsedMiB = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val nativeMiB = android.os.Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
        val dbFile = context.getDatabasePath("library.sqlite3")
        val dbMiB = if (dbFile.isFile) dbFile.length() / (1024.0 * 1024.0) else 0.0
        val p = prefs.state.value
        val trackCount = library.tracks.value.size
        val colCount = library.collections.value.size
        val peerCount = sync.peers.value.size
        val conflictCount = sync.conflicts.value.size
        val eng = engine.value
        val route = eng?.activeOutputRoute?.value ?: "speaker"
        val devName = eng?.activeOutputDeviceName?.value.orEmpty()
        val routeLabel = if (devName.isNotBlank()) "$route ($devName)" else route
        mapOf(
            "version" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            "os" to "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MODEL}",
            "memory" to "%.1f MiB JVM · %.1f MiB native".format(java.util.Locale.US, jvmUsedMiB, nativeMiB),
            "library" to "$trackCount songs · $colCount playlists · %.2f MiB DB".format(java.util.Locale.US, dbMiB),
            "audio" to "Media3 · route: $routeLabel · EQ ${if (p.eqEnabled) p.eqPreset else "Off"}",
            "sync" to "$peerCount paired · $conflictCount conflicts · ${scrobbler.queuedCount.value} queued scrobbles",
            "scanDetail" to library.status.value,
        )
    }

    fun task(block: suspend () -> Unit) {
        scope.launch {
            if (resetting.value) return@launch
            runCatching { block() }
                .onFailure {
                    if (it is CancellationException) throw it
                    errorLog.record("app", it)
                    message.value = it.message ?: "Operation failed"
                    android.util.Log.e("SillyPlayer", it.message, it)
                }
        }
    }

    fun cache(name: String): File = File(context.cacheDir, name).also { it.parentFile?.mkdirs() }
}

val Context.graph: Graph
    get() = (applicationContext as SillyApplication).graph
