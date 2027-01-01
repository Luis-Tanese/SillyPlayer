package dev.sillyplayer

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Looper
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.CancellationException

internal class ErrorLog(private val file: File, private val version: String) {
    private val crashFile = File(file.parentFile, "crash-last.log")
    private val recent = mutableMapOf<String, Long>()
    private val breadcrumbs = ArrayDeque<String>(32)
    private val http = Regex("""(?i)(?:\bHTTP(?: error)?[ :]+|\bResponse code:[ ]*)([45]\d\d)\b""")
    private val urlRx = Regex("""(?i)\bhttps?://[^\s"'<>)\]}]+""")
    private val authRx = Regex("""(?i)\b(Authorization|Bearer|Token)\s*[:=]?\s*[A-Za-z0-9._~+/=-]{6,}""")
    private val secretParamRx =
        Regex("""(?i)\b(token|api_key|api_sig|sk|secret|password|passwd|credential|session_?key)\s*[:=]\s*[^\s,;)\]]+""")
    private val pathRx =
        Regex("""(?i)(?:content://|file://|/(?:storage|sdcard|data|home|users|tmp|var|mnt|media)/)[^\s"',;)\]}]+""")
    private val limit = 64 * 1024
    private val crashBudget = 10 * 1024
    private val crumbBudget = 4 * 1024
    private val retention = 7 * 86_400_000L

    internal fun sanitize(raw: String): String {
        val collapsed = buildString(raw.length) {
            for (ch in raw) append(if (ch.code < 0x20 || ch.code == 0x7F) ' ' else ch)
        }.trim()
        if (collapsed.isEmpty()) return "unspecified error"
        var out = http.replace(collapsed) { "HTTP ${it.groupValues[1]}" }
        out = urlRx.replace(out, "<url>")
        out = authRx.replace(out) { "${it.groupValues[1]} [redacted]" }
        out = secretParamRx.replace(out) { "${it.groupValues[1]}=[redacted]" }
        out = pathRx.replace(out, "<path>")
        out = out.replace(Regex("""\s{2,}"""), " ").trim()
        if (out.isEmpty()) return "unspecified error"
        return if (out.length > 260) out.take(257) + "..." else out
    }

    @Synchronized
    fun breadcrumb(tag: String, detail: String, now: Long = System.currentTimeMillis()) {
        val cleanTag = tag.trim().take(24).ifEmpty { "app" }
        val cleanDetail = sanitize(detail).take(140)
        if (breadcrumbs.size >= 32) breadcrumbs.removeFirst()
        breadcrumbs.addLast("${Instant.ofEpochMilli(now)} $cleanTag: $cleanDetail")
    }

    @Synchronized
    fun recentBreadcrumbs(): List<String> = breadcrumbs.toList()

    // keep exception types and code locations, messages can contain signed URLs and file names
    @Synchronized
    fun record(component: String, error: Throwable, now: Long = System.currentTimeMillis()) {
        if (error is CancellationException) return
        runCatching {
            val cause = generateSequence(error) { it.cause }.take(8).last()
            val location =
                cause.stackTrace.firstOrNull { it.className.startsWith("dev.sillyplayer.") }
                    ?: error.stackTrace.firstOrNull { it.className.startsWith("dev.sillyplayer.") }
            val code =
                http.find(cause.message.orEmpty())?.groupValues?.get(1)
                    ?: http.find(error.message.orEmpty())?.groupValues?.get(1)
            val key = buildString {
                append(component).append(" | ").append(cause.javaClass.simpleName)
                if (code != null) append(" HTTP ").append(code)
                if (location != null) {
                    append(" at ").append(location.className.substringAfterLast('.'))
                        .append('.').append(location.methodName).append(':').append(location.lineNumber)
                }
            }.take(180)
            appendRowLocked(key, now)
        }
    }

    @Synchronized
    fun recordMessage(component: String, message: String, now: Long = System.currentTimeMillis()) {
        runCatching {
            val comp = component.trim().take(32).ifEmpty { "app" }
            val key = "$comp | ${sanitize(message)}".take(280)
            appendRowLocked(key, now)
        }
    }

