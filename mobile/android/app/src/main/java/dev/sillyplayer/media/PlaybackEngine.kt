package dev.sillyplayer.media

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.*
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.audio.*
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import kotlin.random.Random
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.room.withTransaction
import dev.sillyplayer.Graph
import dev.sillyplayer.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class PlaybackState(
    val owner: String = "music",
    val track: Track? = null,
    val music: Track? = null,
    val online: Track? = null,
    val playing: Boolean = false,
    val position: Long = 0,
    val musicPosition: Long = 0,
    val onlinePosition: Long = 0,
    val duration: Long = 0,
    val buffering: Boolean = false,
    val error: String = "",
    val queue: List<QueueEntry> = emptyList(),
    val index: Int = 0,
    val context: String = "Songs",
    val sleepEnd: Long = 0,
    val mode: Int = 0,
    val upcomingQueue: List<QueueEntry> = emptyList(),
)

data class PlaybackProgress(val musicPosition: Long = 0, val onlinePosition: Long = 0)

class PlaybackEngine(private val g: Graph) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val eq = EqualizerProcessor()
    fun dancePositionMs():Long = if(owner=="music") player.currentPosition else local.position
    private val renderers =
        object : DefaultRenderersFactory(g.context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioOutputPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(false)
                        .setEnableAudioOutputPlaybackParameters(false)
                        .setAudioProcessors(arrayOf(eq))
                        .build()
            }
            .apply {
                setEnableDecoderFallback(true)
                forceDisableMediaCodecAsynchronousQueueing()
            }
    private val trackSelector = DefaultTrackSelector(g.context)
    val ready = CompletableDeferred<Unit>()
    @Volatile private var googleVideoIpFamily = 0
    // googlevideo throttles plain GETs without a Range header to ~30 KiB/s, so attach bytes=0- when exoplayer omits it
    private val httpSource =
        OkHttpDataSource.Factory(
            g.online.http
                .newBuilder()
                .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
                .dns(dev.sillyplayer.online.GoogleVideoFamilyDns { googleVideoIpFamily })
                .addInterceptor { chain ->
                    val req = chain.request()
                    val host = req.url.host.lowercase()
                    val path = req.url.encodedPath
                    val isProgressiveGoogleVideo =
                        (host == "googlevideo.com" || host.endsWith(".googlevideo.com")) &&
                            host != "manifest.googlevideo.com" &&
                            path.contains("/videoplayback") &&
                            !path.contains("/sq/")
                    val needsRange =
                        req.method == "GET" &&
                            req.header("Range") == null &&
                            isProgressiveGoogleVideo
                    chain.proceed(
                        if (needsRange) req.newBuilder().header("Range", "bytes=0-").build()
                        else req
                    )
                }
                .build()
        )
    private var onlineHeaders: Map<String, String> = emptyMap()
    private var onlineMime: String? = null
    val player =
        ExoPlayer.Builder(g.context, renderers)
            .setTrackSelector(trackSelector)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(g.context, httpSource))
                    .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(1))
            )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(2500, 30000, 200, 500)
                    .setBackBuffer(3000, false)
                    .setTargetBufferBytes(8 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
    val state = MutableStateFlow(PlaybackState())
    val progress = MutableStateFlow(PlaybackProgress())
    val activeOutputRoute = MutableStateFlow("speaker")
    val activeOutputDeviceName = MutableStateFlow("")
    private val audioManager = g.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var deviceCallback: AudioDeviceCallback? = null

    fun previewEq(settings: EqSettings) { eq.settings.set(settings) }

    private fun detectOutputInfo(): Pair<String, String> {
        val am = audioManager ?: return "speaker" to ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "speaker" to ""
        val devices = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return "speaker" to ""
        fun cleanName(raw: CharSequence?): String {
            val s = raw?.toString()?.trim().orEmpty()
            if (s.length < 3) return ""
            val lower = s.lowercase()
            if (lower in setOf("android", "phone", "speaker", "speakers", "headset", "headphones", "usb audio", "bluetooth", Build.MODEL.lowercase()))
                return ""
            return s
        }
        val bt = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        if (bt != null) return "bluetooth" to cleanName(bt.productName)
        val usb = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
        if (usb != null) return "usb" to cleanName(usb.productName)
        val wired = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }
        if (wired != null) return "wired" to cleanName(wired.productName)
        return "speaker" to ""
    }

    private fun applyDeviceRouteProfile(info: Pair<String, String>) {
        val (route, devName) = info
        activeOutputDeviceName.value = devName
        if (activeOutputRoute.value == route) return
        activeOutputRoute.value = route
        val profile = g.prefs.state.value.deviceEqProfiles[route] ?: return
        scope.launch { g.prefs.update { it.withEqSettings(profile.toEqSettings(), profile.preset) } }
    }
    private var local = QueueState()
    private var online: Track? = null
    private var onlinePosition = 0L
    private var owner = "music"
    private var master = 100f
    private var onlineVolume = 100f
    private var mode = 0
    private var requestedMode: Int? = null
    private var changingQueue = false
    private var upcoming = emptyList<QueueEntry>()
    private var viewEntries: List<QueueEntry>? = null
    private var viewShuffle: List<String>? = null
    private var viewIndex = -1
    private var viewMode = -1
    private var viewOwner = ""
    private var lastPlayerShuffle: ShuffleOrder? = null
    private var fade: Job? = null
    private var fadeGain = 1f
    private var transitionGain = 1f
    private var transitionFadeJob: Job? = null
    private var transitionFadeOutJob: Job? = null
    private var fadeOutScheduledFor: String? = null
    private var crossfadeMs = 0
    private var replayGainMode = "off"
    private var replayGainMultiplier = 1f
    private val replayGainCache = android.util.LruCache<String, Pair<Float, Float>>(64)
    private var replayGainJob: Job? = null
    private var smartShuffle = false
    @Volatile private var lastPlayedByTrack: Map<String, Long> = emptyMap()
    @Volatile private var lastPlayedLoaded = false
    private val lastPlayedMutex = Mutex()

    private suspend fun ensureLastPlayedLoaded() {
        if (lastPlayedLoaded) return
        lastPlayedMutex.withLock {
            if (lastPlayedLoaded) return
            lastPlayedByTrack = withContext(Dispatchers.IO) {
                g.dao.trackLastPlayed().associate { it.track to it.lastPlayed }
            }
            lastPlayedLoaded = true
        }
    }
    private var duckAudio = true
    private var previewGain: Pair<String, Float>? = null
    private var sleepFired = 0L
    private var playSession: Play? = null
    private var nowPlayingSentFor = ""
    private var scrobbledSessionId = ""
    private var repairedAttemptTrackId = ""
    private var decoderRecoveryTrackId = ""
    private var decoderRecoveryAttempts = 0
    private var onlineRecoveryTrackId = ""
    private var onlineRecoveryAttempts = 0
    private var onlineRecoveryJob: Job? = null
    private var onlineLoadWatchdog: Job? = null
    private var sessionOccurrence: String? = null
    private var counted = 0L
    private data class PlaybackPrefsSnapshot(
        val master: Float,
        val onlineVolume: Float,
        val sleepEnd: Long,
        val mode: Int,
        val smartShuffle: Boolean,
        val excludedShuffleTracks: List<String>,
        val excludedShuffleArtists: List<String>,
        val crossfadeMs: Int,
        val replayGainMode: String,
        val duckAudio: Boolean,
        val eqSettings: EqSettings,
    )

    private var lastPlaybackPrefs: PlaybackPrefsSnapshot? = null
    private var persistedEntries: List<QueueEntry>? = null
    private var persistedShuffle: List<String>? = null
    private var persistedIndex = -1
    private var persistedContext = ""
    private var lastTick = SystemClock.elapsedRealtime()
    private var lastPositionSave = SystemClock.elapsedRealtime()
    private var lastListeningFlush = SystemClock.elapsedRealtime()
    private var listeningRunning = false
    private val advancing = MutableStateFlow(false)
    private var sleepJob: Job? = null
    private var scheduledSleep = 0L
    private var pendingSave: Job? = null
    private var countedQualified = false
    private var prefsMaster = 100f
    private var prefsOnline = 100f
    private var pendingSelectFadeIn = false
    private var awaitingFadeInStart = false

    init {
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (owner == "music") {
                        local = local.copy(index = player.currentMediaItemIndex.coerceAtLeast(0))
                        // skip excluded songs when auto-advancing in Smart Shuffle if eligible tracks exist
                        if (mode == 2 && smartShuffle && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            val curEntry = local.entries.getOrNull(local.index)
                            if (curEntry != null && isSmartShuffleExcluded(curEntry.track)) {
                                val firstEligible = local.entries.indexOfFirst { !isSmartShuffleExcluded(it.track) }
                                if (firstEligible >= 0) {
                                    changingQueue = true
                                    try {
                                        val candidateOrder = buildShuffleOrder(local.shuffleOrder, local.index)
                                        val jumpId = candidateOrder.drop(1).firstOrNull { id ->
                                            local.entries.firstOrNull { it.id == id }?.let { !isSmartShuffleExcluded(it.track) } == true
                                        }
                                        val jumpIdx = local.entries.indexOfFirst { it.id == jumpId }.takeIf { it >= 0 } ?: firstEligible
                                        // anchor the reshuffled order on the chosen eligible song instead of the excluded one
                                        val nextOrder = buildShuffleOrder(local.shuffleOrder, jumpIdx)
                                        applyShuffleOrder(nextOrder)
                                        local = local.copy(index = jumpIdx)
                                        player.seekTo(jumpIdx, 0L)
                                    } finally {
                                        changingQueue = false
                                    }
                                    save()
                                    // let the SEEK transition callback handle listening, fades, and publish once
                                    return
                                }
                            }
                        }
                        if (
                            playSession == null ||
                                sessionOccurrence != mediaItem?.mediaId ||
                                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                        )
                            startListening()
                        val selectFade = pendingSelectFadeIn
                        pendingSelectFadeIn = false
                        val isAutoOrRepeat =
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                        // hold gain at 0 until ExoPlayer actually outputs audio so seek/buffering never blasts full volume
                        if (
                            shouldHoldTransitionFadeIn(
                                crossfadeMs,
                                selectFade,
                                awaitingFadeInStart,
                                player.playWhenReady,
                                isAutoOrRepeat,
                            )
                        ) {
                            transitionFadeJob?.cancel()
                            transitionFadeJob = null
                            transitionGain = 0f
                            writeVolume()
                            if (player.isPlaying) {
                                awaitingFadeInStart = false
                                startTransitionFadeIn()
                            } else {
                                awaitingFadeInStart = true
                            }
                        } else {
                            resetTransitionFade()
                        }
                        scheduleTransitionFadeOut(force = true)
                    }
                    applyTrack()
                    refreshQueueOrder()
                    updateTransitionBoundary()
                    publish()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && owner == "music") {
                        val index = if (mode == 1) player.currentMediaItemIndex else resolveNextMusicIndex()
                        if (mode == 1) {
                            // start a fresh play session and scrobble cycle for crossfade repeat-one loops
                            accountListening()
                            flushListening(false)
                            playSession = null
                        }
                        if (index in local.entries.indices) selectMusic(index, 0, true, fadeIn = crossfadeMs > 0)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState != Player.STATE_BUFFERING) {
                        onlineLoadWatchdog?.cancel()
                        onlineLoadWatchdog = null
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    accountListening()
                    listeningRunning = isPlaying && owner == "music"
                    advancing.value = isPlaying
                    if (isPlaying) {
                        onlineLoadWatchdog?.cancel()
                        onlineLoadWatchdog = null
                        maybeNotifyNowPlaying()
                        decoderRecoveryAttempts = 0
                        if (owner == "online") {
                            onlineRecoveryAttempts = 0
                        }
                        if (state.value.error.isNotBlank()) publish(clearError = true)
                        if (owner == "music" && awaitingFadeInStart && crossfadeMs > 0) {
                            awaitingFadeInStart = false
                            startTransitionFadeIn()
                        }
                        scheduleTransitionFadeOut(force = true)
                    } else {
                        transitionFadeOutJob?.cancel()
                        transitionFadeOutJob = null
                        fadeOutScheduledFor = null
                    }
                    if (!isPlaying) checkpoint()
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    if (owner == "music" && !changingQueue && events.containsAny(Player.EVENT_TIMELINE_CHANGED,
                            Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                            Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                        val actualMode = if (player.repeatMode == Player.REPEAT_MODE_ONE) 1 else if (player.shuffleModeEnabled) 2 else 0
                        if (actualMode != mode && requestedMode == null) {
                            mode = actualMode
                            g.task { g.prefs.update { it.copy(mode = actualMode) } }
                        }
                        if (refreshQueueOrder() && ready.isCompleted) save()
                    }
                    if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) {
                        scheduleTransitionFadeOut()
                    }
                    updateTransitionBoundary()
                    publish()
                }

                override fun onPlayerError(error: PlaybackException) {
                    onlineLoadWatchdog?.cancel()
                    onlineLoadWatchdog = null
                    val diagnostic = playbackDiagnostic(error.errorCodeName, error)
                    android.util.Log.e("SillyPlayer", diagnostic)
                    g.playbackError.value = diagnostic
                    g.task {
                        g.errorLog.record("playback/${error.errorCode}", error)
                        java.io
                            .File(g.context.filesDir, "last-playback-error.txt")
                            .writeText(diagnostic)
                    }
                    val cause = generateSequence<Throwable>(error) { it.cause }.take(8).last()
                    val activeOnline = if (owner == "online") online else null
                    if (activeOnline != null) {
                        val resumePos = player.currentPosition.coerceAtLeast(onlinePosition)
                        onlinePosition = resumePos
                        if (onlineRecoveryTrackId != activeOnline.id) {
                            onlineRecoveryTrackId = activeOnline.id
                            onlineRecoveryAttempts = 0
                        }
                        val recoverable =
                            activeOnline.sourceProvider != "direct" &&
                                (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                                    error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
                                    cause is java.io.IOException)
                        if (recoverable && onlineRecoveryAttempts < 2) {
                            // auto-refresh expired or interrupted stream urls so long background podcasts keep playing
                            onlineRecoveryAttempts++
                            val attempt = onlineRecoveryAttempts
                            val trackId = activeOnline.id
                            onlineRecoveryJob?.cancel()
                            onlineRecoveryJob =
                                scope.launch {
                                    // evictAll closes sockets synchronously, so keep it off the main thread
                                    withContext(Dispatchers.IO) { g.online.http.connectionPool.evictAll() }
                                    delay(if (attempt == 1) 400L else 2000L)
                                    if (owner == "online" && online?.id == trackId) {
                                        g.online.refreshActiveStream(resumePos, skipInnerTube = attempt >= 2)
                                    }
                                }
                            return
                        }
                    }
                    val active = if (owner == "music") currentTrack() else null
                    val isCodecError =
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                            cause is IllegalStateException
                    if (isCodecError && active != null) {
                        if (decoderRecoveryTrackId != active.id) {
                            decoderRecoveryTrackId = active.id
                            decoderRecoveryAttempts = 0
                        }
                        if (decoderRecoveryAttempts < 1) {
                            // android MediaCodec instances like c2.android.opus.decoder can be reclaimed under resource pressure; stop+reprepare allocates a fresh codec cleanly
                            decoderRecoveryAttempts++
                            val resumePos = player.currentPosition.coerceAtLeast(0L)
                            val mediaIndex = player.currentMediaItemIndex
                            player.stop()
                            if (mediaIndex in local.entries.indices) player.seekTo(mediaIndex, resumePos)
                            player.prepare()
                            player.playWhenReady = true
                            publish(clearError = true)
                            return
                        }
                    }
                    val isSafMissing =
                        active != null &&
                            (cause is IllegalArgumentException ||
                                cause is java.io.FileNotFoundException ||
                                cause is SecurityException)
                    if (isSafMissing && active != null && repairedAttemptTrackId != active.id) {
                        repairedAttemptTrackId = active.id
                        scope.launch {
                            val repaired = withContext(Dispatchers.IO) { g.library.repairTrackUri(active.id) }
                            if (repaired != null && repaired.uri != active.uri && owner == "music" && currentTrack()?.id == active.id) {
                                restoreLocal(true)
                            } else {
                                g.message.value =
                                    "Audio file not found for \"${active.title}\". Locate it in Settings → Library & Storage or rescan."
                                publish("Audio file not found: ${active.title}")
                            }
                        }
                        return
                    }
                    val shortSummary =
                        if (isSafMissing && active != null)
                            "Audio file not found for \"${active.title}\". Locate it in Settings → Library & Storage or rescan."
                        else
                            "Playback: ${error.errorCodeName} · ${cause.javaClass.simpleName}: ${cause.message.orEmpty().take(120)}"
                    g.message.value = shortSummary
                    // keep full stack trace in Diagnostics (g.playbackError), never dump raw traces into the player screen
                    publish(shortSummary)
                }
            }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioManager != null) {
            val initial = detectOutputInfo()
            activeOutputRoute.value = initial.first
            activeOutputDeviceName.value = initial.second
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = applyDeviceRouteProfile(detectOutputInfo())
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = applyDeviceRouteProfile(detectOutputInfo())
            }
            deviceCallback = cb
            runCatching { audioManager?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper())) }
        }
        scope.launch {
            g.prefs.state.collect { p ->
                val eqCfg = p.toEqSettings()
                val playbackPrefs = PlaybackPrefsSnapshot(
                    p.master, p.onlineVolume, p.sleepEnd, p.mode, p.smartShuffle,
                    p.excludedShuffleTracks, p.excludedShuffleArtists, p.crossfadeMs, p.replayGainMode, p.duckAudio, eqCfg,
                )
                // skip prefs updates that only touched queue or visual settings so playback state doesn't churn
                if (playbackPrefs == lastPlaybackPrefs) return@collect
                lastPlaybackPrefs = playbackPrefs
                if (p.master != prefsMaster) {
                    master = p.master
                    prefsMaster = p.master
                }
                if (p.onlineVolume != prefsOnline) {
                    onlineVolume = p.onlineVolume
                    prefsOnline = p.onlineVolume
                }
                if (scheduledSleep != p.sleepEnd) {
                    scheduledSleep = p.sleepEnd
                    sleepJob?.cancel()
                    sleepJob = if (p.sleepEnd > 0) scope.launch {
                        delay((p.sleepEnd - System.currentTimeMillis()).coerceAtLeast(0))
                        if (g.prefs.state.value.sleepEnd == p.sleepEnd && sleepFired != p.sleepEnd) {
                            sleepFired = p.sleepEnd
                            pause()
                            sleep(0)
                        }
                    } else null
                }
                if (requestedMode == p.mode) requestedMode = null
                val nextExclTracks = p.excludedShuffleTracks.toSet()
                val nextExclArtists = p.excludedShuffleArtists.toSet()
                val smartChanged = smartShuffle != p.smartShuffle || excludedShuffleTracks != nextExclTracks || excludedShuffleArtists != nextExclArtists
                smartShuffle = p.smartShuffle
                excludedShuffleTracks = nextExclTracks
                excludedShuffleArtists = nextExclArtists
                excludedArtistsLower = nextExclArtists.flatMap { splitArtists(it) }.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                if (smartShuffle) ensureLastPlayedLoaded()
                applyPlaybackMode(requestedMode ?: p.mode)
                if (smartChanged && mode == 2 && local.entries.size > 1) {
                    val previous = upcomingPlaybackQueue(local.entries, local.index, mode, local.shuffleOrder).map { it.id }
                    changingQueue = true
                    try {
                        applyShuffleOrder(buildShuffleOrder(previous))
                    } finally { changingQueue = false }
                    refreshQueueOrder()
                    save()
                } else if (smartChanged) {
                    refreshQueueOrder()
                }
                val newCrossfade = p.crossfadeMs.coerceIn(0, 8000)
                if (newCrossfade != crossfadeMs) {
                    crossfadeMs = newCrossfade
                    if (crossfadeMs == 0) resetTransitionFade()
                    else scheduleTransitionFadeOut(force = true)
                }
                val newRg = if (p.replayGainMode == "track" || p.replayGainMode == "album") p.replayGainMode else "off"
                if (newRg != replayGainMode) {
                    replayGainMode = newRg
                    refreshReplayGain(currentTrack())
                }
                if (duckAudio != p.duckAudio) {
                    duckAudio = p.duckAudio
                    // Media3 ducks AUDIO_CONTENT_TYPE_MUSIC on transient notifications and pauses AUDIO_CONTENT_TYPE_SPEECH instead of ducking
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(
                                if (duckAudio) C.AUDIO_CONTENT_TYPE_MUSIC
                                else C.AUDIO_CONTENT_TYPE_SPEECH
                            )
                            .build(),
                        true,
                    )
                }
                eq.settings.set(eqCfg)
                writeVolume()
                publish()
            }
        }
        scope.launch {
            try {
                val p = g.prefs.loaded.await()
                val indexed =
                    withContext(Dispatchers.IO) {
                        p.queue.entries.map { it.trackId }.distinct().chunked(400)
                            .flatMap { g.dao.tracksByIds(it) }.associateBy { it.id }
                    }
                // sync smart shuffle flags before restoring the persisted queue so cold start never misses exclusions
                smartShuffle = p.smartShuffle
                excludedShuffleTracks = p.excludedShuffleTracks.toSet()
                excludedShuffleArtists = p.excludedShuffleArtists.toSet()
                excludedArtistsLower = excludedShuffleArtists.flatMap { splitArtists(it) }.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                if (smartShuffle) ensureLastPlayedLoaded()
                // a user selection made during disk loading takes precedence over saved playback
                if (local.entries.isEmpty()) {
                    val restored = restoreQueue(p.queue, indexed)
                    val prebuilt = withContext(Dispatchers.Default) { restored.entries.map(::item) }
                    if (local.entries.isEmpty()) {
                        local = restored.copy(position = g.prefs.loadPosition(restored))
                        persistedEntries = local.entries
                        persistedShuffle = local.shuffleOrder
                        persistedIndex = local.index
                        persistedContext = local.context
                        restoreLocal(false, prebuilt)
                    }
                }
                ready.complete(Unit)
            } catch (e: Exception) {
                ready.completeExceptionally(e)
                g.message.value = "Could not restore playback: ${e.message}"
                return@launch
            }
            combine(advancing, g.foreground) { playing, visible -> playing to visible }
                .distinctUntilChanged()
                .collectLatest { (playing, visible) ->
                    if (!playing) return@collectLatest
                    while (isActive) {
                        delay(playbackTickIntervalMs(playing, visible) ?: return@collectLatest)
                        tick()
                    }
                }
        }
    }

    private var excludedShuffleTracks: Set<String> = emptySet()
    private var excludedShuffleArtists: Set<String> = emptySet()
    private var excludedArtistsLower: Set<String> = emptySet()
    private var viewSmartShuffle = false
    private var viewExcludedTracks: Set<String> = emptySet()
    private var viewExcludedArtists: Set<String> = emptySet()

    private fun isSmartShuffleExcluded(track: Track) =
        (excludedShuffleTracks.isNotEmpty() || excludedArtistsLower.isNotEmpty()) &&
            isExcludedFromSmartShuffle(track, excludedShuffleTracks, excludedArtistsLower)

    private fun resolveNextMusicIndex(): Int {
        if (local.entries.isEmpty()) return -1
        if (mode == 2 && smartShuffle && (excludedShuffleTracks.isNotEmpty() || excludedArtistsLower.isNotEmpty())) {
            val curIdx = player.currentMediaItemIndex.takeIf { it in local.entries.indices } ?: local.index.coerceIn(local.entries.indices)
            val (target, needsReshuffle) =
                smartShuffleStepTarget(local.entries, curIdx, local.shuffleOrder, forward = true, isExcluded = ::isSmartShuffleExcluded)
            if (needsReshuffle) {
                var jumpIdx = -1
                changingQueue = true
                try {
                    val candidateOrder = buildShuffleOrder(local.shuffleOrder, curIdx)
                    val jumpId = candidateOrder.drop(1).firstOrNull { id ->
                        local.entries.firstOrNull { it.id == id }?.let { !isSmartShuffleExcluded(it.track) } == true
                    }
                    jumpIdx = local.entries.indexOfFirst { it.id == jumpId }.takeIf { it >= 0 } ?: target
                    val nextOrder = buildShuffleOrder(local.shuffleOrder, jumpIdx)
                    applyShuffleOrder(nextOrder)
                    local = local.copy(index = curIdx)
                } finally { changingQueue = false }
                save()
                if (jumpIdx in local.entries.indices) return jumpIdx
            }
            if (target in local.entries.indices) return target
        }
        return player.nextMediaItemIndex.takeIf { it >= 0 } ?: 0
    }

    private fun resolvePreviousMusicIndex(): Int {
        if (local.entries.isEmpty()) return -1
        if (mode == 2 && smartShuffle && (excludedShuffleTracks.isNotEmpty() || excludedArtistsLower.isNotEmpty())) {
            val curIdx = player.currentMediaItemIndex.takeIf { it in local.entries.indices } ?: local.index.coerceIn(local.entries.indices)
            val (target, _) =
                smartShuffleStepTarget(local.entries, curIdx, local.shuffleOrder, forward = false, isExcluded = ::isSmartShuffleExcluded)
            if (target in local.entries.indices) return target
        }
        return player.previousMediaItemIndex.takeIf { it >= 0 } ?: player.currentMediaItemIndex
    }

    private fun buildShuffleOrder(previous: List<String>, anchorIndex: Int = local.index): List<String> =
        if (smartShuffle) smartShuffledQueueOrder(
            local.entries,
            anchorIndex,
            previous,
            lastPlayedByTrack,
            excludedTrackIds = excludedShuffleTracks,
            excludedArtists = excludedShuffleArtists,
        )
        else shuffledQueueOrder(local.entries, anchorIndex, previous)

    private fun applyPlaybackMode(value: Int, preserveShuffle: Boolean = false) {
        val wasShuffle = player.shuffleModeEnabled
        mode = value.coerceIn(0, 2)
        if (owner != "music") {
            refreshQueueOrder()
            return
        }
        val repeat = if (mode == 1) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_ALL
        changingQueue = true
        try {
            if (mode == 2 && !wasShuffle && !preserveShuffle) {
                val previous = upcomingPlaybackQueue(local.entries, local.index, 0, local.shuffleOrder).map { it.id }
                applyShuffleOrder(buildShuffleOrder(previous))
            }
            if (player.repeatMode != repeat) player.repeatMode = repeat
            // repeat-one changes only end-of-song behavior, preserving the visible order
            if (mode != 1 && player.shuffleModeEnabled != (mode == 2)) player.shuffleModeEnabled = mode == 2
        } finally { changingQueue = false }
        refreshQueueOrder()
        updateTransitionBoundary()
    }

    private fun applyShuffleOrder(ids: List<String>) {
        if (ids.isEmpty() || local.entries.isEmpty()) return
        val order = normalizedQueueShuffle(ids, local.entries)
        local = local.copy(shuffleOrder = order)
        if (owner == "music" && player.mediaItemCount == local.entries.size) {
            val indices = local.entries.withIndex().associate { it.value.id to it.index }
            player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.map { indices.getValue(it) }.toIntArray(), Random.nextLong()))
        }
    }

    // rebuild only after mode, timeline, occurrence, or queue data changes
    private fun refreshQueueOrder(): Boolean {
        if (changingQueue) return false
        val activeOrder = if (owner == "music" && player.mediaItemCount == local.entries.size) player.shuffleOrder else null
        var orderChanged = false
        if (activeOrder != null && (activeOrder !== lastPlayerShuffle || local.entries !== viewEntries)) {
            val ids = ArrayList<String>(local.entries.size)
            val visited = BooleanArray(local.entries.size)
            var index = activeOrder.firstIndex
            while (index in local.entries.indices && !visited[index]) {
                visited[index] = true
                ids += local.entries[index].id
                index = activeOrder.getNextIndex(index)
            }
            if (ids.size == local.entries.size && ids != local.shuffleOrder) {
                local = local.copy(shuffleOrder = ids)
                orderChanged = true
            }
        }
        lastPlayerShuffle = activeOrder
        if (local.entries !== viewEntries || local.shuffleOrder !== viewShuffle ||
            local.index != viewIndex || mode != viewMode || owner != viewOwner ||
            smartShuffle != viewSmartShuffle || excludedShuffleTracks != viewExcludedTracks ||
            excludedShuffleArtists != viewExcludedArtists) {
            val queueMode = if (mode == 1 && player.shuffleModeEnabled) 2 else mode
            upcoming = visibleUpcomingPlaybackQueue(
                local.entries, local.index, queueMode, local.shuffleOrder, smartShuffle, ::isSmartShuffleExcluded
            )
            viewEntries = local.entries
            viewShuffle = local.shuffleOrder
            viewIndex = local.index
            viewMode = mode
            viewOwner = owner
            viewSmartShuffle = smartShuffle
            viewExcludedTracks = excludedShuffleTracks
            viewExcludedArtists = excludedShuffleArtists
        }
        return orderChanged
    }

    private fun currentTrack(): Track? {
        val item = player.currentMediaItem ?: return null
        return if (owner == "music")
            local.entries.getOrNull(player.currentMediaItemIndex)
                ?.takeIf { it.id == item.mediaId }?.track
                ?: local.entries.firstOrNull { it.id == item.mediaId }?.track
                ?: item.localConfiguration?.tag as? Track
        else online
    }

    private fun item(entry: QueueEntry): MediaItem =
        MediaItem.Builder()
            .setMediaId(entry.id)
            .setUri(entry.track.uri)
            .setTag(entry.track)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(entry.track.title.ifBlank { "Unknown Title" })
                    .setDisplayTitle(entry.track.title.ifBlank { "Unknown Title" })
                    .setSubtitle(entry.track.artist)
                    .setArtist(entry.track.artist)
                    .setAlbumTitle(entry.track.album)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setArtworkUri(
                        entry.track.art
                            .takeIf { it.isNotBlank() }
                            ?.let { if (it.startsWith("/")) android.net.Uri.fromFile(java.io.File(it)) else android.net.Uri.parse(it) }
                    )
                    .setExtras(Bundle().apply { putString("trackId", entry.track.id) })
                    .build()
            )
            .build()

    private fun writeVolume(trackOverride: Track? = null) {
        val active = trackOverride ?: currentTrack()
        val gain =
            songOutputGain(
                if (owner == "music") master else onlineVolume,
                previewGain?.takeIf { it.first == active?.id }?.second
                    ?: active?.volumePercent
                    ?: 100f,
            )
        // scale total gain before splitting into pcm boost + exoplayer volume so fades stay smooth above 100%
        val rg = if (owner == "music" && replayGainMode != "off") replayGainMultiplier else 1f
        val output = (gain * rg * fadeGain * transitionGain).coerceAtLeast(0f)
        eq.signalGain = output.coerceAtLeast(1f)
        player.volume = output.coerceAtMost(1f)
    }

    private fun refreshReplayGain(track: Track?) {
        replayGainJob?.cancel()
        if (owner != "music" || replayGainMode == "off" || track == null || track.uri.isBlank()) {
            if (replayGainMultiplier != 1f) {
                replayGainMultiplier = 1f
                writeVolume(track)
            }
            return
        }
        val cached = replayGainCache.get(track.id)
        if (cached != null) {
            val db = if (replayGainMode == "album" && cached.second != 0f) cached.second else cached.first
            replayGainMultiplier = Math.pow(10.0, db.toDouble() / 20.0).toFloat().coerceIn(0.1f, 2.5f)
            writeVolume(track)
            return
        }
        replayGainMultiplier = 1f
        writeVolume(track)
        replayGainJob =
            scope.launch {
                val pair =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            g.context.contentResolver.openFileDescriptor(android.net.Uri.parse(track.uri), "r")?.use { pfd ->
                                val raw = NativeMedia.tags(pfd.fd, track.fileName.ifBlank { "audio" })
                                val obj = JsonCodec.parseToJsonElement(raw).jsonObject
                                val tDb = obj["rgTrackDb"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                                val aDb = obj["rgAlbumDb"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
                                tDb to aDb
                            }
                        }.getOrNull() ?: (0f to 0f)
                    }
                replayGainCache.put(track.id, pair)
                if (currentTrack()?.id == track.id && replayGainMode != "off") {
                    val db = if (replayGainMode == "album" && pair.second != 0f) pair.second else pair.first
                    replayGainMultiplier = Math.pow(10.0, db.toDouble() / 20.0).toFloat().coerceIn(0.1f, 2.5f)
                    writeVolume(track)
                }
            }
    }

    private fun resetTransitionFade() {
        pendingSelectFadeIn = false
        awaitingFadeInStart = false
        transitionFadeJob?.cancel()
        transitionFadeJob = null
        transitionFadeOutJob?.cancel()
        transitionFadeOutJob = null
        fadeOutScheduledFor = null
        if (transitionGain != 1f) {
            transitionGain = 1f
            writeVolume()
        }
    }

    private fun startTransitionFadeIn() {
        val halfFade = (crossfadeMs / 2).coerceIn(250, 4000)
        transitionFadeJob?.cancel()
        transitionGain = 0f
        writeVolume()
        transitionFadeJob =
            scope.launch {
                val start = SystemClock.elapsedRealtime()
                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - start
                    // use perceptual curve so fade-in starts gentle instead of snapping loud
                    transitionGain = perceptualFadeGain(elapsed.toFloat() / halfFade)
                    writeVolume()
                    if (elapsed >= halfFade) break
                    delay(20)
                }
                transitionGain = 1f
                transitionFadeJob = null
                writeVolume()
            }
    }

    // schedule a dedicated 20ms fade-out coroutine instead of relying on the 250ms/15s background tick loop
    private fun scheduleTransitionFadeOut(force: Boolean = false) {
        if (owner != "music" || crossfadeMs <= 0 || !player.isPlaying) {
            transitionFadeOutJob?.cancel()
            transitionFadeOutJob = null
            fadeOutScheduledFor = null
            return
        }
        val duration = player.duration
        if (duration <= crossfadeMs) return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val speed = player.playbackParameters.speed.coerceIn(0.5f, 2f)
        val key = "$mediaId:$duration:$crossfadeMs:$speed"
        if (!force && fadeOutScheduledFor == key && transitionFadeOutJob?.isActive == true) return
        transitionFadeOutJob?.cancel()
        fadeOutScheduledFor = key
        val halfFade = (crossfadeMs / 2).coerceIn(250, 4000)
        val remainingMediaMs = (duration - player.currentPosition).coerceAtLeast(0L)
        val remainingWallMs = (remainingMediaMs / speed).toLong()
        val waitMs = (remainingWallMs - halfFade).coerceAtLeast(0L)
        transitionFadeOutJob =
            scope.launch {
                if (waitMs > 0L) delay(waitMs)
                while (isActive) {
                    if (owner != "music" || crossfadeMs <= 0 || !player.isPlaying) break
                    if (player.currentMediaItem?.mediaId != mediaId) break
                    val dur = player.duration
                    if (dur <= crossfadeMs) break
                    val curSpeed = player.playbackParameters.speed.coerceIn(0.5f, 2f)
                    val remWall = ((dur - player.currentPosition).coerceAtLeast(0L) / curSpeed)
                    if (remWall > halfFade + 80f) {
                        // user sought backwards or playback stalled; sleep until the fade window again
                        if (transitionFadeJob == null && transitionGain != 1f) {
                            transitionGain = 1f
                            writeVolume()
                        }
                        delay((remWall - halfFade).toLong().coerceAtLeast(24L))
                        continue
                    }
                    transitionFadeJob?.cancel()
                    transitionFadeJob = null
                    // stay at 0f right through track end so the next song never blasts before onMediaItemTransition
                    transitionGain = perceptualFadeGain(remWall / halfFade)
                    writeVolume()
                    if (remWall <= 0f) break
                    delay(20)
                }
                transitionFadeOutJob = null
            }
    }

    private fun updateTransitionFadeOut() {
        if (owner != "music" || crossfadeMs <= 0 || !player.isPlaying) {
            if (
                transitionFadeJob == null &&
                    transitionFadeOutJob == null &&
                    !awaitingFadeInStart &&
                    !pendingSelectFadeIn &&
                    transitionGain != 1f
            )
                resetTransitionFade()
            return
        }
        scheduleTransitionFadeOut()
    }

    private fun applyTrack() {
        val t = currentTrack() ?: return
        applyParameters(t)
        refreshReplayGain(t)
    }

    private fun applyParameters(track: Track) {
        val parameters = PlaybackParameters(track.speed, if (track.nightcore) track.speed else 1f)
        if (player.playbackParameters != parameters) player.playbackParameters = parameters
    }

    // drain the old audio before a different song effect, transition fade, or excluded Smart Shuffle tail can reach the output
    private fun updateTransitionBoundary() {
        val current = currentTrack()
        val next = if (owner == "music" && mode != 1)
            local.entries.getOrNull(player.nextMediaItemIndex)?.track else current
        val nextExcluded =
            owner == "music" && mode == 2 && smartShuffle && next != null &&
                isSmartShuffleExcluded(next) && local.entries.any { !isSmartShuffleExcluded(it.track) }
        player.setPauseAtEndOfMediaItems(
            nextExcluded ||
                (current != null &&
                    next != null &&
                    shouldPauseAtMediaBoundary(
                        owner,
                        crossfadeMs,
                        current.speed,
                        current.nightcore,
                        current.volumePercent,
                        next.speed,
                        next.nightcore,
                        next.volumePercent,
                    ))
        )
    }

    private fun selectMusic(index: Int, position: Long, play: Boolean, fadeIn: Boolean = false) {
        val track = local.entries.getOrNull(index)?.track ?: return
        val prevTrack = currentTrack()
        val targetParams = PlaybackParameters(track.speed, if (track.nightcore) track.speed else 1f)
        val modifierChanged =
            player.playbackParameters != targetParams ||
                (prevTrack != null &&
                    (prevTrack.speed != track.speed ||
                        prevTrack.nightcore != track.nightcore ||
                        prevTrack.volumePercent != track.volumePercent))
        val shouldFadeIn = fadeIn && play && crossfadeMs > 0
        player.pause()
        fade?.cancel()
        fade = null
        fadeGain = 1f
        transitionFadeJob?.cancel()
        transitionFadeJob = null
        transitionFadeOutJob?.cancel()
        transitionFadeOutJob = null
        fadeOutScheduledFor = null
        pendingSelectFadeIn = shouldFadeIn
        awaitingFadeInStart = shouldFadeIn
        transitionGain = if (shouldFadeIn) 0f else 1f
        // stop+prepare flushes SonicAudioProcessor and AudioTrack so fade-in volume 0 applies before the first frame of the next song
        if (modifierChanged || shouldFadeIn) {
            player.stop()
        }
        applyParameters(track)
        writeVolume(track)
        player.seekTo(index, position)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.playWhenReady = play
        updateTransitionBoundary()
        publish(clearError = true)
    }

    private fun publish(error: String = "", clearError: Boolean = false) {
        val t = currentTrack()
        val previous = state.value
        val pos = player.currentPosition.coerceAtLeast(0)
        publishProgress(pos)
        val musicTrack = if (owner == "music") t else local.entries.getOrNull(local.index)?.track
        if (musicTrack?.id != previous.music?.id) {
            g.lyrics.loadForTrack(musicTrack)
        }
        state.value =
            PlaybackState(
                owner,
                t,
                musicTrack,
                online,
                player.isPlaying,
                pos,
                if (owner == "music") pos else local.position,
                if (owner == "online") pos else onlinePosition,
                player.duration.coerceAtLeast(0),
                player.playbackState == Player.STATE_BUFFERING,
                if (clearError) "" else error.ifEmpty { previous.error },
                local.entries,
                local.index,
                local.context,
                g.prefs.state.value.sleepEnd,
                mode,
                upcoming,
            )
    }

    private fun publishProgress(pos: Long = player.currentPosition.coerceAtLeast(0)) {
        progress.value = PlaybackProgress(if (owner == "music") pos else local.position,
            if (owner == "online") pos else onlinePosition)
    }

    private fun resetFade() {
        fade?.cancel()
        fade = null
        fadeGain = 1f
        resetTransitionFade()
        writeVolume()
    }

    fun pause(fading: Boolean = true) {
        // cancel stream-error retry backoff so pausing never auto-resumes playback
        onlineRecoveryJob?.cancel()
        onlineRecoveryJob = null
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        if (fading && g.prefs.state.value.pauseFade && player.isPlaying) {
            if (fade != null) return
            fade =
                scope.launch {
                    val duration = g.prefs.state.value.fadeMs.coerceIn(50, 5000)
                    val start = SystemClock.elapsedRealtime()
                    while (SystemClock.elapsedRealtime() - start < duration) {
                        fadeGain =
                            perceptualFadeGain(1f - (SystemClock.elapsedRealtime() - start).toFloat() / duration)
                        writeVolume()
                        delay(16)
                    }
                    player.pause()
                    fadeGain = 1f
                    fade = null
                    writeVolume()
                    publish()
                }
        } else {
            resetFade()
            player.pause()
            publish()
        }
    }

    fun toggleMusic() {
        if (owner != "music") {
            saveOnline()
            restoreLocal(true)
        } else if (player.playWhenReady && fade == null) pause()
        else {
            // tapping play during a pause fade cancels the fade and resumes right away
            resetFade()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    fun toggleOnline() {
        if (owner != "online") {
            online?.let { startOnline(it, onlinePosition) }
        } else if (player.playWhenReady && fade == null) pause()
        else {
            resetFade()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    fun resumeActive() {
        resetFade()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    fun leaveBrowse() {
        onlineRecoveryJob?.cancel()
        onlineRecoveryJob = null
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        if (owner == "online") pause(false)
    }

    fun exitOnline() {
        onlineRecoveryJob?.cancel()
        onlineRecoveryJob = null
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        if (owner != "online") return
        saveOnline()
        if (local.entries.isNotEmpty()) restoreLocal(false)
        else {
            owner = "music"
            player.stop()
            player.clearMediaItems()
            publish()
        }
    }

    fun toggleActive() {
        if (owner == "online" && online != null) toggleOnline()
        else toggleMusic()
    }

    fun seekRelative(deltaMs: Long) {
        if (owner == "online") {
            val dur = player.duration.takeIf { it > 0L } ?: ((online?.duration ?: 0.0) * 1000).toLong()
            val currentPos = player.currentPosition.coerceAtLeast(0L)
            val target = clampRelativeSeek(currentPos, deltaMs, dur)
            onlinePosition = target
            if (player.duration > 0L || player.isCurrentMediaItemSeekable) player.seekTo(target)
            publish()
        } else {
            if (player.duration <= 0L) return
            seek(clampRelativeSeek(player.currentPosition, deltaMs, player.duration), music = true)
        }
    }

    fun skipNext() {
        if (owner == "online" && online != null) seekRelative(ONLINE_SEEK_STEP_MS)
        else next()
    }

    fun skipPrevious() {
        if (owner == "online" && online != null) seekRelative(-ONLINE_SEEK_STEP_MS)
        else previous()
    }

    private fun saveOnline() {
        if (owner == "online") {
            onlinePosition = player.currentPosition
            player.pause()
        }
    }

    private fun saveLocal() {
        if (owner == "music" && player.mediaItemCount > 0)
            local =
                local.copy(index = player.currentMediaItemIndex, position = player.currentPosition)
    }

    private fun restoreLocal(play: Boolean, precomputedItems: List<MediaItem>? = null) {
        if (local.entries.isEmpty()) return
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        state.value = state.value.copy(error = "")
        // pause callbacks checkpoint the old player queue, retain the requested selection
        val requested = local
        player.pause()
        local = requested
        resetFade()
        owner = "music"
        trackSelector.setParameters(
            trackSelector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
        )
        val index = local.index.coerceIn(local.entries.indices)
        val savedShuffle = local.shuffleOrder
        val targetTrack = local.entries[index].track
        player.stop()
        applyParameters(targetTrack)
        writeVolume(targetTrack)
        changingQueue = true
        try {
            player.setMediaItems(precomputedItems ?: local.entries.map(::item), index, local.position)
            // rebuild Smart Shuffle whenever a fresh queue starts while shuffle is already enabled
            if (savedShuffle.isNotEmpty()) applyShuffleOrder(savedShuffle)
            else if (mode == 2 && local.entries.size > 1) applyShuffleOrder(buildShuffleOrder(emptyList()))
        } finally { changingQueue = false }
        applyPlaybackMode(mode, preserveShuffle = savedShuffle.isNotEmpty() || (mode == 2 && local.entries.size > 1))
        refreshQueueOrder()
        player.prepare()
        updateTransitionBoundary()
        player.playWhenReady = play
        publish()
    }

    fun playTrack(
        track: Track,
        context: List<Track>,
        name: String = "Songs",
        selectedIndex: Int = context.indexOfFirst { it.id == track.id },
        startPositionMs: Long = 0L,
    ) {
        val selection = playableSelection(context, track, selectedIndex)
        if (selection == null) {
            g.message.value = "This song is unavailable or no longer in this playlist"
            return
        }
        val (rows, selected) = selection
        val sameContext = local.context == name && local.entries.map { it.track.id } == rows.map { it.id }
        val same = owner == "music" && currentTrack()?.id == track.id &&
            player.mediaItemCount > 0 && sameContext && local.index == selected
        if (same) {
            if (startPositionMs > 0L) seek(startPositionMs, music = true)
            resetFade()
            player.play()
            return
        }
        val preserved = startPositionMs.coerceAtLeast(0L)
        saveOnline()
        if (!same) flushListening()
        val retained = if (same) player.currentMediaItem?.mediaId else null
        local =
            QueueState(
                rows.mapIndexed { i, row ->
                    QueueEntry(
                        id = if (i == selected && retained != null) retained else uuid(),
                        track = row,
                    )
                },
                selected,
                preserved,
                name,
            )
        restoreLocal(true)
        save()
    }

    fun startOnline(
        track: Track,
        position: Long = 0,
        headers: Map<String, String> = onlineHeaders,
        mime: String? = onlineMime,
    ) {
        onlineHeaders = headers
        onlineMime = mime
        googleVideoIpFamily = dev.sillyplayer.online.extractSignedIpFamily(track.uri)
        httpSource.setDefaultRequestProperties(headers)
        onlineRecoveryJob?.cancel()
        onlineRecoveryJob = null
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        if (onlineRecoveryTrackId != track.id) {
            onlineRecoveryTrackId = track.id
            onlineRecoveryAttempts = 0
        }
        state.value = state.value.copy(error = "")
        saveLocal()
        flushListening()
        resetFade()
        owner = "online"
        online = track
        player.setPauseAtEndOfMediaItems(false)
        player.pause()
        // disable local queue repeat/shuffle so online streams stop cleanly at the end
        changingQueue = true
        try {
            if (player.repeatMode != Player.REPEAT_MODE_OFF) player.repeatMode = Player.REPEAT_MODE_OFF
            if (player.shuffleModeEnabled) player.shuffleModeEnabled = false
        } finally { changingQueue = false }
        applyParameters(track)
        trackSelector.setParameters(
            trackSelector
                .buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, track.sourceProvider != "youtube-video")
        )
        onlinePosition = position
        player.setMediaItem(
            item(QueueEntry(track = track)).buildUpon().setMimeType(mime).build(),
            position,
        )
        player.prepare()
        applyTrack()
        player.play()
        // recover automatically if a googlevideo edge stalls in initial buffering without throwing an error
        onlineLoadWatchdog =
            scope.launch {
                delay(20_000L)
                if (owner != "online" || online?.id != track.id || player.isPlaying ||
                    player.playbackState != Player.STATE_BUFFERING
                ) return@launch
                withContext(Dispatchers.IO) { g.online.http.connectionPool.evictAll() }
                if (owner != "online" || online?.id != track.id || player.isPlaying ||
                    player.playbackState != Player.STATE_BUFFERING
                ) return@launch
                if (track.sourceProvider != "direct" && onlineRecoveryAttempts < 2) {
                    onlineRecoveryAttempts++
                    val attempt = onlineRecoveryAttempts
                    g.online.refreshActiveStream(onlinePosition, skipInnerTube = attempt >= 2)
                } else {
                    player.stop()
                    val msg = "Stream timed out while loading. Tap retry."
                    g.message.value = msg
                    publish(msg)
                }
            }
        refreshQueueOrder()
        publish()
    }

    fun next() {
        if (owner != "music") {
            resetFade()
            restoreLocal(false)
        }
        val next = resolveNextMusicIndex()
        if (next in local.entries.indices) selectMusic(next, 0, true)
    }

    fun previous() {
        if (owner != "music") {
            resetFade()
            restoreLocal(false)
        }
        val previous = if (player.currentPosition > 3000) player.currentMediaItemIndex
            else resolvePreviousMusicIndex()
        if (previous in local.entries.indices) selectMusic(previous, 0, true)
    }

    fun seek(position: Long, music: Boolean = true) {
        if (music != (owner == "music")) {
            val duration =
                ((if (music) local.entries.getOrNull(local.index)?.track?.duration
                else online?.duration) ?: 0.0) * 1000
            if (duration <= 0) return
            val bounded = position.coerceIn(0, duration.toLong())
            if (music) {
                local = local.copy(position = bounded)
                save()
            } else onlinePosition = bounded
            publish()
            return
        }
        if (player.duration <= 0) return
        resetTransitionFade()
        player.seekTo(position.coerceIn(0, player.duration))
        scheduleTransitionFadeOut(force = true)
        publish()
    }

    fun volume(value: Float, online: Boolean = false, persist: Boolean = true) {
        val v = value.coerceIn(0f, 300f)
        if (online) onlineVolume = v else master = v
        writeVolume()
        if (persist)
            g.task {
                g.prefs.update { if (online) it.copy(onlineVolume = v) else it.copy(master = v) }
            }
    }

    fun previewVolume(id: String, percent: Float) {
        previewGain = id to percent
        if (owner == "music" && currentTrack()?.id == id) writeVolume()
    }

    fun previewSpeed(id: String, speed: Float, nightcore: Boolean) {
        if (owner == "music" && currentTrack()?.id == id)
            player.playbackParameters = PlaybackParameters(speed, if (nightcore) speed else 1f)
    }

    fun updateTrack(track: Track) = updateTracks(listOf(track))

    // one queue pass per sync page instead of one full pass for each received song
    fun updateTracks(tracks: kotlin.collections.Collection<Track>) {
        if (tracks.isEmpty()) return
        val byId = tracks.associateBy { it.id }
        if (previewGain?.first in byId) previewGain = null
        var changed = false
        val entries = local.entries.map { entry ->
            val replacement = byId[entry.trackId]
            if (replacement != null && replacement != entry.track) {
                changed = true
                entry.copy(track = replacement)
            } else entry
        }
        if (!changed) return
        local = local.copy(entries = entries)
        if (owner == "music") {
            changingQueue = true
            try {
                entries.forEachIndexed { index, entry ->
                    if (entry.trackId in byId) player.replaceMediaItem(index, item(entry))
                }
            } finally { changingQueue = false }
        }
        refreshQueueOrder()
        if (owner == "music") {
            currentTrack()?.let { track ->
                player.playbackParameters = PlaybackParameters(track.speed, if (track.nightcore) track.speed else 1f)
                writeVolume(track)
            }
            // re-arm modifier boundary pause immediately when speed, nightcore, or volume changes on any queued song
            updateTransitionBoundary()
        }
        publish()
        save()
    }

    fun cycleMode() {
        val next = (mode + 1) % 3
        requestedMode = next
        applyPlaybackMode(next)
        publish()
        save()
        g.task { g.prefs.update { it.copy(mode = next) } }
    }

    fun addQueue(tracks: List<Track>, next: Boolean) {
        if (tracks.isEmpty()) return
        saveLocal()
        val playbackOrder = if (mode == 2)
            upcomingPlaybackQueue(local.entries, local.index, mode, local.shuffleOrder).map { it.id }
            else emptyList()
        val additions = tracks.map { QueueEntry(track = it) }
        val at = (if (next) local.index + 1 else local.entries.size).coerceIn(0, local.entries.size)
        val entries = local.entries.toMutableList().apply { addAll(at, additions) }
        local = local.copy(entries = entries)
        changingQueue = true
        try {
            if (owner == "music") player.addMediaItems(at, additions.map(::item))
            if (mode == 2) {
                val insert = if (next && playbackOrder.isNotEmpty()) 1 else playbackOrder.size
                val shuffled = playbackOrder.toMutableList().apply { addAll(insert, additions.map { it.id }) }
                applyShuffleOrder(shuffled)
            }
        } finally { changingQueue = false }
        refreshQueueOrder()
        publish()
        save()
    }

    fun queuePlay(occurrence: String) = queuePlay(local.entries.indexOfFirst { it.id == occurrence })

    fun removeQueue(occurrence: String) = removeQueue(local.entries.indexOfFirst { it.id == occurrence })

    fun moveUpcomingQueue(occurrence: String, target: String) {
        val fromView = upcoming.indexOfFirst { it.id == occurrence }
        val toView = upcoming.indexOfFirst { it.id == target }
        if (fromView <= 0 || toView <= 0 || fromView == toView) return
        val queueMode = if (mode == 1 && player.shuffleModeEnabled) 2 else mode
        if (queueMode == 2) {
            val order = upcoming.map { it.id }.toMutableList()
            order.add(toView, order.removeAt(fromView))
            applyShuffleOrder(order)
            refreshQueueOrder()
            publish()
            save()
        } else {
            val from = local.entries.indexOfFirst { it.id == occurrence }
            val targetIndex = local.entries.indexOfFirst { it.id == target }
            moveQueue(from, upcomingMoveDestination(from, targetIndex, fromView < toView))
        }
    }

    fun queuePlay(index: Int) {
        if (owner != "music") {
            saveOnline()
            restoreLocal(false)
        }
        if (index !in local.entries.indices) return
        selectMusic(index, 0, true)
    }

    fun removeQueue(index: Int) {
        if (index == local.index) return
        val entries = local.entries.toMutableList()
        if (index !in entries.indices) return
        entries.removeAt(index)
        local =
            local.copy(
                entries = entries,
                index = if (index < local.index) local.index - 1 else local.index,
            )
        if (owner == "music") player.removeMediaItem(index)
        refreshQueueOrder()
        publish()
        save()
    }

    fun moveQueue(from: Int, to: Int) {
        if (from !in local.entries.indices || to !in local.entries.indices) return
        val rows = local.entries.toMutableList()
        val current = rows.getOrNull(local.index)?.id
        rows.add(to, rows.removeAt(from))
        local =
            local.copy(
                entries = rows,
                index = rows.indexOfFirst { it.id == current }.coerceAtLeast(0),
            )
        if (owner == "music") player.moveMediaItem(from, to)
        refreshQueueOrder()
        publish()
        save()
    }

    fun remapTracks(mapping: Map<String, Track>) {
        local =
            local.copy(
                entries =
                    local.entries.map { e ->
                        mapping[e.track.id]?.let { e.copy(track = it, trackId = it.id) } ?: e
                    }
            )
        if (owner == "music")
            for ((index, entry) in local.entries.withIndex()) if (
                index != player.currentMediaItemIndex
            )
                player.replaceMediaItem(index, item(entry))
        playSession = playSession?.let { s -> mapping[s.track]?.let { s.copy(track = it.id) } ?: s }
        refreshQueueOrder()
        publish()
        save()
    }

    fun removeTracks(ids: Set<String>) {
        if (ids.isEmpty()) return
        saveLocal()
        val current = local.entries.getOrNull(local.index)
        if (current?.track?.id !in ids) {
            // batch-remove all matching entries in one pass instead of calling removeQueue() per item
            val kept = ArrayList<QueueEntry>(local.entries.size)
            val removedIndices = ArrayList<Int>()
            var newIndex = local.index
            for ((i, entry) in local.entries.withIndex()) {
                if (entry.track.id in ids) {
                    removedIndices += i
                    if (i < local.index) newIndex--
                } else {
                    kept += entry
                }
            }
            if (removedIndices.isEmpty()) return
            local = local.copy(entries = kept, index = newIndex.coerceAtLeast(0))
            changingQueue = true
            try {
                if (owner == "music") {
                    for (i in removedIndices.asReversed()) {
                        if (i < player.mediaItemCount) player.removeMediaItem(i)
                    }
                }
            } finally {
                changingQueue = false
            }
            refreshQueueOrder()
            publish()
            save()
            return
        }
        flushListening()
        val rows = local.entries.filter { it.track.id !in ids }
        val index = local.index.coerceAtMost((rows.size - 1).coerceAtLeast(0))
        val playing = player.playWhenReady
        local = local.copy(entries = rows, index = index, position = 0)
        if (owner == "music") {
            if (rows.isEmpty()) {
                player.stop()
                player.clearMediaItems()
            } else restoreLocal(playing)
        }
        refreshQueueOrder()
        publish()
        save()
    }

    fun clearUpcoming() {
        if (local.entries.size <= 1) return
        saveLocal()
        val currentIndex = local.index.coerceIn(local.entries.indices)
        val current = local.entries[currentIndex]
        local = local.copy(entries = listOf(current), index = 0, shuffleOrder = listOf(current.id))
        changingQueue = true
        try {
            if (owner == "music") {
                if (player.mediaItemCount > currentIndex + 1) player.removeMediaItems(currentIndex + 1, player.mediaItemCount)
                if (currentIndex > 0) player.removeMediaItems(0, currentIndex)
            }
        } finally { changingQueue = false }
        refreshQueueOrder()
        publish()
        save()
    }

    fun sleep(minutes: Int) {
        g.task {
            g.prefs.update {
                it.copy(
                    sleepEnd =
                        if (minutes <= 0) 0
                        else System.currentTimeMillis() + minutes.coerceIn(1, 1440) * 60000L
                )
            }
        }
    }

    private fun hasStructuralQueueChange(): Boolean =
        local.entries !== persistedEntries ||
            local.shuffleOrder !== persistedShuffle ||
            local.index != persistedIndex ||
            local.context != persistedContext

    private fun savePositionOnly() {
        saveLocal()
        val entryId = local.entries.getOrNull(local.index)?.id.orEmpty()
        g.prefs.savePosition(entryId, local.index, local.position)
    }

    private fun save() {
        saveLocal()
        val snapshot = local
        val entryId = snapshot.entries.getOrNull(snapshot.index)?.id.orEmpty()
        g.prefs.savePosition(entryId, snapshot.index, snapshot.position)
        if (!hasStructuralQueueChange()) return
        persistedEntries = snapshot.entries
        persistedShuffle = snapshot.shuffleOrder
        persistedIndex = snapshot.index
        persistedContext = snapshot.context
        pendingSave?.cancel()
        pendingSave = g.scope.launch {
            delay(250)
            if (!g.resetting.value) {
                // use the latest playback position so seeks or pauses within 250ms are never reverted
                val latestPos = local.position
                val toSave = if (snapshot.index == local.index) snapshot.copy(position = latestPos) else snapshot
                g.prefs.update { it.copy(queue = toSave) }
            }
        }
    }

    // flush on pause/backgrounding; periodic checkpoints run only during playback
    fun checkpoint() {
        if (!ready.isCompleted || ready.isCancelled) return
        accountListening()
        flushListening(false)
        save()
    }

    private fun trackDurationSec(t: Track) =
        if (t.duration > 0.0) t.duration.toInt()
        else (player.duration.coerceAtLeast(0L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun maybeNotifyNowPlaying() {
        if (!player.isPlaying || g.prefs.state.value.privateMode) return
        val t = currentTrack() ?: return
        val key = if (owner == "music") (sessionOccurrence ?: t.id) else "online:${t.id}"
        if (key.isEmpty() || key == nowPlayingSentFor) return
        nowPlayingSentFor = key
        val durSec = trackDurationSec(t)
        g.task { g.scrobbler.notifyNowPlaying(t.title, t.artist, t.album, durSec) }
    }

    private fun startListening() {
        flushListening()
        sessionOccurrence = player.currentMediaItem?.mediaId
        nowPlayingSentFor = ""
        val t = currentTrack() ?: return
        if (owner == "music") {
            playSession = Play(track = t.id)
            counted = 0
            countedQualified = false
            lastTick = SystemClock.elapsedRealtime()
            listeningRunning = player.isPlaying
        }
        if (player.isPlaying) maybeNotifyNowPlaying()
    }

    private fun accountListening() {
        val now = SystemClock.elapsedRealtime()
        val delta = (now - lastTick).coerceAtLeast(0)
        lastTick = now
        if (g.prefs.state.value.privateMode) return
        if (listeningRunning) {
            val session = playSession ?: return
            val duration = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            val updated = advanceListening(session, delta, duration)
            playSession = updated
            if (updated.qualified && scrobbledSessionId != updated.session) {
                scrobbledSessionId = updated.session
                currentTrack()?.takeIf { it.id == updated.track }?.let { t ->
                    val durSec = trackDurationSec(t)
                    g.task { g.scrobbler.enqueueScrobble(t.title, t.artist, t.album, durSec, updated.playedAt / 1000L) }
                }
            }
        }
    }

    private fun tick() {
        accountListening()
        updateTransitionFadeOut()
        if (owner == "online") {
            onlinePosition = player.currentPosition.coerceAtLeast(0L)
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastPositionSave >= 30000L) {
            lastPositionSave = now
            if (hasStructuralQueueChange()) save() else savePositionOnly()
        }
        if (now - lastListeningFlush >= 120000L) {
            lastListeningFlush = now
            flushListening(false)
        }
        // only seek/time controls observe position ticks, no whole-screen invalidation
        if (g.foreground.value) publishProgress()
    }

    private fun flushListening(clear: Boolean = true) {
        accountListening()
        val session = playSession
        if (!g.prefs.state.value.privateMode && session != null && session.heardMs > counted) {
            lastListeningFlush = SystemClock.elapsedRealtime()
            val added = session.heardMs - counted
            val first = session.qualified && !countedQualified
            if (first) countedQualified = true
            if (session.qualified && lastPlayedLoaded) {
                val prev = lastPlayedByTrack[session.track] ?: 0L
                if (session.playedAt > prev) {
                    lastPlayedByTrack = lastPlayedByTrack + (session.track to session.playedAt)
                }
            }
            counted = session.heardMs
            g.task {
                g.db.withTransaction {
                    if (g.resetting.value || g.dao.track(session.track) == null)
                        return@withTransaction
                    val old =
                        g.dao.counter(g.prefs.deviceId, session.track)
                            ?: Counter(g.prefs.deviceId, session.track)
                    val value =
                        old.copy(
                            milliseconds = old.milliseconds + added,
                            plays = old.plays + if (first) 1 else 0,
                            lastPlayed = if (session.qualified) session.playedAt else old.lastPlayed,
                        )
                    g.dao.putCounter(value)
                    g.dao.putPlay(session)
                    g.library.journal(
                        "counters",
                        value.device + ":" + value.component,
                        JsonCodec.encodeToJsonElement(value),
                    )
                    if (session.qualified)
                        g.library.journal(
                            "plays",
                            session.session,
                            JsonCodec.encodeToJsonElement(session),
                        )
                }
            }
        }
        if (clear) {
            playSession = null
            counted = 0
            listeningRunning = false
        }
    }

    fun resetLibrary() {
        pendingSave?.cancel()
        onlineRecoveryJob?.cancel()
        onlineRecoveryJob = null
        onlineLoadWatchdog?.cancel()
        onlineLoadWatchdog = null
        playSession = null
        counted = 0
        sessionOccurrence = null
        local = QueueState()
        persistedEntries = null
        persistedShuffle = null
        persistedIndex = -1
        persistedContext = ""
        g.prefs.savePosition("", 0, 0L)
        online = null
        onlinePosition = 0
        owner = "music"
        resetFade()
        player.stop()
        player.clearMediaItems()
        refreshQueueOrder()
        publish()
    }

    fun resumptionItems(): List<MediaItem> = local.entries.map(::item)

    fun close() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && deviceCallback != null) {
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
            deviceCallback = null
        }
        flushListening()
        save()
        scope.cancel()
        player.release()
    }
}
