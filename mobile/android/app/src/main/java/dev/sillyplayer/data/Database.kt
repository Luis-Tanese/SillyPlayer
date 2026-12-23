package dev.sillyplayer.data

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

data class TrackLastPlayed(val track: String, val lastPlayed: Long)

@Dao
interface LibraryDao {
    @Query("SELECT * FROM restore_ids WHERE origin=:origin AND kind=:kind AND remote=:remote")
    suspend fun restored(origin: String, kind: String, remote: String): RestoreId?

    @Query("SELECT * FROM restore_ids WHERE origin=:origin")
    suspend fun restoredForOrigin(origin: String): List<RestoreId>

    @Query("SELECT * FROM restore_ids")
    suspend fun restoreIds(): List<RestoreId>

    @Upsert suspend fun putRestored(value: RestoreId)

    @Query(
        "SELECT * FROM tracks WHERE deleted=0 AND mergedInto='' ORDER BY added DESC,title COLLATE NOCASE"
    )
    fun observeTracks(): Flow<List<Track>>

    @Query(
        "SELECT * FROM tracks WHERE deleted=0 AND mergedInto='' ORDER BY added DESC,title COLLATE NOCASE"
    )
    suspend fun tracks(): List<Track>

    @Query("SELECT * FROM tracks WHERE mergedInto=''") suspend fun allTracks(): List<Track>

    @Query("SELECT * FROM tracks") suspend fun recoveryTracks(): List<Track>

    @Query("SELECT EXISTS(SELECT 1 FROM tracks)") suspend fun hasAnyTracks(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM collections)") suspend fun hasAnyCollections(): Boolean

    @Query("SELECT COUNT(*) FROM tracks WHERE deleted=0 AND mergedInto='' AND available=1")
    suspend fun countAvailableTracks(): Int

    @Query(
        "SELECT * FROM tracks WHERE deleted=0 AND mergedInto='' AND available=1 ORDER BY added DESC,title COLLATE NOCASE LIMIT :limit OFFSET :offset"
    )
    suspend fun availableTracksPage(limit: Int, offset: Int): List<Track>

    @Query("SELECT track, MAX(lastPlayed) AS lastPlayed FROM counters WHERE track<>'' GROUP BY track")
    suspend fun trackLastPlayed(): List<TrackLastPlayed>

    @Query("SELECT * FROM tracks WHERE id IN (:ids) AND mergedInto=''")
    suspend fun tracksByIds(ids: List<String>): List<Track>

    @Query("SELECT * FROM tracks WHERE id=:id") suspend fun track(id: String): Track?

    @Query("SELECT * FROM tracks WHERE uri=:uri LIMIT 1") suspend fun byUri(uri: String): Track?

    @Query("SELECT * FROM tracks WHERE hash=:hash AND deleted=0 LIMIT 1")
    suspend fun byHash(hash: String): Track?

    @Query("SELECT * FROM tracks WHERE hash=:hash AND deleted=0 AND mergedInto='' AND available=0 LIMIT 1")
    suspend fun unavailableByHash(hash: String): Track?

    @Upsert suspend fun putTrack(value: Track)

    @Query("SELECT * FROM collections ORDER BY name COLLATE NOCASE")
    fun observeCollections(): Flow<List<Collection>>

    @Query("SELECT * FROM collections") suspend fun collections(): List<Collection>

    @Query("SELECT * FROM collections WHERE id=:id") suspend fun collection(id: String): Collection?

    @Upsert suspend fun putCollection(value: Collection)

    @Query("DELETE FROM collections WHERE id=:id") suspend fun deleteCollection(id: String)

    @Query("SELECT * FROM members ORDER BY position,id") fun observeMembers(): Flow<List<Member>>

    @Query("SELECT * FROM members ORDER BY position,id") suspend fun members(): List<Member>

    @Query("SELECT * FROM members WHERE collection=:id ORDER BY position,id")
    suspend fun members(id: String): List<Member>

    @Query("SELECT * FROM members WHERE track=:trackId")
    suspend fun membersForTrack(trackId: String): List<Member>

    @Upsert suspend fun putMember(value: Member)

    @Query("DELETE FROM members WHERE id=:id") suspend fun deleteMember(id: String)

    @Query("SELECT * FROM likes") fun observeLikes(): Flow<List<Like>>

    @Query("SELECT * FROM likes") suspend fun likes(): List<Like>