    @Synchronized
    fun recordUncaughtCrash(
        threadName: String,
        isMainThread: Boolean,
        error: Throwable,
        deviceSummary: String = "",
        now: Long = System.currentTimeMillis(),
    ) {
        runCatching {
            val utc = Instant.ofEpochMilli(now).toString()
            val chain = generateSequence(error) { it.cause }.take(6).toList()
            val root = chain.last()
            val report = buildString {
                appendLine("utc=$utc")
                appendLine("version=$version | thread=$threadName (${if (isMainThread) "main" else "worker"})")
                if (deviceSummary.isNotBlank()) appendLine("device=$deviceSummary")
                appendLine("fault=${root.javaClass.name}")
                for ((idx, t) in chain.withIndex()) {
                    val prefix = if (idx == 0) "exception" else "causedBy"
                    // omit arbitrary exception messages here to keep signed urls and filenames out of crash reports
                    val code = http.find(t.message.orEmpty())?.groupValues?.get(1)
                    append(prefix).append('=').append(t.javaClass.name)
                    if (code != null) append(" (HTTP ").append(code).append(')')
                    appendLine()
                }
                appendLine("stack:")
                val frames = root.stackTrace.take(36)
                if (frames.isEmpty()) {
                    appendLine("  (unavailable)")
                } else {
                    for ((i, f) in frames.withIndex()) {
                        append("  #%02d %s.%s(%s:%d)\n".format(
                            java.util.Locale.US,
                            i,
                            f.className,
                            f.methodName,
                            f.fileName ?: "unknown",
                            f.lineNumber,
                        ))
                    }
                }
                appendLine("breadcrumbs:")
                if (breadcrumbs.isEmpty()) {
                    appendLine("  (none)")
                } else {
                    for (b in breadcrumbs) append("  ").appendLine(b)
                }
            }
            saveFile(crashFile, report.encodeToByteArray())
            val loc =
                root.stackTrace.firstOrNull { it.className.startsWith("dev.sillyplayer.") }
                    ?: error.stackTrace.firstOrNull { it.className.startsWith("dev.sillyplayer.") }
            val summary = buildString {
                append("crash | ").append(root.javaClass.simpleName)
                if (loc != null) {
                    append(" at ").append(loc.className.substringAfterLast('.'))
                        .append('.').append(loc.methodName).append(':').append(loc.lineNumber)
                }
                append(" (").append(if (isMainThread) "main" else "worker").append(')')
            }.take(240)
            appendRowLocked(summary, now, bypassRateLimit = true)
        }
    }

