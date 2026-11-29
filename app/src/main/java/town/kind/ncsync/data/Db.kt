package town.kind.ncsync.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One folder pair: a folder on the phone and one on the server, under the signed-in account. */
@Entity(tableName = "pair")
data class PairRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Absolute path on the phone, e.g. /storage/emulated/0/Notes. */
    val localPath: String,
    /** Path under the user's files on the server, no leading slash. */
    val remotePath: String,
)

/** The engine's [town.kind.ncsync.engine.FileRecord], one row per pair and path. */
@Entity(tableName = "record", primaryKeys = ["pairId", "path"])
data class RecordRow(
    val pairId: Long, val path: String, val isDir: Boolean, val fileId: Long, val etag: String,
    val localMtime: Long, val localSize: Long, val remoteMtime: Long, val hash: String?,
)

/** The last server listing, kept so the next one walks only changed folders. */
@Entity(tableName = "remote_index")
data class RemoteIndexRow(@PrimaryKey val pairId: Long, val rootEtag: String)

@Entity(tableName = "remote_entry", primaryKeys = ["pairId", "path"])
data class RemoteEntryRow(
    val pairId: Long, val path: String, val isDir: Boolean, val fileId: Long, val etag: String,
    val mtime: Long, val size: Long,
)

/** One change seen by a sync, for the ignore picker's counts. */
@Entity(tableName = "change")
data class ChangeRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pairId: Long, val path: String, val isDir: Boolean, val at: Long, val source: String,
)

/** What one sync run did, for the log screen. */
@Entity(tableName = "run")
data class RunRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pairId: Long,
    val startedAt: Long,
    val finishedAt: Long,
    val done: Int,
    val conflicts: Int,
    val failed: Int,
    /** Set when the mass-delete limit stopped the run: how many files it would have deleted. */
    val pausedDeletes: Int?,
    /** Plain lines: the plan's summary, each conflict and failure, or the error that stopped the run. */
    val detail: String,
)

@Dao
interface SyncDao {
    @Query("SELECT * FROM pair ORDER BY id LIMIT 1") fun firstPairFlow(): Flow<PairRow?>
    @Query("SELECT * FROM pair WHERE id = :id") fun pair(id: Long): PairRow?
    @Query("SELECT * FROM pair ORDER BY id LIMIT 1") fun firstPair(): PairRow?
    @Insert fun insertPair(p: PairRow): Long
    @Query("DELETE FROM pair WHERE id = :id") fun deletePair(id: Long)

    @Query("SELECT * FROM record WHERE pairId = :pairId AND path = :path") fun record(pairId: Long, path: String): RecordRow?
    @Query("SELECT * FROM record WHERE pairId = :pairId") fun records(pairId: Long): List<RecordRow>
    @Query("SELECT * FROM record WHERE pairId = :pairId AND fileId = :fileId LIMIT 1") fun recordByFileId(pairId: Long, fileId: Long): RecordRow?
    @Upsert fun upsertRecord(r: RecordRow)
    @Query("DELETE FROM record WHERE pairId = :pairId AND path = :path") fun deleteRecord(pairId: Long, path: String)
    @Query("DELETE FROM record WHERE pairId = :pairId AND fileId = :fileId AND path != :path") fun deleteOtherWithFileId(pairId: Long, fileId: Long, path: String)

    /** As the in-memory store does: a file ID belongs to one path, so a stale record claiming it goes. */
    @Transaction fun putRecord(r: RecordRow) { deleteOtherWithFileId(r.pairId, r.fileId, r.path); upsertRecord(r) }

    @Query("SELECT * FROM remote_index WHERE pairId = :pairId") fun remoteIndex(pairId: Long): RemoteIndexRow?
    @Query("SELECT * FROM remote_entry WHERE pairId = :pairId") fun remoteEntries(pairId: Long): List<RemoteEntryRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertRemoteIndex(i: RemoteIndexRow)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertRemoteEntries(e: List<RemoteEntryRow>)
    @Query("DELETE FROM remote_entry WHERE pairId = :pairId") fun clearRemoteEntries(pairId: Long)
    @Transaction fun putRemoteIndex(i: RemoteIndexRow, e: List<RemoteEntryRow>) { clearRemoteEntries(i.pairId); insertRemoteIndex(i); insertRemoteEntries(e) }

    @Insert fun insertChange(c: ChangeRow)
    @Query("SELECT * FROM change WHERE pairId = :pairId AND at >= :since") fun changesSince(pairId: Long, since: Long): List<ChangeRow>

    @Insert fun insertRun(r: RunRow): Long
    @Query("SELECT * FROM run WHERE pairId = :pairId ORDER BY startedAt DESC LIMIT 50") fun runsFlow(pairId: Long): Flow<List<RunRow>>

    /** Forgets a pair and everything synced under it (the files themselves are untouched). */
    @Transaction fun forgetPair(pairId: Long) {
        deletePair(pairId); clearRecords(pairId); clearRemoteEntries(pairId); clearRemoteIndex(pairId); clearChanges(pairId); clearRuns(pairId)
    }
    @Query("DELETE FROM record WHERE pairId = :pairId") fun clearRecords(pairId: Long)
    @Query("DELETE FROM remote_index WHERE pairId = :pairId") fun clearRemoteIndex(pairId: Long)
    @Query("DELETE FROM change WHERE pairId = :pairId") fun clearChanges(pairId: Long)
    @Query("DELETE FROM run WHERE pairId = :pairId") fun clearRuns(pairId: Long)
}

@Database(
    entities = [PairRow::class, RecordRow::class, RemoteIndexRow::class, RemoteEntryRow::class, ChangeRow::class, RunRow::class],
    version = 1, exportSchema = false,
)
abstract class SyncDb : RoomDatabase() {
    abstract fun dao(): SyncDao

    companion object {
        @Volatile private var instance: SyncDb? = null
        fun get(context: Context): SyncDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, SyncDb::class.java, "sync.db").build().also { instance = it }
        }
    }
}