    @Query("SELECT EXISTS(SELECT 1 FROM likes WHERE track=:track)")
    suspend fun isLiked(track: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM likes WHERE track=:track)")
    fun observeLiked(track: String): Flow<Boolean>

    @Upsert suspend fun putLike(value: Like)

    @Query("DELETE FROM likes WHERE track=:track") suspend fun deleteLike(track: String)

    @Query("SELECT * FROM roots") fun observeRoots(): Flow<List<Root>>

    @Query("SELECT * FROM roots") suspend fun roots(): List<Root>

    @Upsert suspend fun putRoot(root: Root)

    @Query("DELETE FROM roots WHERE id=:id") suspend fun deleteRoot(id: String)

    @Query("SELECT * FROM jobs ORDER BY activityAt DESC, rowid DESC") fun observeJobs(): Flow<List<DownloadJob>>

    @Query("SELECT * FROM jobs ORDER BY created") suspend fun jobs(): List<DownloadJob>

    @Query("SELECT * FROM jobs WHERE id=:id") suspend fun job(id: String): DownloadJob?

    @Query("SELECT COALESCE(MAX(activityAt), 0) FROM jobs") suspend fun latestJobActivity(): Long

    @Upsert suspend fun putJob(job: DownloadJob)

    @Query("DELETE FROM jobs WHERE id=:id") suspend fun deleteJob(id: String)

    @Upsert suspend fun putDownloadMember(value: DownloadMember)

    @Query("SELECT * FROM download_members WHERE job=:id ORDER BY position")
    suspend fun attachments(id: String): List<DownloadMember>

    @Query("DELETE FROM download_members WHERE id=:id") suspend fun deleteAttachment(id: String)

    @Query("DELETE FROM download_members WHERE collection=:id")
    suspend fun deleteAttachments(id: String)

    @Query("SELECT * FROM searches ORDER BY used DESC LIMIT 60")
    fun observeSearches(): Flow<List<Search>>

    @Upsert suspend fun putSearch(value: Search)

    @Query("DELETE FROM searches WHERE provider=:provider AND query=:query")
    suspend fun deleteSearch(provider: String, query: String)

    @Query("DELETE FROM searches WHERE provider=:provider")
    suspend fun clearSearches(provider: String)

    @Query(
        "INSERT INTO plays(session,track,playedAt,heardMs,qualified) VALUES(:session,:track,:playedAt,:heardMs,:qualified) ON CONFLICT(session) DO UPDATE SET track=excluded.track,playedAt=MIN(playedAt,excluded.playedAt),heardMs=MAX(heardMs,excluded.heardMs),qualified=MAX(qualified,excluded.qualified)"
    )
    suspend fun mergePlay(
        session: String,
        track: String,
        playedAt: Long,
        heardMs: Long,
        qualified: Boolean,
    )

    suspend fun putPlay(value: Play) =
        mergePlay(value.session, value.track, value.playedAt, value.heardMs, value.qualified)

    @Query("SELECT * FROM members WHERE id=:id") suspend fun member(id: String): Member?

    @Query("SELECT * FROM plays WHERE qualified=1 ORDER BY playedAt DESC")
    fun observePlays(): Flow<List<Play>>

    @Query("SELECT track FROM plays WHERE qualified=1 GROUP BY track ORDER BY MAX(playedAt) DESC LIMIT 100")
    fun observeRecentTrackIds(): Flow<List<String>>

    @Query("SELECT * FROM plays WHERE qualified=1") suspend fun plays(): List<Play>

    @Query("SELECT * FROM plays WHERE track=:trackId") suspend fun playsForTrack(trackId: String): List<Play>

    @Query("SELECT * FROM counters") fun observeCounters(): Flow<List<Counter>>

    @Query("SELECT * FROM counters") suspend fun counters(): List<Counter>

    @Query("SELECT * FROM counters WHERE track=:trackId") suspend fun countersForTrack(trackId: String): List<Counter>

    @Query("SELECT * FROM counters WHERE device=:device AND component=:track")
    suspend fun counter(device: String, track: String): Counter?

    @Query("SELECT * FROM counters WHERE device=:device AND component=:component")
    suspend fun counterComponent(device: String, component: String): Counter?

    @Upsert suspend fun putCounter(value: Counter)

    @Query("SELECT * FROM trash ORDER BY deletedAt DESC") fun observeTrash(): Flow<List<TrashEntry>>

