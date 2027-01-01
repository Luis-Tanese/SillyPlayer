package dev.sillyplayer.widget

import android.app.ActivityOptions
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Process
import android.widget.RemoteViews
import dev.sillyplayer.MainActivity
import dev.sillyplayer.R
import dev.sillyplayer.media.PlaybackService
import dev.sillyplayer.online.thumbnailCandidates
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

data class WidgetState(
    val title: String = "SillyPlayer",
    val artist: String = "Select a song in the app",
    val art: String = "",
    val selected: Boolean = false,
    val playing: Boolean = false,
    val background: Int = 0xff1e1e2e.toInt(),
    val foreground: Int = 0xffcdd6f4.toInt(),
    val accent: Int = 0xffcba6f7.toInt(),
    val isOnline: Boolean = false,
)

class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val appContext = context.applicationContext
        val pending = goAsync()
        executor.execute {
            val state = load(appContext)
            var needsRemoteFetch = false
            try {
                needsRemoteFetch = isRemoteArt(state.art) && cachedRemoteArtworkFile(appContext, state.art) == null
                // render cached art or placeholder first so the broadcast finishes without waiting on network io
                render(appContext, state, ids, allowNetwork = false)
            } finally {
                pending.finish()
            }
            if (needsRemoteFetch && ids.isNotEmpty()) {
                if (cachedRemoteArtwork(appContext, state.art) != null) {
                    render(appContext, state, ids, allowNetwork = false)
                }
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        options: android.os.Bundle,
    ) {
        onUpdate(context, manager, intArrayOf(id))
    }

    companion object {
        const val TOGGLE = "dev.sillyplayer.widget.TOGGLE"
        const val PREVIOUS = "dev.sillyplayer.widget.PREVIOUS"
        const val NEXT = "dev.sillyplayer.widget.NEXT"
        const val OPEN_PLAYER = "dev.sillyplayer.OPEN_PLAYER"
        private val executor = Executors.newSingleThreadExecutor()

        fun publish(context: Context, state: WidgetState) {
            context
                .getSharedPreferences("player-widget", Context.MODE_PRIVATE)
                .edit()
                .putString("title", state.title)
                .putString("artist", state.artist)
                .putString("art", state.art)
                .putBoolean("selected", state.selected)
                .putBoolean("playing", state.playing)
                .putInt("pid", Process.myPid())
                .putInt("background", state.background)
                .putInt("foreground", state.foreground)
                .putInt("accent", state.accent)
                .putBoolean("isOnline", state.isOnline)
                .apply()
            val ids =
                AppWidgetManager.getInstance(context)
                    .getAppWidgetIds(ComponentName(context, PlayerWidget::class.java))
            if (ids.isNotEmpty()) executor.execute { render(context, state, ids) }
        }

        fun load(context: Context): WidgetState {
            val p = context.getSharedPreferences("player-widget", Context.MODE_PRIVATE)
            return WidgetState(
                p.getString("title", "SillyPlayer")!!,
                p.getString("artist", "Select a song in the app")!!,
                p.getString("art", "")!!,
                p.getBoolean("selected", false),
                p.getBoolean("playing", false) && p.getInt("pid", -1) == Process.myPid(),
                p.getInt("background", 0xff1e1e2e.toInt()),
                p.getInt("foreground", 0xffcdd6f4.toInt()),
                p.getInt("accent", 0xffcba6f7.toInt()),
                p.getBoolean("isOnline", false),
            )
        }

        private fun open(context: Context): PendingIntent {
            val intent =
                Intent(context, MainActivity::class.java)
                    .setAction(OPEN_PLAYER)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= 34) {
                val options =
                    ActivityOptions.makeBasic()
                        .setPendingIntentCreatorBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                        .toBundle()
                PendingIntent.getActivity(context, 8200, intent, flags, options)
            } else {
                PendingIntent.getActivity(context, 8200, intent, flags)
            }
        }

        private fun command(context: Context, action: String, id: Int): PendingIntent =
            PendingIntent.getForegroundService(
                context,
                id,
                Intent(context, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun isRemoteArt(value: String): Boolean {
            if (value.isBlank()) return false
            val scheme = Uri.parse(value).scheme?.lowercase()
            return scheme == "http" || scheme == "https"
        }

        private fun remoteArtworkTarget(context: Context, value: String): File {
            val dir = File(context.cacheDir, "widget-art").also { it.mkdirs() }
            val key =
                MessageDigest.getInstance("SHA-256")
                    .digest(value.toByteArray())
                    .joinToString("") { "%02x".format(it) }
                    .take(32)
            return File(dir, "$key.img")
        }

        private fun cachedRemoteArtworkFile(context: Context, value: String): File? {
            val target = remoteArtworkTarget(context, value)
            if (target.isFile && target.length() > 0L) {
                target.setLastModified(System.currentTimeMillis())
                return target
            }
            return null
        }

        private fun cachedRemoteArtwork(context: Context, value: String): File? {
            cachedRemoteArtworkFile(context, value)?.let { return it }
            val target = remoteArtworkTarget(context, value)
            val dir = target.parentFile ?: return null
            for (candidate in thumbnailCandidates(value)) {
                val parsed = Uri.parse(candidate)
                val parsedScheme = parsed.scheme?.lowercase()
                if (parsedScheme != "http" && parsedScheme != "https") continue
                val tmp = File(dir, "${target.nameWithoutExtension}.tmp")
                val ok =
                    runCatching {
                            val conn =
                                (URL(candidate).openConnection() as HttpURLConnection).apply {
                                    connectTimeout = 4000
                                    readTimeout = 4000
                                    instanceFollowRedirects = true
                                    setRequestProperty("User-Agent", "Mozilla/5.0")
                                }
                            try {
                                if (conn.responseCode !in 200..299) return@runCatching false
                                val maxBytes = 4L * 1024L * 1024L
                                var written = 0L
                                conn.inputStream.use { input ->
                                    FileOutputStream(tmp).use { output ->
                                        val buf = ByteArray(8192)
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            if (n == 0) continue
                                            written += n
                                            if (written > maxBytes) return@runCatching false
                                            output.write(buf, 0, n)
                                        }
                                    }
                                }
                                written > 0L
                            } finally {
                                conn.disconnect()
                            }
                        }
                        .getOrDefault(false)
                val validImage =
                    ok &&
                        runCatching {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            FileInputStream(tmp).use { BitmapFactory.decodeStream(it, null, bounds) }
                            bounds.outWidth > 0 && bounds.outHeight > 0
                        }.getOrDefault(false)
                if (validImage && tmp.renameTo(target)) {
                    // keep widget thumbnail cache bounded on disk
                    val entries = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".img") }.orEmpty()
                    if (entries.size > 24) {
                        entries.sortedBy { it.lastModified() }.dropLast(24).forEach { it.delete() }
                    }
                    return target
                }
                tmp.delete()
            }
            return null
        }

        private fun artwork(context: Context, value: String, allowNetwork: Boolean = true): Bitmap? =
            runCatching {
                    if (value.isBlank()) return null
                    val uri = Uri.parse(value)
                    val scheme = uri.scheme?.lowercase()
                    val remoteFile =
                        if (scheme == "http" || scheme == "https") {
                            if (allowNetwork) cachedRemoteArtwork(context, value)
                            else cachedRemoteArtworkFile(context, value)
                        } else null
                    fun input(): InputStream? =
                        when (scheme) {
                            "file" -> FileInputStream(uri.path!!)
                            "content" -> context.contentResolver.openInputStream(uri)
                            "http", "https" -> remoteFile?.let { FileInputStream(it) }
                            else -> null
                        }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    val source = input() ?: return null
                    source.use { BitmapFactory.decodeStream(it, null, bounds) }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                    val options =
                        BitmapFactory.Options().apply {
                            inSampleSize = 1
                            while (
                                maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 160
                            ) inSampleSize *= 2
                        }
                    input()?.use { BitmapFactory.decodeStream(it, null, options) }
                }
                .getOrNull()

        private fun render(context: Context, state: WidgetState, ids: IntArray, allowNetwork: Boolean = true) {
            if (ids.isEmpty()) return
            val views = RemoteViews(context.packageName, R.layout.player_widget)
            views.setInt(R.id.widget_background, "setColorFilter", state.background)
            views.setTextViewText(R.id.widget_title, state.title)
            views.setTextViewText(R.id.widget_artist, state.artist)
            views.setTextColor(R.id.widget_title, state.foreground)
            views.setTextColor(R.id.widget_artist, state.foreground)
            views.setImageViewResource(
                R.id.widget_play,
                if (state.playing) R.drawable.ic_pause else R.drawable.ic_play,
            )
            for (id in listOf(R.id.widget_previous, R.id.widget_play, R.id.widget_next)) {
                views.setInt(id, "setColorFilter", state.accent)
                views.setBoolean(id, "setEnabled", state.selected)
            }
            val image = artwork(context, state.art, allowNetwork = allowNetwork)
            if (image != null) views.setImageViewBitmap(R.id.widget_art, image)
            else views.setImageViewResource(R.id.widget_art, R.drawable.widget_music_placeholder)
            views.setContentDescription(R.id.widget_play, if (state.playing) "Pause" else "Play")
            views.setContentDescription(
                R.id.widget_previous,
                if (state.isOnline) "Back 15 seconds" else context.getString(R.string.widget_previous),
            )
            views.setContentDescription(
                R.id.widget_next,
                if (state.isOnline) "Forward 15 seconds" else context.getString(R.string.widget_next),
            )
            val openIntent = open(context)
            views.setOnClickPendingIntent(R.id.widget_root, openIntent)
            views.setOnClickPendingIntent(R.id.widget_background, openIntent)
            views.setOnClickPendingIntent(R.id.widget_info, openIntent)
            views.setOnClickPendingIntent(R.id.widget_art, openIntent)
            views.setOnClickPendingIntent(R.id.widget_previous, command(context, PREVIOUS, 8201))
            views.setOnClickPendingIntent(R.id.widget_play, command(context, TOGGLE, 8202))
            views.setOnClickPendingIntent(R.id.widget_next, command(context, NEXT, 8203))
            AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
        }
    }
}
