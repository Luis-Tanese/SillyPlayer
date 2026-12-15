package dev.sillyplayer.data

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import dev.sillyplayer.media.*
import dev.sillyplayer.online.*
import dev.sillyplayer.sync.*
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class V140FeaturesTest {
    private fun stereoBuf(frames: Int, sample: (Int, Int) -> Short) =
        ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until frames) { putShort(sample(i, 0)); putShort(sample(i, 1)) }
            flip()
        }

    private fun drain(p: EqualizerProcessor): ShortArray {
        val out = p.output
        return ShortArray(out.remaining() / 2) { out.short }
    }

    @Test
    fun equalizerProcessorBypassMonoBalanceCrossfeedAndLiveUpdateStayClean() {
        val proc = EqualizerProcessor().apply {
            configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        // flat bypass preserves samples bit-for-bit
        proc.settings.set(EqSettings(enabled = false))
        val rawIn = stereoBuf(256) { i, ch -> ((if (ch == 0) 12000.0 else -8000.0) * sin(2.0 * PI * (if (ch == 0) 440.0 else 880.0) * i / 48000.0)).roundToInt().toShort() }
        val expected = ShortArray(512) { rawIn.getShort(it * 2) }
        proc.queueInput(rawIn)
        assertArrayEquals(expected, drain(proc))

        // mono downmix produces identical L and R channels
        proc.settings.set(EqSettings(enabled = false, mono = true))
        proc.queueInput(stereoBuf(128) { _, ch -> if (ch == 0) 10000 else -2000 })
        val monoOut = drain(proc)
        for (i in 0 until 128) { assertEquals(monoOut[i * 2], monoOut[i * 2 + 1]); assertTrue(abs(monoOut[i * 2] - 4000) <= 2) }

        // full right balance mutes left channel while keeping right intact
        proc.settings.set(EqSettings(enabled = false, balance = 1f))
        proc.queueInput(stereoBuf(128) { _, _ -> 10000 })
        val balOut = drain(proc)
        for (i in 0 until 128) { assertEquals(0, balOut[i * 2].toInt()); assertTrue(balOut[i * 2 + 1] > 9500) }

        // BS2B crossfeed feeds low-frequency energy from left-only signal into right
        proc.settings.set(EqSettings(enabled = false, crossfeed = true))
        proc.queueInput(stereoBuf(512) { i, ch -> if (ch == 0) (16000.0 * sin(2.0 * PI * 200.0 * i / 48000.0)).roundToInt().toShort() else 0 })
        val cfOut = drain(proc)
        assertTrue((0 until 512).maxOf { abs(cfOut[it * 2 + 1].toInt()) } > 1000)

        // heavy boost + shelves + manual boost + live mid-stream parameter swap stays bounded and non-zero
        proc.settings.set(EqSettings(true, listOf(12f, 10f, 8f, 6f, 4f, 4f, 6f, 8f, 10f, 12f), 12f, false, 12f, 12f, 0f, false, true))
        proc.queueInput(stereoBuf(1024) { i, _ -> (30000.0 * sin(2.0 * PI * 1000.0 * i / 48000.0)).roundToInt().toShort() })
        assertEquals(2048, drain(proc).size)
        proc.settings.set(EqSettings(true, listOf(-6f, -3f, 0f, 0f, 2f, 2f, 0f, 0f, -3f, -6f), 0f, true, -4f, 3f))
        proc.queueInput(stereoBuf(512) { i, _ -> (18000.0 * sin(2.0 * PI * 1000.0 * i / 48000.0)).roundToInt().toShort() })
        val nextOut = drain(proc)
        assertEquals(1024, nextOut.size)
        assertTrue(nextOut.any { it.toInt() != 0 })
    }

    @Test
    fun syncGzipAdaptivePacerGateAndAtomicPublishWork() {
        val big = """{"id":"t","title":"Repeated Song","artist":"Same Artist"},""".repeat(300).toByteArray()
        val gz = gzipBytes(big)
        assertTrue(gz.size < big.size / 4)
        assertArrayEquals(big, GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() })

        val slow = SyncTransferPacer(preferFastStart = false).apply { recordTransfer(64L * 1024, 1_500_000_000L); recordTransientError() }
        assertEquals(64 * 1024, slow.uploadChunkBytes()); assertEquals(1, slow.targetConcurrency())

        val fast = SyncTransferPacer(preferFastStart = true).apply { repeat(5) { recordTransfer(4L * 1024 * 1024, 80_000_000L) } }
        assertEquals(4 * 1024 * 1024, fast.uploadChunkBytes()); assertEquals(6, fast.targetConcurrency())
        assertEquals(42, runBlocking { AdaptiveTransferGate(fast).withPermit { 42 } })
        assertEquals("127.0.0.1:43817", usbLoopbackHost("192.168.1.42:43817"))
        assertEquals("127.0.0.1:50000", usbLoopbackHost("10.0.0.5:50000"))
        assertEquals("127.0.0.1:43817", usbLoopbackHost("127.0.0.1:bad"))

        val tmp = Files.createTempDirectory("silly-sync-test").toFile()
        try {
            val part = File(tmp, "blob.part").apply { writeBytes(ByteArray(4096) { (it and 0xFF).toByte() }) }
            val hash = syncFileHash(part)
            val pub = publishSyncBlob(part, File(tmp, "out"), hash, "mp3", alreadyVerified = true)
            assertEquals(File(tmp, "out/$hash.mp3"), pub)
            assertTrue(pub.isFile); assertFalse(part.exists()); assertEquals(hash, syncFileHash(pub))
        } finally { tmp.deleteRecursively() }
    }

    @Test
    fun autoEqParsersHandleIndexFixedBandAndGraphicEq() {
        val entries = parseAutoEqIndex("- [Evil](../etc/passwd)\n- [Sennheiser HD 650](./oratory1990/over-ear/Sennheiser%20HD%20650)\n- [Moondrop Chu II](./crinacle/in-ear/Moondrop%20Chu%20II)")
        assertEquals(2, entries.size); assertEquals("Sennheiser HD 650", entries[0].name); assertEquals("oratory1990", entries[0].source)

        val fixed = parseAutoEqProfile("HD 650", "Preamp: -5.4 dB\nFilter 1: ON PK Fc 31 Hz Gain 4.5 dB Q 1.41\nFilter 2: ON PK Fc 250 Hz Gain -1.5 dB Q 1.41\nFilter 3: ON PK Fc 16000 Hz Gain 3.0 dB Q 1.41")!!
        assertEquals(-5.4f, fixed.preampDb, 0.01f); assertEquals(4.5f, fixed.gains[0], 0.01f); assertEquals(-1.5f, fixed.gains[3], 0.01f); assertEquals(3.0f, fixed.gains[9], 0.01f)

        val graphic = parseAutoEqProfile("Chu II", "GraphicEQ: 25 2.0; 31 3.5; 1000 -2.0; 16000 1.5")!!
        assertEquals(10, graphic.gains.size); assertEquals(3.5f, graphic.gains[0], 0.01f); assertEquals(-2.0f, graphic.gains[5], 0.01f)
    }

    @Test
    fun smartShuffleExcludesConfiguredSongsAndArtistsWithFallback() {
        val entries = listOf(
            QueueEntry("e0", Track(id = "t0", title = "Current", artist = "Host"), "t0"),
            QueueEntry("e1", Track(id = "t1", title = "Keep A", artist = "Artist A"), "t1"),
            QueueEntry("e2", Track(id = "t2", title = "Skip Track", artist = "Artist B"), "t2"),
            QueueEntry("e3", Track(id = "t3", title = "Skip Artist", artist = "Artist C, Blocked Artist"), "t3"),
            QueueEntry("e4", Track(id = "t4", title = "Keep D", artist = "Artist D"), "t4"),
        )
        val order = smartShuffledQueueOrder(entries, 0, emptyList(), emptyMap(), 1_700_000_000_000L, kotlin.random.Random(7), setOf("t2"), setOf("blocked artist"))
        assertEquals("e0", order.first()); assertEquals(setOf("e1", "e4"), order.subList(1, 3).toSet()); assertEquals(setOf("e2", "e3"), order.subList(3, 5).toSet())

        val fallback = smartShuffledQueueOrder(entries, 0, emptyList(), emptyMap(), random = kotlin.random.Random(7), excludedTrackIds = setOf("t1", "t2", "t3", "t4"))
        assertEquals(entries.map { it.id }.toSet(), fallback.toSet())
    }

    @Test
    fun scrobblerBuildersFormatListenBrainzAndSignLastFmCorrectly() {
        assertEquals("https://api.listenbrainz.org", normalizeListenBrainzUrl(""))
        assertEquals("https://maloja.example", normalizeListenBrainzUrl("maloja.example/"))
        assertEquals("https://public.example", normalizeListenBrainzUrl("http://public.example"))
        assertEquals("http://192.168.1.25:42010", normalizeListenBrainzUrl("http://192.168.1.25:42010/"))
        assertEquals("https://api.listenbrainz.org", normalizeListenBrainzUrl("http://user:pass@evil.example"))
        assertEquals("https://api.listenbrainz.org", normalizeListenBrainzUrl("file:///etc/passwd"))
        val t = PendingScrobble("listenbrainz", "Resonance", "HOME", "Odyssey", 212, 1_700_000_500L)
        val np = JsonCodec.parseToJsonElement(buildListenBrainzJson(listOf(t), true)).jsonObject
        val single = JsonCodec.parseToJsonElement(buildListenBrainzJson(listOf(t), false)).jsonObject
        val batch = JsonCodec.parseToJsonElement(buildListenBrainzJson(listOf(t, t), false)).jsonObject
        assertEquals("playing_now", np["listen_type"]?.jsonPrimitive?.content)
        assertFalse(np["payload"]!!.jsonArray[0].jsonObject.containsKey("listened_at"))
        assertEquals("single", single["listen_type"]?.jsonPrimitive?.content)
        assertEquals(1_700_000_500L, single["payload"]!!.jsonArray[0].jsonObject["listened_at"]!!.jsonPrimitive.long)
        assertEquals("import", batch["listen_type"]?.jsonPrimitive?.content)
        assertEquals(2, batch["payload"]!!.jsonArray.size)
        val sigA = signLastFmParams(mapOf("method" to "track.scrobble", "api_key" to "abc", "format" to "json"), "secret")
        val sigB = signLastFmParams(mapOf("api_key" to "abc", "method" to "track.scrobble"), "secret")
        assertEquals(sigA, sigB); assertEquals(32, sigA.length)
    }

    @Test
    fun pairingQrDecoderHandlesMoireGlareAndInvertedMonitorFrames() {
        val payload = "sillyplayer://pair?v=1&host=192.168.1.42:43817&fp=" + "a".repeat(64) + "&token=AbCdEfGhIjKlMnOpQrStUvWx"
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
            payload,
            com.google.zxing.BarcodeFormat.QR_CODE,
            400,
            400,
            mapOf(com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M, com.google.zxing.EncodeHintType.MARGIN to 4),
        )
        val w = 720
        val h = 720
        val ox = (w - matrix.width) / 2
        val oy = (h - matrix.height) / 2
        fun buildFrame(pixelValue: (Int, Int, Boolean) -> Int): ByteBuffer {
            val out = ByteArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dark = x in ox until (ox + matrix.width) && y in oy until (oy + matrix.height) && matrix[x - ox, y - oy]
                    out[y * w + x] = pixelValue(x, y, dark).coerceIn(0, 255).toByte()
                }
            }
            return ByteBuffer.wrap(out)
        }
        val decoder = PairingQrDecoder()
        // monitor moire: alternating high-frequency pixel grid interference
        val moire = buildFrame { x, y, dark ->
            val base = if (dark) 35 else 225
            val ripple = if ((x + y) % 2 == 0) 24 else -24
            base + ripple
        }
        assertEquals(payload, decoder.decode(moire, w, h, w, 1))
        // bright screen glare: washed-out low-contrast range 140 to 205
        val glare = buildFrame { _, _, dark -> if (dark) 142 else 204 }
        assertEquals(payload, decoder.decode(glare, w, h, w, 1))
        // inverted luminance (light modules on dark background)
        val inverted = buildFrame { _, _, dark -> if (dark) 235 else 20 }
        var invDecoded: String? = null
        repeat(3) { if (invDecoded == null) invDecoded = decoder.decode(inverted, w, h, w, 1) }
        assertEquals(payload, invDecoded)
    }
}
