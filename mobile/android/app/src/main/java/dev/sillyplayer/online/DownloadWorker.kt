package dev.sillyplayer.online

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import androidx.work.*
import dev.sillyplayer.R
import dev.sillyplayer.data.*
import dev.sillyplayer.graph
import dev.sillyplayer.media.NativeMedia
import java.io.*
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.Request

internal fun DownloadJob.toSource() =
    Source(
        provider = provider,
        id = sourceId,
        title = title,
        uploader = uploader,
        artist = artist,
        album = album,
        year = year,
        trackNumber = trackNumber,
        overrideUrl = overrideUrl,
        url = url,
        thumbnail = art,
    )

fun Context.certificates(): File {
    val file = File(filesDir, "network-ca.pem")
    if (!file.exists()) {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as java.security.KeyStore?)
        val certificates =
            factory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().flatMap {
                it.acceptedIssuers.toList()
            }
        val text =
            certificates.joinToString("\n") {
                "-----BEGIN CERTIFICATE-----\n" +
                    Base64.encodeToString(it.encoded, Base64.NO_WRAP)
                        .chunked(64)
                        .joinToString("\n") +
                    "\n-----END CERTIFICATE-----\n"
            }
        file.writeText(text)
    }
    return file
}

fun workNotification(
    context: Context,
    id: Int,
    title: String,
    stage: String,
    processing: Boolean = false,
): ForegroundInfo {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(
            "transfers",
            "Downloads & Sync",
            NotificationManager.IMPORTANCE_LOW,
        )
    )
    val notification =
        NotificationCompat.Builder(context, "transfers")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(stage)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .build()
    return if (Build.VERSION.SDK_INT >= 29)
        ForegroundInfo(
            id,
            notification,
            if (processing && Build.VERSION.SDK_INT >= 35)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    else ForegroundInfo(id, notification)
}

class DownloadWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        applicationContext.graph.downloadSlots.acquire()
        return try {
            performDownload()
        } finally {
            applicationContext.graph.downloadSlots.release()
        }
    }

    private suspend fun trySetForeground(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // android 12+ can block foreground service promotion while backgrounded, keep running inside WorkManager
            if (Build.VERSION.SDK_INT >= 31 && e is android.app.ForegroundServiceStartNotAllowedException) return
            if (e is IllegalStateException) return
            throw e
        }
    }

    private suspend fun performDownload(): Result =
        withContext(Dispatchers.IO) {
            val g = applicationContext.graph
            val id = inputData.getString("job") ?: return@withContext Result.failure()
            var job = g.dao.job(id) ?: return@withContext Result.success()
            if (job.state != "Queued") return@withContext Result.success()
            if (job.kind == "Video") {
                g.dao.putJob(job.copy(state = "Cancelled", stage = "Video downloads removed", error = "Only audio downloads are supported"))
                return@withContext Result.success()
            }
            val stage = File(applicationContext.filesDir, "downloads/" + id).also { it.mkdirs() }
            val lastUpdate = java.util.concurrent.atomic.AtomicLong(0L)
            suspend fun update(value: DownloadJob) {
                g.db.withTransaction {
                    val current = g.dao.job(id)
                    if (current == null || current.state in listOf("Paused", "Cancelled"))
                        throw CancellationException("Download stopped")
                    // keep byte updates from shuffling rows while four workers run together
                    job = if (current.state == value.state) value.copy(activityAt = current.activityAt)
                    else value.copy(activityAt = maxOf(System.currentTimeMillis(), g.dao.latestJobActivity() + 1))
                    g.dao.putJob(job)
                }
            }
            suspend fun markInterruptedIfActive() {
                withContext(NonCancellable) {
                    val current = g.dao.job(id)
                    if (current != null && current.state !in listOf("Paused", "Cancelled")) {
                        g.dao.putJob(
                            current.copy(
                                state = "Interrupted",
                                stage = "Interrupted",
                                error = "Retry to continue",
                            )
                        )
                    } else if (current?.state == "Cancelled") {
                        g.online.clearJobDuration(id)
                    }
                }
            }
            try {
                trySetForeground(
                    workNotification(applicationContext, id.hashCode(), job.title, "Resolving audio")
                )
                update(job.copy(state = "Resolving", stage = "Finding best audio", error = ""))
                val isSpotify = job.provider == "spotify"
                var audioProvider = job.provider
                var audioUrl = job.url
                if (isSpotify) {
                    val override = job.overrideUrl.trim()
                    if (override.isNotEmpty() && provider(override) in listOf("youtube", "soundcloud", "direct")) {
                        audioProvider = provider(override)
                        audioUrl = override
                    } else {
                        val (matchedProv, matchedUrl) = g.online.matchSpotifyTrack(
                            job.title,
                            job.artist,
                            g.online.jobDuration(job.id),
                        )
                        audioProvider = matchedProv
                        audioUrl = matchedUrl
                    }
                }
                var stream: Stream? = null
                var downloaded: File? = null
                var coverDeferred: Deferred<File?>? = null
                val maxAttempt = if (audioProvider == "youtube") 2 else 1
                for (attempt in 0..maxAttempt) {
                    try {
                        stream =
                            g.online.resolve(
                                if (isSpotify) job.toSource().copy(provider = audioProvider, id = "", url = audioUrl)
                                else job.toSource(),
                                refresh = attempt > 0,
                                video = false,
                                skipInnerTube = audioProvider == "youtube" && attempt >= 2,
                            )
                        currentCoroutineContext().ensureActive()
                        val resolved = stream
                        update(
                            job.copy(
                                title = if (isSpotify) job.title else resolved.source.title,
                                uploader = if (isSpotify) job.uploader else resolved.source.uploader,
                                sourceId = if (isSpotify) job.sourceId else resolved.source.id,
                                artist = if (isSpotify) job.artist else resolved.source.artist,
                                art = if (isSpotify && job.art.isNotBlank()) job.art else resolved.source.thumbnail,
                                state = "Active",
                                stage = "Downloading",
                                refreshes = attempt,
                            )
                        )
                        // fetch cover artwork concurrently while audio transfers so tagging starts with zero extra wait
                        if (coverDeferred == null && job.art.isNotBlank()) {
                            val coverUrl = job.art
                            val ytId = job.sourceId.takeIf { job.provider == "youtube" }.orEmpty()
                            coverDeferred = async(Dispatchers.IO) {
                                runCatching { downloadCover(g.online.http, coverUrl, stage, ytId) }.getOrNull()
                            }
                        }
                        trySetForeground(
                            workNotification(
                                applicationContext,
                                id.hashCode(),
                                job.title,
                                "Downloading audio",
                            )
                        )
                        val file = File(stage, "source." + resolved.suffix)
                        val remote = resolved.url
                        val manifest =
                            resolved.delivery == "HLS" ||
                                resolved.mime.contains("mpegurl", true) ||
                                remote.substringBefore('?').endsWith(".m3u8")
                        if (manifest) {
                            val output =
                                File(
                                    stage,
                                    "source." +
                                        if (resolved.suffix in listOf("m3u8", "audio")) "m4a"
                                        else resolved.suffix,
                                )
                            val ok =
                                NativeMedia.convert(
                                    remote,
                                    output.path,
                                    false,
                                    applicationContext.certificates().path,
                                    resolved.headers.entries.joinToString("") {
                                        "${it.key}: ${it.value}\r\n"
                                    },
                                    object : NativeMedia.Progress {
                                        override fun update(done: Long, total: Long): Boolean {
                                            if (isStopped) return false
                                            val now = System.currentTimeMillis()
                                            val prev = lastUpdate.get()
                                            if (done > 0 && (prev == 0L || now - prev > 300) && lastUpdate.compareAndSet(prev, now)) {
                                                runBlocking {
                                                    update(
                                                        job.copy(
                                                            bytes = done,
                                                            total = total,
                                                            progress =
                                                                if (total > 0) done * 100f / total
                                                                else -1f,
                                                        )
                                                    )
                                                }
                                            }
                                            return true
                                        }
                                    },
                                )
                            require(ok) { "Stream packaging failed" }
                            downloaded = output
                        } else {
                            // use resolved audioProvider so spotify tracks matched on youtube also get parallel ranged transfer
                            transferAudio(
                                g.online.http,
                                remote,
                                resolved.headers,
                                file,
                                audioProvider == "youtube",
                                resolved.contentLength,
                            ) { done, total ->
                                if (isStopped) throw CancellationException()
                                val now = System.currentTimeMillis()
                                val prev = lastUpdate.get()
                                if ((prev == 0L || now - prev >= 250 || (total > 0 && done >= total)) && lastUpdate.compareAndSet(prev, now)) {
                                    update(job.copy(bytes = done, total = total,
                                        progress = if (total > 0) (done * 100f / total).coerceIn(0f, 100f) else -1f))
                                }
                            }
                            downloaded = file
                        }
                        break
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (
                            attempt < maxAttempt &&
                                job.provider != "direct" &&
                                (e.message?.contains("403") == true || e.message?.contains("410") == true)
                        ) {
                            if (audioProvider == "youtube") g.online.innerTube.invalidateVisitor()
                            continue
                        }
                        throw e
                    }
                }
                val file = downloaded ?: error("No audio file was produced")
                val resolved = stream ?: error("Missing source metadata")
                currentCoroutineContext().ensureActive()
                update(
                    job.copy(
                        state = "Post-processing",
                        progress = -1f,
                        stage = if (job.kind == "MP3") "Converting to MP3" else "Writing metadata",
                    )
                )
                trySetForeground(
                    workNotification(applicationContext, id.hashCode(), job.title, job.stage, true)
                )
                val result =
                    if (job.kind == "MP3")
                        File(stage, "audio.mp3").also { target ->
                            require(
                                NativeMedia.convert(
                                    file.path,
                                    target.path,
                                    true,
                                    "",
                                    "",
                                    object : NativeMedia.Progress {
                                        override fun update(done: Long, total: Long) = !isStopped
                                    },
                                )
                            ) {
                                "MP3 conversion failed"
                            }
                        }
                    else if (job.provider != "direct" && file.extension == "webm")
                        File(stage, "audio.ogg").also { target ->
                            require(NativeMedia.convert(file.path, target.path, false, "", "",
                                object : NativeMedia.Progress { override fun update(done: Long, total: Long) = !isStopped })) {
                                "Audio packaging failed"
                            }
                        }
                    else if (job.provider != "direct" && file.extension == "mp4")
                        File(stage, "audio.m4a").also { target ->
                            require(NativeMedia.convert(file.path, target.path, false, "", "",
                                object : NativeMedia.Progress { override fun update(done: Long, total: Long) = !isStopped })) {
                                "Audio packaging failed"
                            }
                        }
                    else file
                val cover = coverDeferred?.await()
                    ?: downloadCover(g.online.http, job.art, stage, job.sourceId.takeIf { job.provider == "youtube" }.orEmpty())
                val resolvedArtist =
                    if (isSpotify) job.artist.ifBlank { "Unknown artist" }
                    else resolveDownloadArtist(job.artist, job.uploader, g.prefs.state.value.useUploaderAsArtist)
                val metadata =
                    buildJsonObject {
                            put("title", job.title)
                            put("artist", resolvedArtist)
                            if (job.album.isNotBlank()) put("album", job.album)
                            if (job.year > 0) put("year", job.year)
                            if (job.trackNumber > 0) put("trackNumber", job.trackNumber)
                            put(
                                "comment",
                                if (isSpotify) "${job.url} · $audioUrl"
                                else "${job.url} · Uploader: ${job.uploader} · Original title: ${job.title}",
                            )
                        }
                        .toString()
                // original formats without writable tags retain complete attribution in the database
                val tagged =
                    if (job.provider == "direct") true else NativeMedia.edit(result.path, metadata, cover?.path ?: "")
                require(tagged || job.kind != "MP3") { "Could not embed MP3 metadata" }
                currentCoroutineContext().ensureActive()
                val extension = if (job.kind == "MP3") "mp3" else result.extension
                var indexed: Track? = null
                val publishSource =
                    if (isSpotify) job.toSource().copy(artist = resolvedArtist)
                    else resolved.source.copy(artist = resolvedArtist)
                val output =
                    g.library.publishDownload(
                        result,
                        "${safeName(job.title).take(100)} [${safeName(job.sourceId).take(40)}] ${id.take(8)}.$extension",
                        if (job.kind == "MP3") "audio/mpeg"
                        else if (extension == "ogg") "audio/ogg" else resolved.mime.ifBlank { "audio/*" },
                        job.destination,
                        publishSource,
                        cover,
                        { indexed = it },
                    )
                update(job.copy(artist = resolvedArtist, output = output, stage = "Indexing audio", progress = -1f))
                g.online.attach(job, indexed)
                update(
                    job.copy(state = "Completed", stage = "Completed", progress = 100f, error = "")
                )
                g.online.clearJobDuration(id)
                stage.deleteRecursively()
                Result.success()
            } catch (e: CancellationException) {
                markInterruptedIfActive()
                throw e
            } catch (e: Exception) {
                if (isStopped) {
                    markInterruptedIfActive()
                    return@withContext Result.success()
                }
                val provider = job.provider.takeIf { it in setOf("youtube", "spotify", "soundcloud", "direct") } ?: "unknown"
                g.errorLog.record("download/$provider/${job.state}", e)
                update(
                    job.copy(
                        state = if (e is AudioTransferInterruptedException) "Interrupted" else "Failed",
                        stage = if (e is AudioTransferInterruptedException) "Connection interrupted" else "Failed",
                        error =
                            (e.message ?: "Download failed")
                                .replace(Regex("https?://[^\\s]+"), "media URL")
                                .take(1000),
                    )
                )
                Result.failure()
            } finally {
                withContext(NonCancellable) {
                    val finalState = runCatching { g.dao.job(id)?.state }.getOrNull()
                    if (finalState == null || finalState in listOf("Completed", "Failed", "Cancelled")) {
                        stage.deleteRecursively()
                    }
                }
            }
        }
}
