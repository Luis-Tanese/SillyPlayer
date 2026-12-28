package dev.sillyplayer.data

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class LibraryRecoveryTest {
    @Test
    fun portableSettingsRoundTripPreservesDeviceFieldsAndClampsBounds() {
        val source =
            Preferences(
                developerMode = true,
                palette = "Tokyo Night",
                light = true,
                master = 175f,
                onlineVolume = 80f,
                mode = 1,
                eqEnabled = true,
                eq = listOf(4f, 3f, 2f, 1f, 0f, -1f, -2f, 1f, 2f, 3f),
                eqPreset = "Custom",
                pauseFade = true,
                fadeMs = 650,
                musicDir = "content://device-specific-a",
                sleepEnd = 12345L,
            )
        val encoded = JsonCodec.encodeToString(PortableSettings.from(source))
        val decoded = JsonCodec.decodeFromString<PortableSettings>(encoded)
        val target = Preferences(musicDir = "content://device-specific-b", sleepEnd = 99999L)
        val applied = decoded.applyTo(target)

        assertEquals("Tokyo Night", applied.palette)
        assertTrue(applied.light)
        assertEquals(175f, applied.master, 0.01f)
        assertEquals(80f, applied.onlineVolume, 0.01f)
        assertEquals(1, applied.mode)
        assertTrue(applied.eqEnabled)
        assertEquals(source.eq, applied.eq)
        assertEquals("Custom", applied.eqPreset)
        assertTrue(applied.pauseFade)
        assertEquals(650, applied.fadeMs)
        // device-local state must stay untouched
        assertEquals("content://device-specific-b", applied.musicDir)
        assertEquals(99999L, applied.sleepEnd)
    }

    @Test
    fun legacyJsonRecoveryRoundTripAndMetadataPreservation() {
        val hash = "0123456789abcdef".repeat(4)
        val track =
            Track(
                id = "track-1",
                uri = "content://example/song.mp3",
                title = "Edited Title",
                artist = "Edited Artist",
                hash = hash,
                speed = 1.25f,
                nightcore = true,
                volumePercent = 140f,
            )
        val library =
            RecoveryLibrary(
                created = 1700000000000L,
                tracks = listOf(track),
                collections = listOf(Collection("col-1", "Favorites")),
                members = listOf(Member("mem-1", "col-1", "track-1", 0)),
                likes = listOf(Like("track-1")),
            )
        val bytes = encodeRecovery(library)
        val decoded = decodeRecovery(bytes)
        assertEquals(library.created, decoded.created)
        assertEquals("Edited Title", decoded.tracks.single().title)

        val indexed =
            Track(
                id = "track-new",
                uri = "content://reinstalled/song.mp3",
                title = "Raw Filename",
                artist = "Unknown artist",
                hash = hash,
                art = "file:///cache/art.img",
                available = true,
            )
        val recovered = recoverIndexedMetadata(indexed, track.copy(available = false))
        assertEquals("track-1", recovered.id)
        assertEquals("Edited Title", recovered.title)
        assertEquals(1.25f, recovered.speed, 0.001f)
        assertTrue(recovered.nightcore)
        assertEquals(140f, recovered.volumePercent, 0.001f)
        assertEquals("content://reinstalled/song.mp3", recovered.uri)
        assertEquals("file:///cache/art.img", recovered.art)
        assertTrue(recovered.available)
    }

    @Test
    fun splitsMultiArtistStringsWhilePreservingBandNames() {
        assertEquals(listOf("ANGUISH", "EXILED", "Elfass"), splitArtists("ANGUISH, EXILED, Elfass"))
        assertEquals(
            listOf("ANGUISH", "Lieless", "Тая из Хентая", "ily"),
            splitArtists("ANGUISH, Lieless, Тая из Хентая, ily"),
        )
        assertEquals(listOf("Artist A", "Artist B", "Artist C"), splitArtists("Artist A (feat. Artist B, Artist C)"))
        assertEquals(listOf("Artist A", "Artist B"), splitArtists("Artist A ft. Artist B"))
        assertEquals(listOf("Artist A", "Artist B"), splitArtists("Artist A; Artist B"))
        assertEquals(listOf("Artist A", "Artist B"), splitArtists("Artist A / Artist B"))
        assertEquals(listOf("AC/DC"), splitArtists("AC/DC"))
        assertEquals(listOf("Simon & Garfunkel"), splitArtists("Simon & Garfunkel"))
        assertEquals(listOf("Lil Nas X"), splitArtists("Lil Nas X"))
        assertEquals(listOf("ANGUISH"), splitArtists("ANGUISH, anguish"))
        assertEquals(listOf("Unknown artist"), splitArtists("   "))
    }

    @Test
    fun clearFolderPreservesMetadataForUnconfirmedDeletesAndUnreadableSubfolders() {
        val rootUri = "content://provider/tree/music"
        val unreadableSubUri = "content://provider/tree/music/sub-locked"
        val trashDirUri = "content://provider/tree/music/.sillyplayer-trash"
        val deletedSongUri = "content://provider/tree/music/ok.mp3"
        val lockedSongUri = "content://provider/tree/music/locked.mp3"
        val hiddenSubSongUri = "content://provider/tree/music/sub-locked/deep.mp3"
        val trashedDeletedUri = "content://provider/tree/music/.sillyplayer-trash/t1.mp3"
        val trashedLockedUri = "content://provider/tree/music/.sillyplayer-trash/t2.mp3"

        val entriesByDir: Map<String, List<ClearFolderEntry>?> =
            mapOf(
                rootUri to
                    listOf(
                        ClearFolderEntry(deletedSongUri, "k:ok", "ok.mp3", "audio/mpeg", false),
                        ClearFolderEntry(lockedSongUri, "k:locked", "locked.mp3", "audio/mpeg", false),
                        ClearFolderEntry(unreadableSubUri, "k:sub", "sub-locked", "vnd.android.document/directory", true),
                        ClearFolderEntry(trashDirUri, "k:trash", ".sillyplayer-trash", "vnd.android.document/directory", true),
                    ),
                unreadableSubUri to null,
                trashDirUri to
                    listOf(
                        ClearFolderEntry(trashedDeletedUri, "k:t1-stored", "t1.mp3", "audio/mpeg", false),
                        ClearFolderEntry(trashedLockedUri, "k:t2-stored", "t2.mp3", "audio/mpeg", false),
                    ),
            )

        val result =
            clearFolderTree(
                rootUri = rootUri,
                rootKey = "k:root",
                rootName = "Music",
                audioExtensions = setOf("mp3", "flac", "wav"),
                listChildren = { entriesByDir[it] },
                deleteUri = { uri -> uri == deletedSongUri || uri == trashedDeletedUri },
            )

        assertTrue(result.incompleteTraversal)
        assertEquals(2, result.deletedFiles)
        assertEquals(setOf("k:ok", "k:t1-stored"), result.deletedKeys)
        assertTrue(result.errors.any { it.contains("sub-locked") })
        assertTrue(result.errors.any { it.contains("locked.mp3") })

        val tracks =
            listOf(
                Track(id = "t-ok", root = "root-1", uri = deletedSongUri, title = "OK"),
                Track(id = "t-locked", root = "root-1", uri = lockedSongUri, title = "Locked"),
                Track(id = "t-deep", root = "root-1", uri = hiddenSubSongUri, title = "Deep"),
                Track(id = "t-trashed-ok", root = "root-1", uri = "content://provider/orig/t1", title = "T1", deleted = true),
                Track(id = "t-trashed-locked", root = "root-1", uri = "content://provider/orig/t2", title = "T2", deleted = true),
            )
        val trashEntries =
            listOf(
                TrashEntry(track = "t-trashed-ok", original = "content://provider/orig/t1", stored = trashedDeletedUri, name = "t1.mp3", hash = "h1"),
                TrashEntry(track = "t-trashed-locked", original = "content://provider/orig/t2", stored = trashedLockedUri, name = "t2.mp3", hash = "h2"),
            )
        val keys =
            mapOf(
                deletedSongUri to "k:ok",
                lockedSongUri to "k:locked",
                hiddenSubSongUri to "k:deep",
                trashedDeletedUri to "k:t1-stored",
                trashedLockedUri to "k:t2-stored",
            )

        val plan =
            planClearFolderCleanup(
                tracks = tracks,
                trashEntries = trashEntries,
                deletedKeys = result.deletedKeys,
                keyOf = { keys[it] ?: it },
            )

        assertEquals(setOf("t-ok", "t-trashed-ok"), plan.confirmedTrackIds)
        assertEquals(setOf("t-trashed-ok"), plan.confirmedTrashTrackIds)
        assertFalse("t-locked" in plan.confirmedTrackIds)
        assertFalse("t-deep" in plan.confirmedTrackIds)
        assertFalse("t-trashed-locked" in plan.confirmedTrackIds)
    }
}
