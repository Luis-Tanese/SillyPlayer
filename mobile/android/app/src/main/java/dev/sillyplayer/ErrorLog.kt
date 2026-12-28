package dev.sillyplayer

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.CancellationException

internal class ErrorLog(private val file: File, private val version: String) {
    private val recent = mutableMapOf<String, Long>()
    private val http = Regex("""(?i)(?:\bHTTP(?: error)?[ :]+|\bResponse code:[ ]*)([45]\d\d)\b""")
    private val limit = 64 * 1024
    private val retention = 7 * 86_400_000L

    // keep exception types and code locations, messages can contain signed URLs and file names
    @Synchronized
    fun record(component: String, error: Throwable, now: Long = System.currentTimeMillis()) {
        if (error is CancellationException) return
        runCatching {
            recent.entries.removeAll { now - it.value !in 0L until 60_000L }
            if (recent.size >= 20) return
            val cause = generateSequence(error) { it.cause }.take(8).last()
            val location = error.stackTrace.firstOrNull { it.className.startsWith("dev.sillyplayer.") }
            val code =
                http.find(cause.message.orEmpty())?.groupValues?.get(1)
                    ?: http.find(error.message.orEmpty())?.groupValues?.get(1)
            val key = buildString {
                append(component).append(" | ").append(cause.javaClass.simpleName)
                if (code != null) append(" HTTP ").append(code)
                if (location != null) append(" at ").append(location.className.substringAfterLast('.'))
                    .append('.').append(location.methodName).append(':').append(location.lineNumber)
            }.take(180)
            if (recent.putIfAbsent(key, now) != null) return
            val entry = "${Instant.ofEpochMilli(now)} $version | $key\n"
            val rows = readRecent(now) + entry
            save(bounded(rows, limit))
        }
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
        val bytes = text.encodeToByteArray()
        if (bytes.size <= budget) return bytes
        var start = bytes.size - budget
        while (start < bytes.size && bytes[start - 1] != '\n'.code.toByte()) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    private fun save(bytes: ByteArray) {
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun clean(now: Long = System.currentTimeMillis()) {
        runCatching {
            val rows = readRecent(now).encodeToByteArray()
            if (rows.isEmpty()) file.delete()
            else if (rows.size.toLong() != file.length()) save(rows)
        }
    }

    @Synchronized
    fun export(api: Int, now: Long = System.currentTimeMillis()): ByteArray {
        val header = "SillyPlayer $version | Android API $api\nUTC | version | component | error\n".encodeToByteArray()
        val rows = readRecent(now).ifEmpty { "No recent errors recorded.\n" }
        return header + bounded(rows, limit - header.size)
    }
}
