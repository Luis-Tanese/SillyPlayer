package dev.sillyplayer.online

import dev.sillyplayer.data.Source
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class YouTubeInnerTubeProbeTest {
    private fun playerJson(streamUrl: String) =
        """
        {
          "playabilityStatus": {"status": "OK"},
          "videoDetails": {
            "videoId": "qPeEmvDtBf8",
            "title": "Test Song",
            "author": "Test Artist",
            "lengthSeconds": "200",
            "isLiveContent": false
          },
          "streamingData": {
            "adaptiveFormats": [
              {
                "itag": 251,
                "url": "$streamUrl",
                "mimeType": "audio/webm; codecs=\"opus\"",
                "bitrate": 136000,
                "averageBitrate": 136000,
                "contentLength": "3400000"
              }
            ]
          }
        }
        """.trimIndent()

    @Test fun rotatesPoisonedVisitorWhenHeadProbeReturns403() {
        val visitorCounter = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") -> {
                        val n = visitorCounter.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"vis-$n"}}""")
                    }
                    path.startsWith("/player") -> {
                        val vis = request.getHeader("X-Goog-Visitor-Id").orEmpty()
                        val streamUrl = server.url("/stream/$vis").toString()
                        MockResponse().setResponseCode(200).setBody(playerJson(streamUrl))
                    }
                    path == "/stream/vis-1" || path == "/stream/vis-2" -> {
                        assertEquals("HEAD", request.method)
                        MockResponse().setResponseCode(403)
                    }
                    path == "/stream/vis-3" -> {
                        assertEquals("HEAD", request.method)
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertTrue(stream!!.url.endsWith("/stream/vis-3"))
            assertEquals(3, visitorCounter.get())

            // subsequent extraction reuses the verified good visitor without minting a fourth one
            val second = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(second)
            assertTrue(second!!.url.endsWith("/stream/vis-3"))
            assertEquals(3, visitorCounter.get())

            // stale invalidation for an older visitor must not clear the newer good visitor
            yt.invalidateVisitor("vis-1")
            val third = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(third)
            assertEquals(3, visitorCounter.get())
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackCleanlyWhenAllVisitorAttemptsReturn403() {
        val visitorCounter = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") -> {
                        val n = visitorCounter.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"bad-$n"}}""")
                    }
                    path.startsWith("/player") -> {
                        val vis = request.getHeader("X-Goog-Visitor-Id").orEmpty()
                        MockResponse().setResponseCode(200)
                            .setBody(playerJson(server.url("/stream/$vis").toString()))
                    }
                    path.startsWith("/stream/") -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNull(stream)
            assertEquals(5, visitorCounter.get())
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackPromptlyWhenTotalBudgetExpires() {
        val visitorCounter = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") -> {
                        val n = visitorCounter.incrementAndGet()
                        MockResponse().setHeadersDelay(250, TimeUnit.MILLISECONDS)
                            .setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"slow-$n"}}""")
                    }
                    path.startsWith("/player") -> {
                        val vis = request.getHeader("X-Goog-Visitor-Id").orEmpty()
                        MockResponse().setResponseCode(200)
                            .setBody(playerJson(server.url("/stream/$vis").toString()))
                    }
                    path.startsWith("/stream/") -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                visitorTimeoutMs = 400L,
                playerTimeoutMs = 400L,
                probeTimeoutMs = 400L,
                totalBudgetMs = 600L,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val started = System.nanoTime()
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertNull(stream)
            assertTrue("expected prompt fallback under 1800ms, got ${elapsedMs}ms", elapsedMs < 1800L)
            assertTrue("expected fewer than 5 slow retries, got ${visitorCounter.get()}", visitorCounter.get() < 5)
        } finally {
            server.shutdown()
        }
    }

    @Test fun cancellationAbortsStalledVisitorFetchPromptly() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setHeadersDelay(5, TimeUnit.SECONDS)
                    .setResponseCode(200)
                    .setBody("""{"responseContext":{"visitorData":"late-vis"}}""")
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                visitorTimeoutMs = 4_000L,
                playerTimeoutMs = 4_000L,
                probeTimeoutMs = 4_000L,
                totalBudgetMs = 8_000L,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val elapsedMs = runBlocking {
                val started = System.nanoTime()
                val job = async { transport.lookup { yt.extractAudio(source, transport) } }
                delay(150L)
                job.cancel()
                job.join()
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            }
            assertTrue("expected stalled visitor fetch to cancel under 1500ms, got ${elapsedMs}ms", elapsedMs < 1500L)
        } finally {
            server.shutdown()
        }
    }

    @Test fun ageGatedLoginRequiredSkipsVisitorRetries() {
        val seed = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
        val ageGated =
            YouTubeInnerTube.parsePlayerJson(
                """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm your age"}}""",
                "qPeEmvDtBf8",
                seed,
            )
        assertTrue(ageGated is InnerTubeParse.Fallback)
    }

    @Test fun fallsBackToHlsManifestWhenDirectAudioReturns403() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"vis-hls"}}""")
                    path.startsWith("/player") -> {
                        val streamUrl = server.url("/stream/direct").toString()
                        val hlsUrl = server.url("/hls/master.m3u8").toString()
                        val body =
                            """
                            {
                              "playabilityStatus": {"status": "OK"},
                              "videoDetails": {"videoId": "qPeEmvDtBf8", "title": "Song", "author": "Artist", "lengthSeconds": "200", "isLiveContent": false},
                              "streamingData": {
                                "hlsManifestUrl": "$hlsUrl",
                                "adaptiveFormats": [
                                  {"itag": 251, "url": "$streamUrl", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 136000, "averageBitrate": 136000}
                                ]
                              }
                            }
                            """.trimIndent()
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    path == "/stream/direct" -> MockResponse().setResponseCode(403)
                    path == "/hls/master.m3u8" -> MockResponse().setResponseCode(200).setBody("#EXTM3U\n")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = false,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertEquals("HLS", stream!!.delivery)
            assertTrue(stream.url.endsWith("/hls/master.m3u8"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackToIosClientWhenVisionOsFails() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val reqBody = request.body.readUtf8()
                return when {
                    path.startsWith("/visitor") -> {
                        val isIos = reqBody.contains("\"IOS\"")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"${if (isIos) "ios-vis" else "vis-1"}"}}""")
                    }
                    path.startsWith("/player") -> {
                        if (reqBody.contains("\"IOS\"")) {
                            MockResponse().setResponseCode(200)
                                .setBody(playerJson(server.url("/stream/ios-ok").toString()))
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"playabilityStatus":{"status":"UNPLAYABLE"}}""")
                        }
                    }
                    path == "/stream/ios-ok" -> MockResponse().setResponseCode(200)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = true,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertTrue(stream!!.url.endsWith("/stream/ios-ok"))
            assertEquals(IOS_USER_AGENT, stream.headers["User-Agent"])
        } finally {
            server.shutdown()
        }
    }

    @Test fun rejectsHlsManifestWhenSegmentReturns403() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"vis-bad-hls"}}""")
                    path.startsWith("/player") -> {
                        val hlsUrl = server.url("/hls/master.m3u8").toString()
                        val body =
                            """
                            {
                              "playabilityStatus": {"status": "OK"},
                              "videoDetails": {"videoId": "qPeEmvDtBf8", "title": "Song", "author": "Artist", "lengthSeconds": "200", "isLiveContent": false},
                              "streamingData": {
                                "hlsManifestUrl": "$hlsUrl"
                              }
                            }
                            """.trimIndent()
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    path == "/hls/master.m3u8" ->
                        MockResponse().setResponseCode(200)
                            .setBody("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"${server.url("/hls/audio.m3u8")}\"\n")
                    path == "/hls/audio.m3u8" ->
                        MockResponse().setResponseCode(200)
                            .setBody("#EXTM3U\n#EXTINF:5.0,\n${server.url("/hls/seg0.ts")}\n")
                    path == "/hls/seg0.ts" -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = false,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNull(stream)
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackToIosProducerWhenVisionOsReturnsUnplayable() {
        val producerVisitorCounter = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val reqBody = request.body.readUtf8()
                return when {
                    path.startsWith("/visitor") -> {
                        val isProducer = reqBody.contains("\"IOS_PRODUCER\"")
                        val tag = if (isProducer) "iprod-${producerVisitorCounter.incrementAndGet()}" else "vis-1"
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"$tag"}}""")
                    }
                    path.startsWith("/player") -> {
                        if (reqBody.contains("\"IOS_PRODUCER\"")) {
                            val streamUrl = server.url("/stream/iprod-140").toString()
                            val body =
                                """
                                {
                                  "playabilityStatus": {"status": "OK"},
                                  "videoDetails": {"videoId": "L0MK7qz13bU", "title": "Kids Song", "author": "Studio", "lengthSeconds": "220", "isLiveContent": false},
                                  "streamingData": {
                                    "adaptiveFormats": [
                                      {"itag": 140, "url": "$streamUrl", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 129500, "averageBitrate": 129500, "contentLength": "3605403"}
                                    ]
                                  }
                                }
                                """.trimIndent()
                            MockResponse().setResponseCode(200).setBody(body)
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"playabilityStatus":{"status":"UNPLAYABLE","reason":"This video is not available"}}""")
                        }
                    }
                    path == "/stream/iprod-140" -> {
                        assertEquals(IOS_PRODUCER_USER_AGENT, request.getHeader("User-Agent"))
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = true,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=L0MK7qz13bU")
            val first = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(first)
            assertTrue(first!!.url.endsWith("/stream/iprod-140"))
            assertEquals("m4a", first.suffix)
            assertEquals(IOS_PRODUCER_USER_AGENT, first.headers["User-Agent"])
            assertEquals(1, producerVisitorCounter.get())

            // cached ios_producer visitor is reused on the next made-for-kids track
            val second = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(second)
            assertEquals(1, producerVisitorCounter.get())
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackToIosProducerWhenVisionOsDirectReturns403() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val reqBody = request.body.readUtf8()
                return when {
                    path.startsWith("/visitor") -> {
                        val prefix = if (reqBody.contains("\"IOS_PRODUCER\"")) "iprod" else "vis"
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"$prefix-${System.nanoTime()}"}}""")
                    }
                    path.startsWith("/player") -> {
                        if (reqBody.contains("\"IOS_PRODUCER\"")) {
                            MockResponse().setResponseCode(200)
                                .setBody(playerJson(server.url("/stream/iprod-ok").toString()))
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody(playerJson(server.url("/stream/vis-403").toString()))
                        }
                    }
                    path == "/stream/vis-403" -> MockResponse().setResponseCode(403)
                    path == "/stream/iprod-ok" -> MockResponse().setResponseCode(200)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = true,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertTrue(stream!!.url.endsWith("/stream/iprod-ok"))
            assertEquals(IOS_PRODUCER_USER_AGENT, stream.headers["User-Agent"])
        } finally {
            server.shutdown()
        }
    }

    @Test fun prefersHighestQualityDefaultAudioPlaylistInHlsFallback() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"vis-hls-hi"}}""")
                    path.startsWith("/player") -> {
                        val body =
                            """
                            {
                              "playabilityStatus": {"status": "OK"},
                              "videoDetails": {"videoId": "qPeEmvDtBf8", "title": "Song", "author": "Artist", "lengthSeconds": "200", "isLiveContent": false},
                              "streamingData": {
                                "hlsManifestUrl": "${server.url("/hls/master.m3u8")}",
                                "adaptiveFormats": [
                                  {"itag": 251, "url": "${server.url("/stream/403")}", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 136000, "averageBitrate": 136000}
                                ]
                              }
                            }
                            """.trimIndent()
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    path == "/stream/403" -> MockResponse().setResponseCode(403)
                    path == "/hls/master.m3u8" -> {
                        val master =
                            """
                            #EXTM3U
                            #EXT-X-MEDIA:URI="${server.url("/hls/itag/233/index.m3u8")}",TYPE=AUDIO,GROUP-ID="233",NAME="Default",DEFAULT=YES
                            #EXT-X-MEDIA:URI="${server.url("/hls/itag/234/index.m3u8")}",TYPE=AUDIO,GROUP-ID="234",NAME="Default",DEFAULT=YES
                            #EXT-X-MEDIA:URI="${server.url("/hls/itag/234-dub/index.m3u8")}",TYPE=AUDIO,GROUP-ID="234-dub",NAME="Dubbed",DEFAULT=NO
                            """.trimIndent()
                        MockResponse().setResponseCode(200).setBody(master)
                    }
                    path == "/hls/itag/234/index.m3u8" ->
                        MockResponse().setResponseCode(200)
                            .setBody("#EXTM3U\n#EXTINF:5.0,\n${server.url("/hls/seg234.ts")}\n")
                    path == "/hls/seg234.ts" -> MockResponse().setResponseCode(200)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = false,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertEquals("HLS", stream!!.delivery)
            assertTrue("expected 128kbps audio playlist 234, got ${stream.url}", stream.url.endsWith("/hls/itag/234/index.m3u8"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun fallsBackToAlternateAudioContainerWhenPrimaryItagReturns403() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/visitor") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"responseContext":{"visitorData":"vis-alt"}}""")
                    path.startsWith("/player") -> {
                        val body =
                            """
                            {
                              "playabilityStatus": {"status": "OK"},
                              "videoDetails": {"videoId": "qPeEmvDtBf8", "title": "Song", "author": "Artist", "lengthSeconds": "200", "isLiveContent": false},
                              "streamingData": {
                                "adaptiveFormats": [
                                  {"itag": 251, "url": "${server.url("/stream/251")}", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 136000, "averageBitrate": 136000},
                                  {"itag": 140, "url": "${server.url("/stream/140")}", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 129500, "averageBitrate": 129500}
                                ]
                              }
                            }
                            """.trimIndent()
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    path == "/stream/251" -> MockResponse().setResponseCode(403)
                    path == "/stream/140" -> MockResponse().setResponseCode(200)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val yt = YouTubeInnerTube(
                http,
                visitorEndpoint = server.url("/visitor").toString(),
                playerEndpoint = server.url("/player").toString(),
                enableIosFallback = false,
            )
            val source = Source(provider = "youtube", url = "https://www.youtube.com/watch?v=qPeEmvDtBf8")
            val stream = runBlocking { transport.lookup { yt.extractAudio(source, transport) } }
            assertNotNull(stream)
            assertTrue(stream!!.url.endsWith("/stream/140"))
            assertEquals("m4a", stream.suffix)
        } finally {
            server.shutdown()
        }
    }

    @Test fun extractSignedIpFamilyDetectsIpv4AndIpv6OnGoogleVideoOnly() {
        assertEquals(
            4,
            extractSignedIpFamily("https://rr1---sn-test.googlevideo.com/videoplayback?expire=1&ip=203.0.113.10&itag=140"),
        )
        assertEquals(
            6,
            extractSignedIpFamily("https://rr1---sn-test.googlevideo.com/videoplayback?expire=1&ip=2001%3Adb8%3A%3A1&itag=251"),
        )
        assertEquals(
            6,
            extractSignedIpFamily("https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/1/ip/2001:db8::1/itag/234/index.m3u8"),
        )
        assertEquals(
            0,
            extractSignedIpFamily("http://127.0.0.1:8080/videoplayback?ip=203.0.113.10"),
        )
        assertEquals(
            0,
            extractSignedIpFamily("https://example.com/audio.mp3?ip=203.0.113.10"),
        )
    }

    @Test fun resolvePlayableHlsRejectsNonPlaylistHtmlResponse() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/html" -> MockResponse().setResponseCode(200).setBody("<html><body>Captcha</body></html>")
                    "/valid" -> MockResponse().setResponseCode(200).setBody("#EXTM3U\n#EXT-X-TARGETDURATION:5\nseg0.ts\n")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val transport = ExtractorTransport(http)
            val innerTube = YouTubeInnerTube(http)
            assertNull(innerTube.resolvePlayableHls(server.url("/html").toString(), "UA", transport, 2000L))
            assertEquals(
                server.url("/valid").toString(),
                innerTube.resolvePlayableHls(server.url("/valid").toString(), "UA", transport, 2000L),
            )
        } finally {
            server.shutdown()
        }
    }
}
