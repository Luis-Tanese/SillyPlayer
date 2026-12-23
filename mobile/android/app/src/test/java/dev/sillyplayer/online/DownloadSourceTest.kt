package dev.sillyplayer.online

import dev.sillyplayer.data.DownloadJob
import dev.sillyplayer.data.Source
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadSourceTest {
    @Test fun queuedSongKeepsItsLinkAndArtworkSeparateFromAlbumAndDestination() {
        val job = DownloadJob(
            provider = "youtube",
            sourceId = "jNQXAC9IVRw",
            title = "Song",
            url = "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            art = "https://example.org/cover.jpg",
            destination = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
            album = "Album",
            year = 2026,
            trackNumber = 3,
        )
        assertEquals(
            Source(
                provider = job.provider,
                id = job.sourceId,
                title = job.title,
                url = job.url,
                thumbnail = job.art,
                album = job.album,
                year = job.year,
                trackNumber = job.trackNumber,
            ),
            job.toSource(),
        )
    }
}
