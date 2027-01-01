package dev.sillyplayer.data

import dev.sillyplayer.sync.DiscoveryProbe
import java.util.TimeZone
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class NewFeaturesTest {
    @Test
    fun cleanSongTitleStripsJunkAndPreservesMeaningfulSuffixes() {
        assertEquals("Midnight City", cleanSongTitle("Midnight City (Official Audio)"))
        assertEquals("Midnight City", cleanSongTitle("Midnight City (Official Music Video) [HD]"))
        assertEquals("Midnight City", cleanSongTitle("Midnight City [Lyrics]"))
        assertEquals("Midnight City", cleanSongTitle("Midnight City | Official Video"))
        assertEquals("Midnight City (Remix)", cleanSongTitle("Midnight City (Remix) (Official Audio)"))
        assertEquals("Midnight City (Acoustic)", cleanSongTitle("Midnight City (Acoustic)"))
        assertEquals("(Official Video)", cleanSongTitle("(Official Video)"))
    }

    @Test
    fun m3uFormatAndParseRoundTrip() {
        val tracks =
            listOf(
                Track(id = "t1", title = "Song One", artist = "Artist A", duration = 185.4, fileName = "song1.mp3"),
                Track(id = "t2", title = "Song Two", artist = "Unknown artist", duration = 210.0, fileName = "song2.flac"),
            )
        val m3u = formatM3u(tracks)
        assertTrue(m3u.startsWith("#EXTM3U\n"))
        val parsed = parseM3u("\uFEFF" + m3u)
        assertEquals(2, parsed.size)
        assertEquals("song1.mp3", parsed[0].path)
        assertEquals("Artist A", parsed[0].artist)
        assertEquals("Song One", parsed[0].title)
        assertEquals(185, parsed[0].duration)
        assertEquals("song2.flac", parsed[1].path)
        assertEquals("", parsed[1].artist)
        assertEquals("Song Two", parsed[1].title)
    }

    @Test
    fun discoveryRequiresThePairedKeyAndCurrentNonce() {
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val probe = DiscoveryProbe("paired", 1700000000, ByteArray(16) { it.toByte() })
        assertArrayEquals(bytes("5350323f000000006553f100000102030405060708090a0b0c0d0e0f4198f5cfe0992f8ac2f1912d1ff5a781d5c4d1b3a9dc177d3ad60ddcf350f57e"), probe.packet)
        val reply = bytes("53503221ab2984549414d8969fd36ed77df29107c56fae0ba0d81df607b845f84e68896c4e1a")
        assertEquals(43817, probe.replyPort(reply))
        assertNull(DiscoveryProbe("other", 1700000000, ByteArray(16) { it.toByte() }).replyPort(reply))
        assertNull(DiscoveryProbe("paired", 1700000000, ByteArray(16)).replyPort(reply))
        reply[4] = 0
        assertNull(probe.replyPort(reply))
        assertNull(probe.replyPort(byteArrayOf()))
    }

    @Test
    fun computeListeningInsightsSummarizesDayWeekMonth() {
        val tz = TimeZone.getTimeZone("UTC")
        // 2026-06-15 15:00:00 UTC (Monday)
        val nowMs = 1781535600000L
        val t1 = Track(id = "t1", title = "Alpha", artist = "ANGUISH, ily")
        val t2 = Track(id = "t2", title = "Beta", artist = "ANGUISH")
        val plays =
            listOf(
                Play(session = "s1", track = "t1", playedAt = nowMs - 3600_000L, qualified = true), // 14:00 today
                Play(session = "s2", track = "t2", playedAt = nowMs - 1800_000L, qualified = true), // 14:30 today
                Play(session = "s3", track = "t1", playedAt = nowMs - 86400_000L, qualified = true), // yesterday
            )
        val counters =
            listOf(
                Counter(device = "d", track = "t1", plays = 2, milliseconds = 240_000L, lastPlayed = nowMs),
                Counter(device = "d", track = "t2", plays = 1, milliseconds = 120_000L, lastPlayed = nowMs),
            )

        val day = computeListeningInsights("day", plays, counters, listOf(t1, t2), nowMs, tz)
        assertEquals(2L, day.totalPlays)
        assertEquals("ANGUISH", day.topArtistName)
        assertEquals(2L, day.topArtistPlays)
        assertEquals(6, day.buckets.size)
        assertEquals(2, day.buckets[3].count) // 12p..4p block
        assertEquals(2, day.streakDays)

        val week = computeListeningInsights("week", plays, counters, listOf(t1, t2), nowMs, tz)
        assertEquals(3L, week.totalPlays)
        assertEquals(2, week.activeDays)
        assertEquals(7, week.buckets.size)
        assertEquals("Today", week.buckets.last().label)
        assertEquals(2, week.buckets.last().count)
        assertEquals(1, week.buckets[5].count)

        val month = computeListeningInsights("month", plays, counters, listOf(t1, t2), nowMs, tz)
        assertEquals(30, month.buckets.size)
        assertEquals(3L, month.totalPlays)
    }

    @Test
    fun preferencesDefaultsHaveSmartShuffleOffAndEmptyPins() {
        val prefs = Preferences()
        assertFalse(prefs.smartShuffle)
        assertFalse(prefs.allowPlaylistDuplicates)
        assertTrue(prefs.eqPresets.isEmpty())
        assertTrue(prefs.pinnedPlaylists.isEmpty())
        assertTrue(prefs.pinnedArtists.isEmpty())
    }

    @Test
    fun normalizeYoutubeCollectionUrlHandlesMusicLinksAndTrackingParams() {
        assertEquals(
            "https://www.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK",
            dev.sillyplayer.online.normalizeYoutubeCollectionUrl(
                "https://music.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK&drli=1"
            ),
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK",
            dev.sillyplayer.online.normalizeYoutubeCollectionUrl(
                "https://music.youtube.com/playlist/?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK&drli=1"
            ),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=daPIDjeLjPo&list=RDdaPIDjeLjPo",
            dev.sillyplayer.online.normalizeYoutubeCollectionUrl(
                "https://music.youtube.com/watch?v=daPIDjeLjPo&list=RDdaPIDjeLjPo&drli=1"
            ),
        )
    }

    @Test
    fun mergeEqPresetsHandlesLwwUpdatesDeletionsAndNameCollisions() {
        val local =
            listOf(
                EqPreset(id = "p1", name = "Bass", gains = listOf(20f, -20f, 3f), updatedAt = 100L),
                EqPreset(id = "p2", name = "Chill", gains = listOf(1f, 2f), updatedAt = 200L),
            )
        val remote =
            listOf(
                EqPreset(id = "p1", name = "Bass", gains = listOf(4f, 5f, 0f), updatedAt = 300L),
                EqPreset(id = "p2", name = "Chill", gains = emptyList(), updatedAt = 400L, deleted = true),
                EqPreset(id = "p3", name = "Nightcore", gains = listOf(-1f, 0f, 2f), updatedAt = 500L),
            )
        val merged = mergeEqPresets(local, remote)
        val bass = merged.first { it.id == "p1" }
        assertFalse(bass.deleted)
        assertEquals(10, bass.gains.size)
        assertEquals(listOf(4f, 5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), bass.gains)

        val chill = merged.first { it.id == "p2" }
        assertTrue(chill.deleted)

        val nightcore = merged.first { it.id == "p3" }
        assertEquals("Nightcore", nightcore.name)
    }

    @Test
    fun buildAndroidFolderViewHandlesSafTreeAndFileUris() {
        val root =
            Root(
                id = "r1",
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                name = "Music",
            )
        val t1 =
            Track(
                id = "t1",
                title = "Root Song",
                root = "r1",
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Froot.mp3",
            )
        val t2 =
            Track(
                id = "t2",
                title = "Classic Song",
                root = "r1",
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRock%2FClassic%2Fsong.mp3",
            )
        val t3 =
            Track(
                id = "t3",
                title = "Synced Song",
                uri = "file:///data/user/0/dev.sillyplayer/files/music/Synced/Chill/track.m4a",
            )

        val top = buildAndroidFolderView(listOf(t1, t2, t3), listOf(root), "")
        assertEquals(listOf("Music", "Synced"), top.folders.map { it.name })
        assertEquals(2, top.folders.first { it.name == "Music" }.trackCount)
        assertEquals(1, top.folders.first { it.name == "Music" }.subfolderCount)

        val music = buildAndroidFolderView(listOf(t1, t2, t3), listOf(root), "Music")
        assertEquals(1, music.tracks.size)
        assertEquals("Root Song", music.tracks.first().title)
        assertEquals(listOf("Rock"), music.folders.map { it.name })
        assertEquals("", music.parentPath)

        val classic = buildAndroidFolderView(listOf(t1, t2, t3), listOf(root), "Music/Rock/Classic")
        assertEquals(1, classic.tracks.size)
        assertEquals("Classic Song", classic.tracks.first().title)
        assertEquals("Music/Rock", classic.parentPath)
        assertEquals(listOf("Folders", "Music", "Rock", "Classic"), classic.breadcrumbs.map { it.name })

        val chill = buildAndroidFolderView(listOf(t1, t2, t3), listOf(root), "Synced/Chill")
        assertEquals(1, chill.tracks.size)
        assertEquals("Synced Song", chill.tracks.first().title)
    }

    @Test
    fun folderTreePreservesLiteralPlusSignsInSafFolderNames() {
        val root =
            Root(
                id = "r1",
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                name = "Music",
            )
        val track =
            Track(
                id = "tp",
                title = "Plus Song",
                root = "r1",
                uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRock+Pop%2Ftrack.mp3",
            )
        val music = buildAndroidFolderView(listOf(track), listOf(root), "Music")
        assertEquals(listOf("Rock+Pop"), music.folders.map { it.name })
    }

    @Test
    fun mergeEqStateSyncsEnabledPresetGainsAndHandlesRemotePresetChanges() {
        val local = EqStateSync(enabled = false, preset = "Flat", gains = List(10) { 0f }, updatedAt = 100L)
        val remote = EqStateSync(enabled = true, preset = "Bass", gains = listOf(4f, 3f, 2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), updatedAt = 200L)
        val presets = listOf(EqPreset(id = "p1", name = "Bass", gains = listOf(6f, 5f, 4f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), updatedAt = 250L))
        val merged = mergeEqState(local, remote, presets)
        assertTrue(merged.enabled)
        assertEquals("Bass", merged.preset)
        assertEquals(6f, merged.gains[0])

        val afterDelete = mergeEqState(merged, null, listOf(EqPreset(id = "p1", name = "Bass", gains = emptyList(), updatedAt = 300L, deleted = true)))
        assertEquals("Custom", afterDelete.preset)
        assertEquals(6f, afterDelete.gains[0])
    }

    @Test
    fun portableSettingsPreservesPinsSmartShuffleAndEqStateTimestamp() {
        val prefs =
            Preferences(
                smartShuffle = true,
                updateNotifications = false,
                pinnedPlaylists = listOf("pl-1"),
                pinnedArtists = listOf("artist:anguish"),
                eqStateUpdatedAt = 123456L,
            )
        val restored = PortableSettings.from(prefs).applyTo(Preferences())
        assertTrue(restored.smartShuffle)
        assertFalse(restored.updateNotifications)
        assertEquals(listOf("pl-1"), restored.pinnedPlaylists)
        assertEquals(listOf("artist:anguish"), restored.pinnedArtists)
        assertEquals(123456L, restored.eqStateUpdatedAt)
    }

    @Test
    fun canonicalPaletteDeduplicatesAndResolvesLegacyAliases() {
        assertEquals("Catppuccin", dev.sillyplayer.ui.canonicalPalette("Catppuccin Mocha"))
        assertEquals("Gruvbox", dev.sillyplayer.ui.canonicalPalette("Gruvbox Dark"))
        assertEquals("Solarized", dev.sillyplayer.ui.canonicalPalette("Solarized Light"))
        assertEquals(dev.sillyplayer.ui.Palettes.size, dev.sillyplayer.ui.Palettes.values.toSet().size)
    }

    @Test
    fun extractSourceMetadataParsesSillyPlayerCommentsPurlAndFilenames() {
        val fromComment =
            extractSourceMetadata(
                listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ · Uploader: Rick · Original title: Never Gonna Give You Up"),
                "renamed.mp3",
            )
        assertNotNull(fromComment)
        assertEquals("youtube", fromComment!!.provider)
        assertEquals("dQw4w9WgXcQ", fromComment.itemId)
        assertEquals("Rick", fromComment.uploader)
        assertEquals("Never Gonna Give You Up", fromComment.title)

        val fromFile = extractSourceMetadata(emptyList(), "G.H.O.S.T. [aBcDeFgHiJk] 1234abcd.opus")
        assertNotNull(fromFile)
        assertEquals("youtube", fromFile!!.provider)
        assertEquals("aBcDeFgHiJk", fromFile.itemId)
        assertEquals("https://www.youtube.com/watch?v=aBcDeFgHiJk", fromFile.url)

        val fromSoundCloud = extractSourceMetadata(listOf("https://soundcloud.com/artist/track"), "track.mp3")
        assertNotNull(fromSoundCloud)
        assertEquals("soundcloud", fromSoundCloud!!.provider)
    }

    @Test
    fun perceptualFadeGainUsesSmoothQuadraticCurveAndClampsBounds() {
        assertEquals(0f, dev.sillyplayer.media.perceptualFadeGain(-0.5f), 0.0001f)
        assertEquals(0f, dev.sillyplayer.media.perceptualFadeGain(0f), 0.0001f)
        assertEquals(0.0625f, dev.sillyplayer.media.perceptualFadeGain(0.25f), 0.0001f)
        assertEquals(0.25f, dev.sillyplayer.media.perceptualFadeGain(0.5f), 0.0001f)
        assertEquals(1f, dev.sillyplayer.media.perceptualFadeGain(1f), 0.0001f)
        assertEquals(1f, dev.sillyplayer.media.perceptualFadeGain(2f), 0.0001f)
    }

    @Test
    fun transitionBoundaryAndFadeInHoldPreventVolumeSpikes() {
        // crossfade > 0 must always pause at end of media item to drain AudioTrack before next track starts
        assertTrue(dev.sillyplayer.media.shouldPauseAtMediaBoundary("music", 3000, 1f, false, 100f, 1f, false, 100f))
        assertFalse(dev.sillyplayer.media.shouldPauseAtMediaBoundary("music", 0, 1f, false, 100f, 1f, false, 100f))
        assertTrue(dev.sillyplayer.media.shouldPauseAtMediaBoundary("music", 0, 1f, false, 100f, 1.25f, false, 100f))
        assertFalse(dev.sillyplayer.media.shouldPauseAtMediaBoundary("online", 3000, 1f, false, 100f, 1f, false, 100f))

        // selectMusic fadeIn and awaitingFadeInStart must survive asynchronous REASON_SEEK transition callbacks
        assertTrue(dev.sillyplayer.media.shouldHoldTransitionFadeIn(3000, selectFade = true, awaitingFadeInStart = false, playWhenReady = false, isAutoOrRepeat = false))
        assertTrue(dev.sillyplayer.media.shouldHoldTransitionFadeIn(3000, selectFade = false, awaitingFadeInStart = true, playWhenReady = true, isAutoOrRepeat = false))
        assertFalse(dev.sillyplayer.media.shouldHoldTransitionFadeIn(3000, selectFade = false, awaitingFadeInStart = false, playWhenReady = true, isAutoOrRepeat = false))
        assertFalse(dev.sillyplayer.media.shouldHoldTransitionFadeIn(0, selectFade = true, awaitingFadeInStart = true, playWhenReady = true, isAutoOrRepeat = true))
    }

    @Test
    fun i18nResolvesCodesInterpolatesAndPersistsLanguage() {
        assertEquals("pt-BR", I18nCatalog.resolveLanguageCode("pt_BR", "en-US", listOf("en", "pt-BR")))
        assertEquals("pt", I18nCatalog.resolveLanguageCode("system", "pt-BR", listOf("en", "pt")))
        assertEquals("en", I18nCatalog.resolveLanguageCode("ja", "ja-JP", listOf("en")))
        val parsed = I18nCatalog.parseCatalogJson("""{"_meta":{"name":"Test"},"hello":"Hi {name}!"}""")
        assertEquals(mapOf("hello" to "Hi {name}!"), parsed)
        val strings = I18nStrings("test", "test", parsed, mapOf("fallback" to "Fallback"))
        assertEquals("Hi Luis!", strings.t("hello", "name" to "Luis"))
        assertEquals("Fallback", strings.t("fallback"))
        assertEquals("missing.key", strings.t("missing.key"))

        val restored = PortableSettings.from(Preferences(language = "pt-BR")).applyTo(Preferences())
        assertEquals("pt-BR", restored.language)
    }

    @Test
    fun migration1To2DeclaresAllSecondaryIndexes() {
        assertEquals(1, LibraryDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, LibraryDatabase.MIGRATION_1_2.endVersion)
        val statements = LibraryDatabase.MIGRATION_1_2_STATEMENTS
        val expected = listOf(
            "index_tracks_deleted_mergedInto_added",
            "index_tracks_uri",
            "index_tracks_hash",
            "index_plays_qualified_playedAt",
            "index_plays_qualified_track_playedAt",
            "index_outbox_peer_entity_key",
            "index_outbox_peer_created",
            "index_outbox_key",
            "index_replicas_key",
            "index_conflicts_peer_entity_key",
            "index_conflicts_key",
        )
        assertEquals(expected.size, statements.size)
        for (name in expected) {
            assertTrue("Missing index $name", statements.any { it.contains("`$name`") && it.startsWith("CREATE INDEX IF NOT EXISTS ") })
        }
    }

    @Test
    fun smartShuffleLargeLibraryAndSingleArtistAreExactPermutations() {
        val now = 1_700_000_000_000L
        val entries =
            List(1500) { i ->
                val t = Track(id = "t$i", title = "Song $i", artist = "Artist ${i % 30}")
                QueueEntry(id = "e$i", track = t, trackId = t.id)
            }
        val lastPlayed = entries.associate { it.trackId to (now - (it.trackId.removePrefix("t").toLong() % 10L) * 86_400_000L) }
        val order =
            dev.sillyplayer.media.smartShuffledQueueOrder(
                entries = entries,
                index = 0,
                previous = emptyList(),
                lastPlayedByTrack = lastPlayed,
                nowMs = now,
                random = kotlin.random.Random(42),
            )
        assertEquals(1500, order.size)
        assertEquals("e0", order.first())
        assertEquals(1500, order.toSet().size)
        val byId = entries.associateBy { it.id }
        for (i in 1 until order.size) {
            assertNotEquals(byId.getValue(order[i]).track.artist, byId.getValue(order[i - 1]).track.artist)
        }

        val mono = List(200) { i ->
            val t = Track(id = "m$i", title = "Song $i", artist = "Solo Artist")
            QueueEntry(id = "me$i", track = t, trackId = t.id)
        }
        val monoOrder =
            dev.sillyplayer.media.smartShuffledQueueOrder(
                entries = mono,
                index = 0,
                previous = emptyList(),
                lastPlayedByTrack = emptyMap(),
                nowMs = now,
                random = kotlin.random.Random(7),
            )
        assertEquals(200, monoOrder.size)
        assertEquals(200, monoOrder.toSet().size)
    }

    @Test
    fun thumbnailCandidatesFastPathsLocalUrisAndInsightsReusesCalendar() {
        assertEquals(
            listOf("file:///data/user/0/dev.sillyplayer/files/art/indexed/abc.img"),
            dev.sillyplayer.online.thumbnailCandidates("file:///data/user/0/dev.sillyplayer/files/art/indexed/abc.img"),
        )
        assertEquals(
            listOf("content://media/external/audio/albumart/1"),
            dev.sillyplayer.online.thumbnailCandidates("content://media/external/audio/albumart/1"),
        )

        val tz = java.util.TimeZone.getTimeZone("UTC")
        val now = 1_700_050_000_000L // midday UTC
        val track = Track(id = "t1", title = "Track 1", artist = "Artist A")
        val plays =
            List(600) { i ->
                Play(session = "s$i", track = "t1", playedAt = now - (i % 5) * 86_400_000L, heardMs = 60_000L, qualified = true)
            }
        val insights = computeListeningInsights("week", plays, emptyList(), listOf(track), nowMs = now, timeZone = tz)
        assertEquals(600L, insights.totalPlays)
        assertEquals(5, insights.activeDays)
        assertEquals(5, insights.streakDays)
        assertEquals("Artist A", insights.topArtistName)
    }

    @Test
    fun equalizerProcessorPassthroughGainOnlyAndStereoEqWorkCleanly() {
        val proc = dev.sillyplayer.media.EqualizerProcessor()
        val format = androidx.media3.common.audio.AudioProcessor.AudioFormat(48000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT)
        proc.configure(format)
        proc.flush()

        fun makePcm(samples: ShortArray): java.nio.ByteBuffer =
            java.nio.ByteBuffer.allocateDirect(samples.size * 2)
                .order(java.nio.ByteOrder.nativeOrder())
                .apply {
                    for (s in samples) putShort(s)
                    flip()
                }

        fun readShorts(buf: java.nio.ByteBuffer): ShortArray {
            val out = ShortArray(buf.remaining() / 2)
            buf.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().get(out)
            return out
        }

        val input = ShortArray(128) { i -> (kotlin.math.sin(i * 0.15) * 10000.0).toInt().toShort() }
        // 1. passthrough path
        proc.settings.set(dev.sillyplayer.media.EqSettings(enabled = false))
        proc.signalGain = 1f
        proc.queueInput(makePcm(input))
        val passOut = readShorts(proc.output)
        assertArrayEquals(input, passOut)

        // 2. gain-only path (2x boost with clipping clamp)
        proc.signalGain = 2f
        val gainInput = shortArrayOf(1000, -1000, 20000, -20000)
        proc.queueInput(makePcm(gainInput))
        val gainOut = readShorts(proc.output)
        assertArrayEquals(shortArrayOf(2000, -2000, 32767, -32768), gainOut)

        // 3. stereo 10-band EQ path
        proc.signalGain = 1f
        proc.settings.set(dev.sillyplayer.media.EqSettings(enabled = true, gains = listOf(6f, 4f, 2f, 0f, -2f, 0f, 3f, 4f, 2f, 0f)))
        proc.queueInput(makePcm(input))
        val eqOut = readShorts(proc.output)
        assertEquals(input.size, eqOut.size)
        assertTrue(eqOut.any { it.toInt() != 0 })
        proc.flush()
    }

    @Test
    fun copyAndSha256MatchesStandaloneSha256AndPreservesBytes() {
        val payload = ByteArray(300 * 1024) { i -> ((i * 31 + 7) and 0xff).toByte() }
        val expected = java.io.ByteArrayInputStream(payload).sha256()
        val copied = java.io.ByteArrayOutputStream()
        val actual = java.io.ByteArrayInputStream(payload).copyAndSha256(copied)
        assertEquals(expected, actual)
        assertArrayEquals(payload, copied.toByteArray())
    }

    @Test
    fun resolveDownloadArtistFallsBackToUploaderOnlyWhenEnabled() {
        assertEquals("Real Artist", resolveDownloadArtist("Real Artist", "Uploader Channel", true))
        assertEquals("Real Artist", resolveDownloadArtist("Real Artist", "Uploader Channel", false))
        assertEquals("Uploader Channel", resolveDownloadArtist("", "Uploader Channel", true))
        assertEquals("Uploader Channel", resolveDownloadArtist("Unknown artist", "Uploader Channel", true))
        assertEquals("Unknown artist", resolveDownloadArtist("", "Uploader Channel", false))
        assertEquals("Unknown artist", resolveDownloadArtist("Unknown artist", "Uploader Channel", false))
        assertEquals("Unknown artist", resolveDownloadArtist("", "   ", true))

        assertTrue(Preferences().useUploaderAsArtist)
        val restored = PortableSettings.from(Preferences(useUploaderAsArtist = false)).applyTo(Preferences())
        assertFalse(restored.useUploaderAsArtist)
    }

    @Test
    fun onlineTransportSubtitlesAndRelativeSeekClampBounds() {
        assertEquals("YouTube", dev.sillyplayer.media.onlineProviderLabel("youtube"))
        assertEquals("YouTube", dev.sillyplayer.media.onlineProviderLabel("youtube-video"))
        assertEquals("SoundCloud", dev.sillyplayer.media.onlineProviderLabel("soundcloud"))
        assertEquals("Direct Link", dev.sillyplayer.media.onlineProviderLabel("direct"))

        assertEquals("Podcast Host · YouTube", dev.sillyplayer.media.onlineTrackSubtitle("Podcast Host", "Unknown artist", "youtube"))
        assertEquals("Artist Name · SoundCloud", dev.sillyplayer.media.onlineTrackSubtitle("", "Artist Name", "soundcloud"))
        assertEquals("Direct Link", dev.sillyplayer.media.onlineTrackSubtitle("", "Unknown artist", "direct"))

        assertEquals(0L, dev.sillyplayer.media.clampRelativeSeek(5_000L, -15_000L, 60_000L))
        assertEquals(20_000L, dev.sillyplayer.media.clampRelativeSeek(5_000L, 15_000L, 60_000L))
        assertEquals(60_000L, dev.sillyplayer.media.clampRelativeSeek(55_000L, 15_000L, 60_000L))
        assertEquals(25_000L, dev.sillyplayer.media.clampRelativeSeek(10_000L, 15_000L, 0L))
    }

    @Test
    fun selectiveSyncCatalogParsingScopeFilteringAndRemapPreserveSelection() {
        val raw =
            JsonCodec.parseToJsonElement(
                """{"deviceId":"desk-1","tracks":[{"id":"t1","title":"Song A","artist":"Artist A","audioSize":1234,"available":true}],"collections":[{"id":"c1","name":"Favorites","kind":"playlist","trackIds":["t1"]}]}"""
            ) as kotlinx.serialization.json.JsonObject
        val catalog = dev.sillyplayer.sync.parseRemoteCatalog(raw)
        assertEquals("desk-1", catalog.deviceId)
        assertEquals(1, catalog.tracks.size)
        assertEquals("Song A", catalog.tracks.first().title)
        assertEquals(1, catalog.collections.size)
        assertEquals(listOf("t1"), catalog.collections.first().trackIds)

        val scope = dev.sillyplayer.sync.parseSelectedScope("""["track:t1","collection:c1"]""")
        assertEquals(setOf("t1"), scope.trackIds)
        assertEquals(setOf("c1"), scope.collectionIds)

        val remappedTrack = dev.sillyplayer.sync.remapSelectedScope("""["track:old-1","collection:c1"]""", "tracks", "old-1", "canon-1")
        assertEquals(setOf("canon-1"), dev.sillyplayer.sync.parseSelectedScope(remappedTrack).trackIds)
        val remappedCol = dev.sillyplayer.sync.remapSelectedScope(remappedTrack, "collections", "c1", "c-canon")
        assertEquals(setOf("c-canon"), dev.sillyplayer.sync.parseSelectedScope(remappedCol).collectionIds)

        val peer = Peer("desk-1", "PC", "127.0.0.1:43817", "a".repeat(64), "cred", allMedia = false, selected = """["track:t1"]""")
        val tracks = listOf(Track(id = "t1", title = "A"), Track(id = "t2", title = "B"))
        assertEquals(listOf("t1"), dev.sillyplayer.sync.selectedSyncTracks(peer, tracks, emptyList()).map { it.id })
    }

    @Test
    fun lyricsParserHandlesSyncedDetectionScalingCreditsAndPlausibility() {
        assertFalse(LyricsParser.looksSynced("[Verse 1]\nHello world\n[Chorus]\nSing along"))
        assertTrue(LyricsParser.looksSynced("[00:10.00]First line\n[00:15.50]Second line"))
        val lrc =
            """
            [offset:+250]
            [length:03:20.00]
            [00:10.00][00:40.00]Chorus line
            [00:20.00]Verse line
            [00:25.00]Synced by Someone
            [03:10.00]Outro line
            """.trimIndent()
        val parsed = LyricsParser.parse(lrc, trackDurationSec = 160.0)
        assertTrue(parsed.synced)
        assertEquals(250, parsed.tagOffsetMs)
        assertEquals(200000, parsed.lengthMs)
        // 4 lines after stripping credit line and expanding multi-timestamp chorus
        assertEquals(4, parsed.lines.size)
        // timestamps scaled by 160 / 200 = 0.8 for nightcore/sped-up playback
        assertEquals(8000, parsed.lines[0].timeMs)
        assertEquals("Chorus line", parsed.lines[0].text)
        assertEquals(16000, parsed.lines[1].timeMs)
        assertEquals(32000, parsed.lines[2].timeMs)
        assertEquals(152000, parsed.lines[3].timeMs)
        assertTrue(LyricsParser.isPlausible(parsed, 160.0))
        assertTrue(LyricsParser.timelineMisfit(parsed, 160.0) < 0.1)

        val tooShort = LyricsParser.parse("[00:10.00]A\n[00:30.00]B\n")
        assertFalse(LyricsParser.isPlausible(tooShort, 180.0))
        assertTrue(LyricsParser.timelineMisfit(tooShort, 180.0) > 0.5)
    }

    @Test
    fun spotifyFetcherParsesLinksAndMatcherPrefersCleanTopicMatch() {
        val id = "37i9dQZF1DXcBWIGoYBM5M"
        assertEquals("playlist", dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://open.spotify.com/playlist/$id?si=abc")?.kind)
        assertEquals("album", dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://open.spotify.com/album/$id")?.kind)
        assertEquals("track", dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://open.spotify.com/track/$id")?.kind)
        assertEquals("playlist", dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://open.spotify.com/intl-de/playlist/$id")?.kind)
        val uri = dev.sillyplayer.online.SpotifyFetcher.parseUrl("spotify:track:$id")
        assertEquals("track", uri?.kind)
        assertEquals("https://open.spotify.com/track/$id", uri?.url)
        assertEquals("short", dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://spotify.link/abc123")?.kind)
        assertNull(dev.sillyplayer.online.SpotifyFetcher.parseUrl("https://example.com/playlist/$id"))
        assertNull(dev.sillyplayer.online.SpotifyFetcher.parseUrl("not a url"))

        val target =
            dev.sillyplayer.online.SpotifyMatcher.Target(
                title = "Midnight City",
                artist = "M83",
                artists = listOf("M83"),
                durationSec = 243.0,
            )
        val candidates =
            listOf(
                dev.sillyplayer.online.SpotifyMatcher.Candidate("c0", "Midnight City (Live Remix)", "Fan Channel", "https://youtube.com/watch?v=0", 243.0, 500_000L, false),
                dev.sillyplayer.online.SpotifyMatcher.Candidate("c1", "Midnight City", "M83 - Topic", "https://youtube.com/watch?v=1", 243.0, 100_000L, true),
                dev.sillyplayer.online.SpotifyMatcher.Candidate("c2", "Midnight City", "M83 - Topic", "https://youtube.com/watch?v=2", 420.0, 900_000L, true),
            )
        assertTrue(
            dev.sillyplayer.online.SpotifyMatcher.scoreCandidate(target, candidates[1]) >
                dev.sillyplayer.online.SpotifyMatcher.scoreCandidate(target, candidates[0])
        )
        assertTrue(dev.sillyplayer.online.SpotifyMatcher.scoreCandidate(target, candidates[2]) < 0.0)
        assertEquals(1, dev.sillyplayer.online.SpotifyMatcher.pickBest(target, candidates))
    }

    @Test
    fun youtubeInnerTubeParsesVisionOsStreamsAndSkipsNonDefaultDubs() {
        assertEquals("qPeEmvDtBf8", dev.sillyplayer.online.YouTubeInnerTube.extractVideoId("https://www.youtube.com/watch?v=qPeEmvDtBf8&t=12"))
        assertEquals("qPeEmvDtBf8", dev.sillyplayer.online.YouTubeInnerTube.extractVideoId("https://music.youtube.com/watch?v=qPeEmvDtBf8"))
        assertEquals("qPeEmvDtBf8", dev.sillyplayer.online.YouTubeInnerTube.extractVideoId("https://youtu.be/qPeEmvDtBf8"))
        assertEquals("qPeEmvDtBf8", dev.sillyplayer.online.YouTubeInnerTube.extractVideoId("https://www.youtube.com/shorts/qPeEmvDtBf8"))
        assertNull(dev.sillyplayer.online.YouTubeInnerTube.extractVideoId("https://example.com/watch?v=qPeEmvDtBf8"))

        val json =
            """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {
                "videoId": "qPeEmvDtBf8",
                "title": "Memories of You - Lyrics Français - Persona 3 Reload",
                "author": "Persora",
                "lengthSeconds": "396",
                "isLiveContent": false,
                "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/qPeEmvDtBf8/hqdefault.jpg", "width": 480}]}
              },
              "streamingData": {
                "adaptiveFormats": [
                  {"itag": 140, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=140", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 130000, "averageBitrate": 129500, "contentLength": "6398610", "audioTrack": {"audioIsDefault": true}},
                  {"itag": 251, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=251-dub", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "averageBitrate": 155000, "contentLength": "7000000", "audioTrack": {"audioIsDefault": false}},
                  {"itag": 251, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=251-orig", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 148345, "averageBitrate": 136000, "contentLength": "6655823", "audioTrack": {"audioIsDefault": true}}
                ]
              }
            }
            """.trimIndent()
        val seed = Source("youtube", "qPeEmvDtBf8", "", "", "", "https://www.youtube.com/watch?v=qPeEmvDtBf8")
        val parsed = dev.sillyplayer.online.YouTubeInnerTube.parsePlayerJson(json, "qPeEmvDtBf8", seed)
        assertTrue(parsed is dev.sillyplayer.online.InnerTubeParse.Success)
        val stream = (parsed as dev.sillyplayer.online.InnerTubeParse.Success).stream
        assertEquals("Memories of You - Lyrics Français - Persona 3 Reload", stream.source.title)
        assertEquals("Persora", stream.source.uploader)
        assertTrue(stream.url.contains("itag=251-orig"))
        assertEquals("webm", stream.suffix)
        assertEquals(6655823L, stream.contentLength)
        assertEquals(dev.sillyplayer.online.VISIONOS_USER_AGENT, stream.headers["User-Agent"])

        val live = dev.sillyplayer.online.YouTubeInnerTube.parsePlayerJson(
            """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"qPeEmvDtBf8","isLiveContent":true}}""",
            "qPeEmvDtBf8",
            seed,
        )
        assertTrue(live is dev.sillyplayer.online.InnerTubeParse.Fatal)

        val login = dev.sillyplayer.online.YouTubeInnerTube.parsePlayerJson(
            """{"playabilityStatus":{"status":"LOGIN_REQUIRED"}}""",
            "qPeEmvDtBf8",
            seed,
        )
        assertTrue(login is dev.sillyplayer.online.InnerTubeParse.NeedsVisitorRefresh)
    }

    @Test
    fun transferAudioWithKnownLengthDownloadsParallelSlicesWithoutProbe() = kotlinx.coroutines.runBlocking {
        val payload = ByteArray(1_300_000) { ((it * 31) and 0xFF).toByte() }
        val rangeRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val range = request.getHeader("Range").orEmpty()
                val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)
                    ?: return okhttp3.mockwebserver.MockResponse().setResponseCode(400)
                rangeRequests.incrementAndGet()
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
                val slice = payload.copyOfRange(start, end + 1)
                return okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        val tempDir = java.nio.file.Files.createTempDirectory("silly-transfer-test").toFile()
        try {
            val out = java.io.File(tempDir, "audio.webm")
            val http = okhttp3.OkHttpClient()
            dev.sillyplayer.online.transferAudio(
                http,
                server.url("/videoplayback").toString(),
                mapOf("User-Agent" to dev.sillyplayer.online.VISIONOS_USER_AGENT),
                out,
                youtube = true,
                knownLength = payload.size.toLong(),
            ) { _, _ -> }
            assertEquals(payload.size.toLong(), out.length())
            assertArrayEquals(payload, out.readBytes())
            // 1.3 MB / 512 KiB = exactly 3 parallel ranged slices (no extra 256 KiB serial probe)
            assertEquals(3, rangeRequests.get())
        } finally {
            tempDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun listenBrainzHttp400RetriesEntriesIndividuallyAndPreservesGoodListens() {
        val batch =
            listOf(
                dev.sillyplayer.online.PendingScrobble("listenbrainz", "Good 1", "Artist", "", 120, 1700000001L),
                dev.sillyplayer.online.PendingScrobble("listenbrainz", "Bad Entry", "Artist", "", 120, 1700000002L),
                dev.sillyplayer.online.PendingScrobble("listenbrainz", "Good 3", "Artist", "", 120, 1700000003L),
                dev.sillyplayer.online.PendingScrobble("listenbrainz", "Good 4", "Artist", "", 120, 1700000004L),
            )
        val accepted = mutableListOf<String>()
        val outcome =
            dev.sillyplayer.online.submitListenBrainzWithFallback(batch) { items ->
                if (items.any { it.title == "Bad Entry" }) 400
                else {
                    accepted += items.map { it.title }
                    200
                }
            }
        assertFalse(outcome.authRejected)
        assertEquals(setOf(0, 1, 2, 3), outcome.droppedIndices)
        assertEquals(listOf("Good 1", "Good 3", "Good 4"), accepted)

        // server 500 mid-retry keeps remaining entries queued
        var calls = 0
        val partial =
            dev.sillyplayer.online.submitListenBrainzWithFallback(batch) { items ->
                calls++
                when {
                    items.size > 1 -> 400
                    calls == 4 -> 500
                    items.single().title == "Bad Entry" -> 400
                    else -> 200
                }
            }
        assertFalse(partial.authRejected)
        assertEquals(setOf(0, 1), partial.droppedIndices)

        // auth 401 mid-retry stops immediately and flags rejection
        calls = 0
        val authFail =
            dev.sillyplayer.online.submitListenBrainzWithFallback(batch) { items ->
                calls++
                when {
                    items.size > 1 -> 400
                    calls == 3 -> 401
                    else -> 200
                }
            }
        assertTrue(authFail.authRejected)
        assertEquals(setOf(0), authFail.droppedIndices)

        // single-entry 400 drops directly without redundant retry
        var singleAttempts = 0
        val singleOutcome =
            dev.sillyplayer.online.submitListenBrainzWithFallback(listOf(batch[1])) {
                singleAttempts++
                400
            }
        assertEquals(1, singleAttempts)
        assertEquals(setOf(0), singleOutcome.droppedIndices)
    }

    @Test
    fun smartShuffleHidesAndSkipsBlacklistedTracksOnNextAndPrevious() {
        val entries =
            listOf("a", "b", "c", "d", "e").map { id ->
                QueueEntry(id = "e-$id", track = Track(id = id, title = "Song $id", artist = "Artist $id"), trackId = id)
            }
        val exclTracks = setOf("c")
        val exclArtists = setOf("artist d")
        val isExcl: (Track) -> Boolean = { t ->
            dev.sillyplayer.media.isExcludedFromSmartShuffle(t, exclTracks, exclArtists)
        }
        val order =
            dev.sillyplayer.media.smartShuffledQueueOrder(
                entries = entries,
                index = 0,
                previous = emptyList(),
                lastPlayedByTrack = emptyMap(),
                random = kotlin.random.Random(1),
                excludedTrackIds = exclTracks,
                excludedArtists = setOf("Artist d"),
            )
        // full shuffle order keeps all 5 entries with excluded parked at the end
        assertEquals(5, order.size)
        assertEquals(setOf("e-c", "e-d"), order.takeLast(2).toSet())

        // visible upcoming queue hides excluded tracks during Smart Shuffle
        val visible = dev.sillyplayer.media.visibleUpcomingPlaybackQueue(entries, 0, 2, order, true, isExcl)
        assertEquals(3, visible.size)
        assertTrue(visible.none { it.trackId == "c" || it.trackId == "d" })

        // stepping backward from index 0 skips the excluded tail parked at the end
        val (prevIdx, _) = dev.sillyplayer.media.smartShuffleStepTarget(entries, 0, order, forward = false, isExcluded = isExcl)
        assertFalse(isExcl(entries[prevIdx].track))

        // stepping forward from the last eligible entry triggers reshuffle instead of entering the excluded tail
        val lastEligibleId = order[2]
        val lastEligibleIdx = entries.indexOfFirst { it.id == lastEligibleId }
        val (nextIdx, needsReshuffle) =
            dev.sillyplayer.media.smartShuffleStepTarget(entries, lastEligibleIdx, order, forward = true, isExcluded = isExcl)
        assertTrue(needsReshuffle)
        assertFalse(isExcl(entries[nextIdx].track))

        // when every track is excluded, visible queue and stepping fall back to all tracks
        val allExcl: (Track) -> Boolean = { true }
        assertEquals(5, dev.sillyplayer.media.visibleUpcomingPlaybackQueue(entries, 0, 2, order, true, allExcl).size)
        val (fallbackIdx, fallbackReshuffle) =
            dev.sillyplayer.media.smartShuffleStepTarget(entries, 0, order, forward = true, isExcluded = allExcl)
        assertFalse(fallbackReshuffle)
        assertTrue(fallbackIdx in entries.indices)
    }

    private fun testUrlFingerprint(url: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun transferAudioCleansUpAndIgnoresStaleSparseSlicesFileOnRetry() {
        val payload = ByteArray(600 * 1024) { ((it * 29 + 3) and 0xFF).toByte() }
        val failSlice = java.util.concurrent.atomic.AtomicBoolean(true)
        val saw416 = java.util.concurrent.atomic.AtomicBoolean(false)
        val rangeRe = Regex("bytes=(\\d+)-(\\d*)")
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val range = request.getHeader("Range").orEmpty()
                val match = rangeRe.matchEntire(range)
                    ?: return okhttp3.mockwebserver.MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                if (start >= payload.size) {
                    saw416.set(true)
                    return okhttp3.mockwebserver.MockResponse()
                        .setResponseCode(416)
                        .setHeader("ETag", "\"v1\"")
                        .setHeader("Content-Range", "bytes */${payload.size}")
                }
                if (failSlice.get() && start > 0) {
                    return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                }
                val endRaw = match.groupValues[2]
                val end = if (endRaw.isEmpty()) payload.size - 1 else endRaw.toInt().coerceAtMost(payload.size - 1)
                val slice = payload.copyOfRange(start, end + 1)
                return okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        val tempDir = java.nio.file.Files.createTempDirectory("silly-slices-test").toFile()
        try {
            val out = java.io.File(tempDir, "song.mp3")
            val slicesFile = java.io.File(tempDir, "song.mp3.slices")
            val validator = java.io.File(tempDir, "song.mp3.etag")
            val url = server.url("/song.mp3").toString()
            val http = okhttp3.OkHttpClient()

            kotlinx.coroutines.runBlocking {
                // non-transient 404 aborts the parallel slice immediately after the 256 KiB probe
                var failed = false
                try {
                    dev.sillyplayer.online.transferAudio(http, url, emptyMap(), out, youtube = false) { _, _ -> }
                } catch (e: dev.sillyplayer.sync.SyncHttpException) {
                    failed = e.status == 404
                }
                assertTrue(failed)
                assertEquals(256L * 1024L, out.length())
                assertFalse(slicesFile.exists())

                // retrying against a healthy server resumes cleanly to the exact bytes
                failSlice.set(false)
                dev.sillyplayer.online.transferAudio(http, url, emptyMap(), out, youtube = false) { _, _ -> }
                assertFalse(saw416.get())
                assertFalse(slicesFile.exists())
                assertEquals(payload.size.toLong(), out.length())
                assertArrayEquals(payload, out.readBytes())

                // leftover staging file alongside a zero-padded full-length file must force a clean restart
                out.writeBytes(ByteArray(payload.size))
                validator.writeText("\"v1\"")
                slicesFile.writeBytes(ByteArray(128))
                saw416.set(false)
                dev.sillyplayer.online.transferAudio(http, url, emptyMap(), out, youtube = false) { _, _ -> }
                assertFalse(saw416.get())
                assertFalse(slicesFile.exists())
                assertEquals(payload.size.toLong(), out.length())
                assertArrayEquals(payload, out.readBytes())
            }
        } finally {
            tempDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun transferAudioTruncatesBeforeProbeRetryToAvoidDuplicateBytes() {
        val payload = ByteArray(100_000) { ((it * 37 + 13) and 0xFF).toByte() }
        val prefixLen = 30_000
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val wrotePartialDuringFirstAttempt = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (request.getHeader("Range") != "bytes=$prefixLen-") {
                    return okhttp3.mockwebserver.MockResponse().setResponseCode(400)
                }
                val attempt = attempts.incrementAndGet()
                val tail = payload.copyOfRange(prefixLen, payload.size)
                val resp = okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
                    .setHeader("Content-Range", "bytes $prefixLen-${payload.size - 1}/${payload.size}")
                    .setBody(okio.Buffer().write(tail))
                if (attempt == 1) {
                    resp.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                return resp
            }
        }
        server.start()
        val tempDir = java.nio.file.Files.createTempDirectory("silly-probe-retry-test").toFile()
        try {
            val url = server.url("/track.mp3").toString()
            val out = java.io.File(tempDir, "track.mp3")
            out.writeBytes(payload.copyOfRange(0, prefixLen))
            java.io.File(tempDir, "track.mp3.etag").writeText("\"v1\"")
            java.io.File(tempDir, "track.mp3.source").writeText(testUrlFingerprint(url))
            val http = okhttp3.OkHttpClient()

            kotlinx.coroutines.runBlocking {
                dev.sillyplayer.online.transferAudio(http, url, emptyMap(), out, youtube = false) { done, _ ->
                    if (attempts.get() == 1 && done > prefixLen) {
                        wrotePartialDuringFirstAttempt.set(true)
                    }
                }
            }
            assertEquals(2, attempts.get())
            assertTrue(wrotePartialDuringFirstAttempt.get())
            assertEquals(payload.size.toLong(), out.length())
            assertArrayEquals(payload, out.readBytes())
        } finally {
            tempDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun transferAudioRestartsFromZeroOnResumedEtagMismatch() {
        val oldPayload = ByteArray(100_000) { 0x11.toByte() }
        val newPayload = ByteArray(120_000) { ((it * 19 + 5) and 0xFF).toByte() }
        val prefixLen = 40_000
        val requestedRanges = java.util.Collections.synchronizedList(mutableListOf<String>())
        val rangeRe = Regex("bytes=(\\d+)-(\\d*)")
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val range = request.getHeader("Range").orEmpty()
                requestedRanges += range
                val match = rangeRe.matchEntire(range)
                    ?: return okhttp3.mockwebserver.MockResponse().setResponseCode(400)
                val start = match.groupValues[1].toInt()
                val endRaw = match.groupValues[2]
                val end = if (endRaw.isEmpty()) newPayload.size - 1 else endRaw.toInt().coerceAtMost(newPayload.size - 1)
                val slice = newPayload.copyOfRange(start, end + 1)
                // ignore If-Range and return partial bytes with a changed ETag
                return okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"new\"")
                    .setHeader("Content-Range", "bytes $start-$end/${newPayload.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        val tempDir = java.nio.file.Files.createTempDirectory("silly-etag-mismatch-test").toFile()
        try {
            val url = server.url("/etag.mp3").toString()
            val out = java.io.File(tempDir, "etag.mp3")
            val validator = java.io.File(tempDir, "etag.mp3.etag")
            out.writeBytes(oldPayload.copyOfRange(0, prefixLen))
            validator.writeText("\"old\"")
            java.io.File(tempDir, "etag.mp3.source").writeText(testUrlFingerprint(url))
            val http = okhttp3.OkHttpClient()

            kotlinx.coroutines.runBlocking {
                dev.sillyplayer.online.transferAudio(http, url, emptyMap(), out, youtube = false) { _, _ -> }
            }
            assertEquals("bytes=$prefixLen-", requestedRanges.first())
            assertTrue(requestedRanges.any { it.startsWith("bytes=0-") })
            assertEquals(newPayload.size.toLong(), out.length())
            assertArrayEquals(newPayload, out.readBytes())
            assertEquals("\"new\"", validator.readText())
        } finally {
            tempDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun transferAudioRejectsHtmlAndEmptyResponses() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                return when (request.path) {
                    "/html" -> okhttp3.mockwebserver.MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody("<html>not audio</html>")
                    "/empty" -> okhttp3.mockwebserver.MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mpeg")
                        .setBody(okio.Buffer())
                    else -> okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val tempDir = java.nio.file.Files.createTempDirectory("silly-reject-test").toFile()
        try {
            val http = okhttp3.OkHttpClient()
            val htmlOut = java.io.File(tempDir, "page.mp3")
            val emptyOut = java.io.File(tempDir, "empty.mp3")

            kotlinx.coroutines.runBlocking {
                var htmlRejected = false
                try {
                    dev.sillyplayer.online.transferAudio(
                        http,
                        server.url("/html").toString(),
                        emptyMap(),
                        htmlOut,
                        youtube = false,
                    ) { _, _ -> }
                } catch (_: IllegalArgumentException) {
                    htmlRejected = true
                }
                assertTrue(htmlRejected)
                assertTrue(!htmlOut.exists() || htmlOut.length() == 0L)

                var emptyRejected = false
                try {
                    dev.sillyplayer.online.transferAudio(
                        http,
                        server.url("/empty").toString(),
                        emptyMap(),
                        emptyOut,
                        youtube = false,
                    ) { _, _ -> }
                } catch (_: IllegalArgumentException) {
                    emptyRejected = true
                }
                assertTrue(emptyRejected)
                assertTrue(!emptyOut.exists() || emptyOut.length() == 0L)
            }
        } finally {
            tempDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun clearFolderTreeHandlesCyclesAndExcessiveNestingWithoutLosingDeletions() {
        val cycleDeletedUris = mutableListOf<String>()
        val cycleResult =
            clearFolderTree(
                rootUri = "r",
                rootKey = "k-root",
                rootName = "Music",
                audioExtensions = setOf("mp3"),
                listChildren = { uri ->
                    if (uri == "r") {
                        listOf(
                            ClearFolderEntry("song.mp3", "k/song.mp3", "song.mp3", "audio/mpeg", false),
                            ClearFolderEntry("loop", "k-root", "loop", "vnd.android.document/directory", true),
                        )
                    } else {
                        emptyList()
                    }
                },
                deleteUri = { uri ->
                    cycleDeletedUris += uri
                    true
                },
            )
        assertTrue(cycleResult.incompleteTraversal)
        assertEquals(setOf("k/song.mp3"), cycleResult.deletedKeys)
        assertEquals(1, cycleResult.deletedFiles)
        assertTrue(cycleResult.errors.isNotEmpty())
        assertEquals(listOf("song.mp3"), cycleDeletedUris)

        var listedDepth64 = false
        val deepDeletedUris = mutableListOf<String>()
        val deepResult =
            clearFolderTree(
                rootUri = "d0",
                rootKey = "d0",
                rootName = "Root",
                audioExtensions = setOf("mp3"),
                listChildren = { uri ->
                    val depth = uri.removePrefix("d").toInt()
                    when (depth) {
                        0 -> listOf(
                            ClearFolderEntry("ok.mp3", "k/ok.mp3", "ok.mp3", "audio/mpeg", false),
                            ClearFolderEntry("d1", "d1", "d1", "vnd.android.document/directory", true),
                        )
                        in 1..63 -> listOf(
                            ClearFolderEntry("d${depth + 1}", "d${depth + 1}", "d${depth + 1}", "vnd.android.document/directory", true),
                        )
                        else -> {
                            listedDepth64 = true
                            emptyList()
                        }
                    }
                },
                deleteUri = { uri ->
                    deepDeletedUris += uri
                    true
                },
            )
        assertFalse(listedDepth64)
        assertTrue(deepResult.incompleteTraversal)
        assertEquals(setOf("k/ok.mp3"), deepResult.deletedKeys)
        assertEquals(1, deepResult.deletedFiles)
        assertTrue(deepResult.errors.isNotEmpty())
        assertEquals(listOf("ok.mp3"), deepDeletedUris)
    }

    @Test
    fun planClearFolderCleanupKeepsTrashEntryWhenStoredFileDeleteFails() {
        val tracks =
            listOf(
                Track(id = "t1", title = "One", uri = "orig/t1.mp3", deleted = true),
                Track(id = "t2", title = "Two", uri = "orig/t2.mp3", deleted = true),
                Track(id = "t3", title = "Three", uri = "orig/t3.mp3", deleted = false),
            )
        val trashEntries =
            listOf(
                TrashEntry(track = "t1", original = "orig/t1.mp3", stored = ".sillyplayer-trash/t1.mp3", name = "t1.mp3", hash = "h1"),
                TrashEntry(track = "t2", original = "orig/t2.mp3", stored = ".sillyplayer-trash/t2.mp3", name = "t2.mp3", hash = "h2"),
                TrashEntry(track = "t3", original = "orig/t3.mp3", stored = ".sillyplayer-trash/t3.mp3", name = "t3.mp3", hash = "h3"),
            )
        val deletedKeys = setOf("orig/t1.mp3", ".sillyplayer-trash/t2.mp3", ".sillyplayer-trash/t3.mp3")
        val plan = planClearFolderCleanup(tracks, trashEntries, deletedKeys) { it }

        // original deleted while stored trash copy failed to delete must keep the trash entry
        assertFalse("t1" in plan.confirmedTrashTrackIds)
        assertTrue("t1" in plan.confirmedTrackIds)

        assertTrue("t2" in plan.confirmedTrashTrackIds)
        assertTrue("t2" in plan.confirmedTrackIds)

        assertTrue("t3" in plan.confirmedTrashTrackIds)
        assertFalse("t3" in plan.confirmedTrackIds)
    }

    @Test
    fun changedTrackFieldsDistinguishesNumericStrings() {
        val a = JsonCodec.parseToJsonElement("""{"title":"123","duration":120}""")
        val b = JsonCodec.parseToJsonElement("""{"title":"123.0","duration":120.0}""")
        assertEquals(listOf("title"), changedTrackFields(a, b))

        val c = JsonCodec.parseToJsonElement("""{"title":"123","duration":"120"}""")
        assertEquals(listOf("duration"), changedTrackFields(a, c))
    }

    @Test
    fun sourceTagsRejectsLookalikeYouTubeDomain() {
        assertEquals("", extractYouTubeVideoIdFromUrl("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(extractSourceMetadata(listOf("https://notyoutube.com/watch?v=dQw4w9WgXcQ"), "song.mp3"))

        assertEquals("dQw4w9WgXcQ", extractYouTubeVideoIdFromUrl("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("youtube", extractSourceMetadata(listOf("https://music.youtube.com/watch?v=dQw4w9WgXcQ"), "song.mp3")?.provider)
    }

    @Test
    fun formatM3uStripsLineBreaksFromTagsAndLocation() {
        val track =
            Track(
                id = "t-crlf",
                title = "Line1\r\n#EXTINF:-1,Fake",
                artist = "Artist\rName\nInjected",
                duration = 123.0,
                fileName = "song.mp3\r\n/evil/path.mp3",
            )
        val m3u = formatM3u(listOf(track))
        assertFalse(m3u.contains('\r'))
        val lines = m3u.trimEnd('\n').split('\n')
        assertEquals(3, lines.size)
        assertEquals("#EXTM3U", lines[0])
        assertEquals("#EXTINF:123,Artist Name Injected - Line1  #EXTINF:-1,Fake", lines[1])
        assertEquals("song.mp3  /evil/path.mp3", lines[2])
    }

    @Test
    fun autoEqPreservesLiteralPlusSignsInEncodingAndPathValidation() {
        val markdown =
            """
            - [Model A+ Pro](oratory1990/over-ear/Model%20A+%20Pro)
            - [BadDot](./../secret/file)
            - [BadPct](oratory1990/%2e%2e/secret)
            - [BadSlash](oratory1990/a+b%2f..)
            """.trimIndent()
        val parsed = dev.sillyplayer.media.parseAutoEqIndex(markdown)
        assertEquals(1, parsed.size)
        assertEquals("Model A+ Pro", parsed[0].name)
        assertEquals("oratory1990/over-ear/Model%20A+%20Pro", parsed[0].path)

        val autoEqKt = Class.forName("dev.sillyplayer.media.AutoEqRepositoryKt")
        val decodePathSegment = autoEqKt.getDeclaredMethod("decodePathSegment", String::class.java).apply {
            isAccessible = true
        }
        assertEquals("Model A+ Pro", decodePathSegment.invoke(null, "Model%20A+%20Pro"))

        // allocate without running the constructor because pctEncode does not touch Graph or Context
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val repo = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, dev.sillyplayer.media.AutoEqRepository::class.java)
        val pctEncode = dev.sillyplayer.media.AutoEqRepository::class.java
            .getDeclaredMethod("pctEncode", String::class.java)
            .apply { isAccessible = true }
        assertEquals("Model%20A%2B%20Pro", pctEncode.invoke(repo, "Model%20A+%20Pro"))
        assertEquals("Sennheiser%2BHD%20600", pctEncode.invoke(repo, "Sennheiser+HD 600"))
    }

    @Test
    fun equalizerProcessorAppliesBalanceInMonoAndClearsDelayOnBypass() {
        val proc = dev.sillyplayer.media.EqualizerProcessor()
        val format = androidx.media3.common.audio.AudioProcessor.AudioFormat(48000, 2, androidx.media3.common.C.ENCODING_PCM_16BIT)
        proc.configure(format)
        proc.flush()

        fun makePcm(samples: ShortArray): java.nio.ByteBuffer =
            java.nio.ByteBuffer.allocateDirect(samples.size * 2)
                .order(java.nio.ByteOrder.nativeOrder())
                .apply {
                    for (s in samples) putShort(s)
                    flip()
                }

        fun readShorts(buf: java.nio.ByteBuffer): ShortArray {
            val out = ShortArray(buf.remaining() / 2)
            buf.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().get(out)
            return out
        }

        val stereoFrames = ShortArray(64 * 2) { i -> if (i % 2 == 0) 12000 else 4000 }
        proc.signalGain = 1f
        proc.settings.set(dev.sillyplayer.media.EqSettings(enabled = false, mono = true, balance = 1f))
        proc.queueInput(makePcm(stereoFrames))
        val monoRightOut = readShorts(proc.output)
        assertEquals(stereoFrames.size, monoRightOut.size)
        for (i in monoRightOut.indices step 2) {
            assertEquals(0, monoRightOut[i].toInt())
            assertEquals(8000, monoRightOut[i + 1].toInt())
        }

        proc.settings.set(dev.sillyplayer.media.EqSettings(enabled = false, mono = true, balance = -1f))
        proc.queueInput(makePcm(stereoFrames))
        val monoLeftOut = readShorts(proc.output)
        for (i in monoLeftOut.indices step 2) {
            assertEquals(8000, monoLeftOut[i].toInt())
            assertEquals(0, monoLeftOut[i + 1].toInt())
        }

        // warm up filter delay lines, pass silence through bypass, then re-enable EQ on silence
        proc.flush()
        val boostedEq =
            dev.sillyplayer.media.EqSettings(
                enabled = true,
                gains = listOf(12f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
                autoPreamp = false,
            )
        proc.settings.set(boostedEq)
        proc.queueInput(makePcm(ShortArray(256 * 2) { 20000 }))
        val warmOut = readShorts(proc.output)
        assertTrue(warmOut.any { it.toInt() != 0 })

        proc.settings.set(dev.sillyplayer.media.EqSettings(enabled = false))
        proc.queueInput(makePcm(ShortArray(16 * 2)))
        assertTrue(readShorts(proc.output).all { it.toInt() == 0 })

        proc.settings.set(boostedEq)
        proc.queueInput(makePcm(ShortArray(64 * 2)))
        val reEnabledOut = readShorts(proc.output)
        assertTrue(reEnabledOut.all { it.toInt() == 0 })
    }

    @Test
    fun mergeShuffleBlacklistHandlesInitialUnionRemovalsAndTieBreaks() {
        val firstUnion =
            mergeShuffleBlacklist(
                ShuffleBlacklistSync(tracks = listOf("t1", " "), artists = listOf("Alpha"), updatedAt = 0L),
                ShuffleBlacklistSync(tracks = listOf("t1", "t2"), artists = listOf("alpha", "Beta"), updatedAt = 0L),
            )
        assertEquals(listOf("t1", "t2"), firstUnion.tracks)
        assertEquals(listOf("Alpha", "Beta"), firstUnion.artists)
        assertEquals(0L, firstUnion.updatedAt)

        val newerRemoval =
            mergeShuffleBlacklist(
                ShuffleBlacklistSync(tracks = listOf("t1", "t2"), artists = listOf("Alpha"), updatedAt = 100L),
                ShuffleBlacklistSync(tracks = listOf("t2"), artists = emptyList(), updatedAt = 200L),
            )
        assertEquals(listOf("t2"), newerRemoval.tracks)
        assertTrue(newerRemoval.artists.isEmpty())
        assertEquals(200L, newerRemoval.updatedAt)

        val olderIgnored =
            mergeShuffleBlacklist(
                ShuffleBlacklistSync(tracks = listOf("t2"), artists = listOf("Beta"), updatedAt = 300L),
                ShuffleBlacklistSync(tracks = listOf("t1"), artists = listOf("Alpha"), updatedAt = 250L),
            )
        assertEquals(listOf("t2"), olderIgnored.tracks)
        assertEquals(listOf("Beta"), olderIgnored.artists)
        assertEquals(300L, olderIgnored.updatedAt)

        val tiePrefRemote =
            mergeShuffleBlacklist(
                ShuffleBlacklistSync(tracks = listOf("local"), artists = emptyList(), updatedAt = 400L),
                ShuffleBlacklistSync(tracks = listOf("remote"), artists = emptyList(), updatedAt = 400L),
                preferRemoteOnTie = true,
            )
        assertEquals(listOf("remote"), tiePrefRemote.tracks)

        val nullRemote =
            mergeShuffleBlacklist(
                ShuffleBlacklistSync(tracks = listOf("t1", "t1"), artists = listOf("Art", "art"), updatedAt = 500L),
                null,
            )
        assertEquals(listOf("t1"), nullRemote.tracks)
        assertEquals(listOf("Art"), nullRemote.artists)

        val bumped = Preferences(shuffleBlacklistUpdatedAt = 5000L).withShuffleBlacklist(tracks = listOf("t9"))
        assertEquals(listOf("t9"), bumped.excludedShuffleTracks)
        assertTrue(bumped.shuffleBlacklistUpdatedAt > 5000L)

        val portable = PortableSettings.from(
            Preferences(
                excludedShuffleTracks = listOf("t9"),
                excludedShuffleArtists = listOf("Art"),
                shuffleBlacklistUpdatedAt = 9999L,
                syncShuffleBlacklist = true,
                followSystemFontSize = true,
            )
        )
        val restored = portable.applyTo(Preferences())
        assertEquals(listOf("t9"), restored.excludedShuffleTracks)
        assertEquals(listOf("Art"), restored.excludedShuffleArtists)
        assertEquals(9999L, restored.shuffleBlacklistUpdatedAt)
        assertTrue(restored.syncShuffleBlacklist)
        assertTrue(restored.followSystemFontSize)
        assertFalse(Preferences().followSystemFontSize)
    }

    @Test
    fun listenBrainzUrlAndTokenSanitizationHandlesCommonUserInputs() {
        assertEquals("https://api.listenbrainz.org", dev.sillyplayer.online.normalizeListenBrainzUrl("https://listenbrainz.org"))
        assertEquals("https://api.listenbrainz.org", dev.sillyplayer.online.normalizeListenBrainzUrl("https://www.listenbrainz.org/settings"))
        assertEquals("https://api.listenbrainz.org", dev.sillyplayer.online.normalizeListenBrainzUrl("https://api.listenbrainz.org/1/submit-listens"))
        assertEquals("https://my.host/apis/listenbrainz", dev.sillyplayer.online.normalizeListenBrainzUrl("https://my.host/apis/listenbrainz/1"))
        assertEquals("http://maloja.local:42010", dev.sillyplayer.online.normalizeListenBrainzUrl("http://maloja.local:42010/"))
        assertEquals("https://public.example.com", dev.sillyplayer.online.normalizeListenBrainzUrl("http://public.example.com"))
        assertEquals("https://fd.example.com", dev.sillyplayer.online.normalizeListenBrainzUrl("http://fd.example.com"))
        assertEquals("https://[2001:db8::1]", dev.sillyplayer.online.normalizeListenBrainzUrl("http://[2001:db8::1]"))
        assertEquals("http://[::1]:42010", dev.sillyplayer.online.normalizeListenBrainzUrl("http://[::1]:42010"))
        assertEquals("abc-123", dev.sillyplayer.online.sanitizeListenBrainzToken("  Token abc-123\r\n"))
        assertEquals("xyz-789", dev.sillyplayer.online.sanitizeListenBrainzToken("token xyz-789"))
    }

    @Test
    fun adaptiveTransferGateDoesNotLeakPermitsOnCancellation() = kotlinx.coroutines.runBlocking {
        val pacer = dev.sillyplayer.sync.SyncTransferPacer()
        // drive concurrency to 1 via error backoff so handoff and cancellation paths are deterministic
        pacer.recordTransientError()
        pacer.recordTransientError()
        assertEquals(1, pacer.targetConcurrency())
        val gate = dev.sillyplayer.sync.AdaptiveTransferGate(pacer)
        val holderReady = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseHolder = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = launch(kotlinx.coroutines.Dispatchers.Default) {
            gate.withPermit {
                holderReady.complete(Unit)
                releaseHolder.await()
            }
        }
        holderReady.await()
        val cancelledWaiter = launch(kotlinx.coroutines.Dispatchers.Default) {
            gate.withPermit { }
        }
        kotlinx.coroutines.delay(30)
        cancelledWaiter.cancel()
        cancelledWaiter.join()
        releaseHolder.complete(Unit)
        holder.join()
        val nextRan = kotlinx.coroutines.withTimeout(1000) {
            gate.withPermit { true }
        }
        assertTrue(nextRan)
    }

    @Test
    fun spotifyMatcherAndUnescapeAndProviderHandleEdgeCases() {
        // join-word artist like "X" must not degrade to empty string and match unrelated uploaders
        val scoreWrong = dev.sillyplayer.online.SpotifyMatcher.scoreCandidate(
            dev.sillyplayer.online.SpotifyMatcher.Target(title = "Los Angeles", artist = "X"),
            dev.sillyplayer.online.SpotifyMatcher.Candidate(
                id = "1",
                title = "Los Angeles (Official Video)",
                uploader = "Completely Different Band",
                url = "https://youtube.com/watch?v=1",
            ),
        )
        assertTrue(scoreWrong < 0.0)

        assertEquals(
            "a'b\"c\\d\ne\u0021?",
            dev.sillyplayer.online.SpotifyFetcher.unescapeJsString("""a\'b\"c\\d\ne\u0021\x3f"""),
        )
        assertEquals(
            "track",
            dev.sillyplayer.online.SpotifyFetcher.parseUrl("HTTPS://open.spotify.com/track/37i9dQZF1DXcBWIGoYBM5M")?.kind,
        )
    }
}