    @Query("SELECT * FROM trash") suspend fun trash(): List<TrashEntry>

    @Upsert suspend fun putTrash(value: TrashEntry)

    @Query("DELETE FROM trash WHERE track=:track") suspend fun deleteTrash(track: String)

    @Query("UPDATE outbox SET peer=:peer WHERE peer=''")
    suspend fun adoptUnpairedOutbox(peer: String)

    @Upsert suspend fun putOutbox(value: Outbox)

    @Query("SELECT * FROM outbox WHERE peer=:peer OR peer='' ORDER BY created,opId LIMIT 500")
    suspend fun outbox(peer: String): List<Outbox>

    // filter before LIMIT: reviewed records cannot starve later edits
    // parent entities also precede memberships even when their timestamps fall on different pages
    @Query("""SELECT o.* FROM outbox o WHERE (o.peer=:peer OR o.peer='')
        AND NOT EXISTS(SELECT 1 FROM conflicts c WHERE c.peer=:peer
            AND c.entity=o.entity AND c.`key`=o.`key`)
        ORDER BY CASE o.entity WHEN 'tracks' THEN 0 WHEN 'collections' THEN 1
            WHEN 'members' THEN 2 WHEN 'orders' THEN 3 WHEN 'likes' THEN 4
            WHEN 'counters' THEN 5 ELSE 6 END,o.created,o.opId LIMIT 100""")
    suspend fun syncBatch(peer: String): List<Outbox>

    @Query("""SELECT COUNT(*) FROM outbox o WHERE (o.peer=:peer OR o.peer='')
        AND NOT EXISTS(SELECT 1 FROM conflicts c WHERE c.peer=:peer
            AND c.entity=o.entity AND c.`key`=o.`key`)""")
    suspend fun syncPendingCount(peer: String): Int

    @Query(
        "SELECT * FROM outbox WHERE peer=:peer AND entity=:entity AND `key`=:key ORDER BY created LIMIT 1"
    )
    suspend fun pending(peer: String, entity: String, key: String): Outbox?

    @Query("DELETE FROM outbox WHERE peer=:peer AND entity=:entity AND `key`=:key")
    suspend fun deletePending(peer: String, entity: String, key: String)

    @Query("DELETE FROM outbox WHERE opId=:id") suspend fun deleteOutbox(id: String)

    @Query("SELECT * FROM replicas WHERE peer=:peer AND entity=:entity AND `key`=:key")
    suspend fun replica(peer: String, entity: String, key: String): Replica?

    @Upsert suspend fun putReplica(value: Replica)

    @Query("SELECT * FROM peers") fun observePeers(): Flow<List<Peer>>

    @Query("SELECT * FROM peers") suspend fun peers(): List<Peer>

    @Upsert suspend fun putPeer(value: Peer)

    @Query("DELETE FROM peers WHERE id=:id") suspend fun deletePeer(id: String)

    @Query("DELETE FROM outbox WHERE peer=:id") suspend fun clearPeerOutbox(id: String)

    @Query("DELETE FROM replicas WHERE peer=:id") suspend fun clearPeerReplicas(id: String)

    @Query("DELETE FROM conflicts WHERE peer=:id") suspend fun clearPeerConflicts(id: String)

    @Query("SELECT * FROM conflicts WHERE peer=:peer") suspend fun conflictsForPeer(peer: String): List<SyncConflict>

    @Upsert suspend fun putConflict(value: SyncConflict)

    @Query("SELECT * FROM conflicts") fun observeConflicts(): Flow<List<SyncConflict>>

    @Query("DELETE FROM conflicts WHERE id=:id") suspend fun deleteConflict(id: String)

    @Query("DELETE FROM tracks WHERE id IN (:ids)") suspend fun deleteTracksByIds(ids: List<String>)

    @Query("DELETE FROM members WHERE track IN (:ids)") suspend fun deleteMembersByTrackIds(ids: List<String>)

    @Query("DELETE FROM likes WHERE track IN (:ids)") suspend fun deleteLikesByTrackIds(ids: List<String>)

    @Query("SELECT * FROM track_lyrics WHERE track=:track") suspend fun lyrics(track: String): TrackLyrics?

    @Query("SELECT * FROM track_lyrics") suspend fun allLyrics(): List<TrackLyrics>

    @Query("SELECT * FROM track_lyrics WHERE track=:track") fun observeLyrics(track: String): Flow<TrackLyrics?>

