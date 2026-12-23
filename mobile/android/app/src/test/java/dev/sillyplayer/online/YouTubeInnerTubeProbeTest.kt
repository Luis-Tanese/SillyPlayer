package dev.sillyplayer.online

import dev.sillyplayer.data.Source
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
}
