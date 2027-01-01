package dev.sillyplayer

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ErrorLogTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test
    fun exportsOmitMessagesAndRepeatFailures() {
        val file = File(folder.root, "errors.log")
        val log = ErrorLog(file, "test")
        log.record("sync", CancellationException(), now)
        assertFalse(file.exists())
        val failure = IOException("HTTP 403 https://example.com/?token=secret /home/private/file")
        repeat(100) { log.record("download", failure, now + it) }
        log.record("playback", IllegalStateException("secret"), now + 300)
        val output = log.export(35, now + 301).decodeToString()
        assertEquals(1, output.lines().count { it.contains("HTTP 403") })
        assertTrue(output.contains("playback | IllegalStateException"))
        assertFalse(output.contains("secret") || output.contains("example.com") || output.contains("private"))
        log.record("download", failure, now + 60_000)
        assertEquals(2, file.readLines().count { it.contains("HTTP 403") })
    }

    @Test
    fun rateLimitSizeLimitAndScheduledExpiry() {
        val file = File(folder.root, "errors.log")
        val log = ErrorLog(file, "test")
        repeat(100) { log.record("component$it", IOException(), now) }
        assertEquals(20, file.readLines().size)
        file.writeText(file.readText().repeat(100))
        log.record("newest", IOException(), now + 61_000)
        assertTrue(file.length() <= 65536)
        val output = log.export(35, now + 62_000)
        assertTrue(output.size <= 65536)
        assertTrue(output.decodeToString().contains("newest"))
        log.clean(now + 7 * 86_400_000L + 1)
        assertEquals(1, file.readLines().size)
        log.clean(now + 8 * 86_400_000L)
        assertFalse(file.exists())
    }

    @Test
    fun capturesCrashReportBreadcrumbsAndSanitizesMessages() {
        val file = File(folder.root, "errors.log")
        val log = ErrorLog(file, "test")
        log.breadcrumb("nav", "page=Settings content://com.android.externalstorage/secret.mp3")
        log.recordMessage("session", "previous process ended: native crash https://private.lan/?token=secret123", now)
        val boom = IllegalStateException("https://private.lan/?token=secret123", NullPointerException("topsecret"))
        log.recordUncaughtCrash("main", true, boom, "Android 14 (API 34)", now + 1000)

        val output = log.export(35, now + 2000, diagnostics = listOf("Memory: 24.0 MiB JVM")).decodeToString()
        assertTrue(output.length <= 65536)
        assertTrue(output.contains("--- Runtime Diagnostics ---"))
        assertTrue(output.contains("Memory: 24.0 MiB JVM"))
        assertTrue(output.contains("--- Last Crash Report ---"))
        assertTrue(output.contains("fault=java.lang.NullPointerException"))
        assertTrue(output.contains("--- Recent Activity ---"))
        assertTrue(output.contains("nav: page=Settings <path>"))
        assertTrue(output.contains("crash | NullPointerException"))
        assertTrue(output.contains("previous process ended: native crash"))
        assertFalse(output.contains("secret123") || output.contains("topsecret") || output.contains("private.lan"))

        log.clean(now + 8 * 86_400_000L)
        assertFalse(file.exists())
        assertFalse(File(folder.root, "crash-last.log").exists())
    }
}