    @Upsert suspend fun putLyrics(value: TrackLyrics)

    @Query("DELETE FROM track_lyrics WHERE track=:track") suspend fun deleteLyrics(track: String)

    @Query("DELETE FROM track_lyrics WHERE track IN (:ids)") suspend fun deleteLyricsByTrackIds(ids: List<String>)

    @Query("DELETE FROM trash WHERE track IN (:ids)") suspend fun deleteTrashByTrackIds(ids: List<String>)

    @Query("DELETE FROM outbox WHERE `key` IN (:keys)") suspend fun deleteOutboxForKeys(keys: List<String>)

    @Query("DELETE FROM replicas WHERE `key` IN (:keys)") suspend fun deleteReplicasForKeys(keys: List<String>)

    @Query("DELETE FROM conflicts WHERE `key` IN (:keys)") suspend fun deleteConflictsForKeys(keys: List<String>)

    @Query("UPDATE peers SET cursor=0") suspend fun resetPeerCursors()
}

@Database(
    entities =
        [
            Track::class,
            Collection::class,
            Member::class,
            Like::class,
            TrackLyrics::class,
            Root::class,
            DownloadJob::class,
            DownloadMember::class,
            Search::class,
            Play::class,
            Counter::class,
            TrashEntry::class,
            Outbox::class,
            Replica::class,
            Peer::class,
            SyncConflict::class,
            RestoreId::class,
        ],
    version = 4,
    exportSchema = true,
)
abstract class LibraryDatabase : RoomDatabase() {
    abstract fun dao(): LibraryDao

    companion object {
        // add secondary indexes for hot library, history, and sync queries
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    for (sql in MIGRATION_1_2_STATEMENTS) db.execSQL(sql)
                }
            }

        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    for (sql in MIGRATION_2_3_STATEMENTS) db.execSQL(sql)
                }
            }

        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE jobs ADD COLUMN activityAt INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("UPDATE jobs SET activityAt = created")
                    db.execSQL("CREATE INDEX index_jobs_activityAt ON jobs(activityAt)")
                }
            }

        internal val MIGRATION_2_3_STATEMENTS =
            listOf(
                "CREATE TABLE IF NOT EXISTS `track_lyrics` (`track` TEXT NOT NULL, `lyrics` TEXT NOT NULL, `isSynced` INTEGER NOT NULL, `source` TEXT NOT NULL, `offsetMs` INTEGER NOT NULL, `picked` INTEGER NOT NULL, `suppressed` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`track`))",
                "ALTER TABLE `jobs` ADD COLUMN `album` TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE `jobs` ADD COLUMN `year` INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE `jobs` ADD COLUMN `trackNumber` INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE `jobs` ADD COLUMN `overrideUrl` TEXT NOT NULL DEFAULT ''",
            )

        internal val MIGRATION_1_2_STATEMENTS =
            listOf(
                "CREATE INDEX IF NOT EXISTS `index_tracks_deleted_mergedInto_added` ON `tracks` (`deleted`, `mergedInto`, `added`)",
                "CREATE INDEX IF NOT EXISTS `index_tracks_uri` ON `tracks` (`uri`)",
                "CREATE INDEX IF NOT EXISTS `index_tracks_hash` ON `tracks` (`hash`)",
                "CREATE INDEX IF NOT EXISTS `index_plays_qualified_playedAt` ON `plays` (`qualified`, `playedAt`)",
                "CREATE INDEX IF NOT EXISTS `index_plays_qualified_track_playedAt` ON `plays` (`qualified`, `track`, `playedAt`)",
                "CREATE INDEX IF NOT EXISTS `index_outbox_peer_entity_key` ON `outbox` (`peer`, `entity`, `key`)",
                "CREATE INDEX IF NOT EXISTS `index_outbox_peer_created` ON `outbox` (`peer`, `created`)",
                "CREATE INDEX IF NOT EXISTS `index_outbox_key` ON `outbox` (`key`)",
                "CREATE INDEX IF NOT EXISTS `index_replicas_key` ON `replicas` (`key`)",
                "CREATE INDEX IF NOT EXISTS `index_conflicts_peer_entity_key` ON `conflicts` (`peer`, `entity`, `key`)",
                "CREATE INDEX IF NOT EXISTS `index_conflicts_key` ON `conflicts` (`key`)",
            )
    }
}