    fun installCrashHandler(context: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val deviceSummary =
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | ${Build.MANUFACTURER} ${Build.MODEL} | ABI ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}"
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val isMain = runCatching { thread == Looper.getMainLooper().thread }.getOrDefault(false)
                recordUncaughtCrash(thread.name, isMain, throwable, deviceSummary)
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
        // touch applicationContext only so lint knows context is safe to pass
        context.applicationContext
    }

    fun recordHistoricalExitIfNeeded(context: Context, now: Long = System.currentTimeMillis()) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (exits.isEmpty()) return
            val prefs = context.getSharedPreferences("error_log_meta", Context.MODE_PRIVATE)
            val lastSeen = prefs.getLong("last_exit_ts", 0L)
            var newestRecorded = lastSeen
            // iterate oldest-to-newest so timestamps stay chronological in errors.log
            for (info in exits.asReversed()) {
                val ts = info.timestamp
                if (ts <= lastSeen || now - ts > retention) continue
                val kind = when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    ApplicationExitInfo.REASON_CRASH -> "crash"
                    ApplicationExitInfo.REASON_LOW_MEMORY ->
                        if (info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) "low-memory kill" else null
                    else -> null
                } ?: continue
                val desc = sanitize(info.description.orEmpty()).take(120)
                val line =
                    if (desc.isNotBlank() && desc != "unspecified error")
                        "previous process ended: $kind (status=${info.status}, $desc)"
                    else
                        "previous process ended: $kind (status=${info.status})"
                recordMessage("session", line, ts)
                if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                    info.reason == ApplicationExitInfo.REASON_ANR
                ) {
                    synchronized(this) {
                        val existingTs = readCrashTimestampLocked()
                        if (existingTs == null || ts > existingTs) {
                            val report = buildString {
                                appendLine("utc=${Instant.ofEpochMilli(ts)}")
                                appendLine("version=$version | source=ApplicationExitInfo")
                                appendLine("fault=$kind (reason=${info.reason}, status=${info.status}, importance=${info.importance})")
                                if (desc.isNotBlank() && desc != "unspecified error") appendLine("detail=$desc")
                                appendLine("pss=${info.pss} KiB | rss=${info.rss} KiB")
                            }
                            saveFile(crashFile, report.encodeToByteArray())
                        }
                    }
                }
                if (ts > newestRecorded) newestRecorded = ts
            }
            if (newestRecorded > lastSeen) {
                prefs.edit().putLong("last_exit_ts", newestRecorded).apply()
            }
        }
    }

    private fun appendRowLocked(key: String, now: Long, bypassRateLimit: Boolean = false) {
        if (!bypassRateLimit) {
            recent.entries.removeAll { now - it.value !in 0L until 60_000L }
            if (recent.size >= 20) return
            if (recent.putIfAbsent(key, now) != null) return
        }
        val entry = "${Instant.ofEpochMilli(now)} $version | $key\n"
        val rows = readRecent(now) + entry
        saveFile(file, bounded(rows, limit))
    }

    private fun readCrashTimestampLocked(): Long? {
        if (!crashFile.isFile) return null
        val firstLine = runCatching {
            crashFile.bufferedReader().use { it.readLine() }
        }.getOrNull() ?: return null
        if (!firstLine.startsWith("utc=")) return null
        return runCatching { Instant.parse(firstLine.removePrefix("utc=").trim()).toEpochMilli() }.getOrNull()
    }

    private fun readLastCrashLocked(now: Long): String {
        if (!crashFile.isFile) return ""
        val ts = readCrashTimestampLocked() ?: crashFile.lastModified()
        if (now - ts > retention || ts - now > 300_000L) return ""
        return runCatching { crashFile.readText().trim() }.getOrDefault("")
    }

    private fun readRecent(now: Long): String {
        if (!file.exists()) return ""
        return RandomAccessFile(file, "r").use { input ->
            if (input.length() > limit) {
                input.seek(input.length() - limit)
                input.readLine()
            }
            val bytes = ByteArray((input.length() - input.filePointer).toInt())
            input.readFully(bytes)
            buildString {
                for (line in bytes.decodeToString().lineSequence()) {
                    if (line.isEmpty()) continue
                    val at = runCatching { Instant.parse(line.substringBefore(' ')).toEpochMilli() }.getOrNull() ?: continue
                    if (now - at in 0..retention) appendLine(line)
                }
            }
        }
    }

    private fun bounded(text: String, budget: Int): ByteArray {
        if (budget <= 0) return ByteArray(0)
        val bytes = text.encodeToByteArray()
        if (bytes.size <= budget) return bytes
        var start = bytes.size - budget
        while (start < bytes.size && bytes[start - 1] != '\n'.code.toByte()) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    private fun saveFile(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            temp.writeBytes(bytes)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                // fallback cleanly on filesystems that reject ATOMIC_MOVE
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun clean(now: Long = System.currentTimeMillis()) {
        runCatching {
            val rows = readRecent(now).encodeToByteArray()
            if (rows.isEmpty()) file.delete()
            else if (rows.size.toLong() != file.length()) saveFile(file, rows)
            if (crashFile.isFile) {
                val ts = readCrashTimestampLocked() ?: crashFile.lastModified()
                if (now - ts > retention) crashFile.delete()
            }
        }
    }

    @Synchronized
    fun export(
        api: Int,
        now: Long = System.currentTimeMillis(),
        diagnostics: List<String> = emptyList(),
    ): ByteArray {
        val prefix = buildString {
            appendLine("SillyPlayer $version | Android API $api")
            if (diagnostics.isNotEmpty()) {
                appendLine("--- Runtime Diagnostics ---")
                for (line in diagnostics) if (line.isNotBlank()) appendLine(line.trim())
            }
            val crash = readLastCrashLocked(now)
            if (crash.isNotEmpty()) {
                appendLine("--- Last Crash Report ---")
                val crashText =
                    if (crash.encodeToByteArray().size > crashBudget) crash.take(crashBudget) + "\n...(truncated)"
                    else crash
                appendLine(crashText)
            }
            if (breadcrumbs.isNotEmpty()) {
                appendLine("--- Recent Activity ---")
                val crumbText = bounded(breadcrumbs.joinToString("\n") + "\n", crumbBudget).decodeToString()
                append(crumbText)
            }
            appendLine("UTC | version | component | error")
        }.encodeToByteArray()
        val rows = readRecent(now).ifEmpty { "No recent errors recorded.\n" }
        return prefix + bounded(rows, limit - prefix.size)
    }
}
