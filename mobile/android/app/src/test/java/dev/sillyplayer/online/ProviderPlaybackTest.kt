package dev.sillyplayer.online

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.schabi.newpipe.extractor.NewPipe

// opt in to exercising the real services without requiring an audio device
class ProviderPlaybackTest {
    @Test fun youtube() = checkStream("YouTube", "https://www.youtube.com/watch?v=jNQXAC9IVRw")
    @Test fun soundCloud() = checkStream("SoundCloud", "https://soundcloud.com/forss/flickermood")

    @Test fun youtubeMadeForKids() {
        assumeTrue(System.getenv("SILLYPLAYER_LIVE_ANDROID_TEST") == "1")
        val http = OkHttpClient()
        val transport = ExtractorTransport(http)
        val innerTube = YouTubeInnerTube(http)
        val source = dev.sillyplayer.data.Source(provider = "youtube", url = "https://www.youtube.com/watch?v=L0MK7qz13bU")
        val stream = runBlocking { transport.lookup { innerTube.extractAudio(source, transport) } }
        assertTrue("Expected playable stream for made-for-kids video", stream != null)
        val request = Request.Builder().url(stream!!.url)
            .apply { stream.headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=0-16383")
            .build()
        http.newCall(request).execute().use {
            assertTrue("Made-for-kids audio request returned HTTP ${it.code}", it.isSuccessful)
            assertTrue(it.body!!.byteStream().read() >= 0)
        }
    }

    private fun checkStream(service: String, url: String) {
        assumeTrue(System.getenv("SILLYPLAYER_LIVE_ANDROID_TEST") == "1")
        val http = OkHttpClient()
        val transport = ExtractorTransport(http)
        NewPipe.init(transport)
        val stream = runBlocking {
            transport.lookup {
                val extractor = NewPipe.getService(service).getStreamExtractor(url)
                extractor.fetchPage()
                selectAudio(extractor.audioStreams)
            }
        }
        val request = Request.Builder().url(stream.content)
            .header("User-Agent", "Mozilla/5.0 (Android) SillyPlayer/0.1").header("Range", "bytes=0-1023").build()
        http.newCall(request).execute().use {
            assertTrue("Audio request returned HTTP ${it.code}", it.isSuccessful)
            assertTrue(it.body!!.byteStream().read() >= 0)
        }
    }
}
