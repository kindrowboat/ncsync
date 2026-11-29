package town.kind.ncsync.data

import town.kind.ncsync.engine.ChangeSource
import town.kind.ncsync.engine.FileRecord
import town.kind.ncsync.engine.PathChangeCount
import town.kind.ncsync.engine.RelPath
import town.kind.ncsync.engine.RemoteEntry
import town.kind.ncsync.engine.RemoteIndex
import town.kind.ncsync.engine.StateStore
import town.kind.ncsync.engine.countChanges

/**
 * The engine's [StateStore] for one pair, in Room, so records survive between
 * runs. Room's calls are safe from several threads, as the executor's
 * parallel transfers need. Call only off the main thread.
 */
class RoomStateStore(private val dao: SyncDao, private val pairId: Long) : StateStore {
    override fun record(path: RelPath) = dao.record(pairId, path)?.toRecord()
    override fun allRecords(): Collection<FileRecord> = dao.records(pairId).map { it.toRecord() }
    override fun recordByFileId(fileId: Long) = dao.recordByFileId(pairId, fileId)?.toRecord()
    override fun put(record: FileRecord) = dao.putRecord(record.toRow())
    override fun remove(path: RelPath) = dao.deleteRecord(pairId, path)

    override fun remoteIndex(): RemoteIndex? {
        val i = dao.remoteIndex(pairId) ?: return null
        return RemoteIndex(i.rootEtag, dao.remoteEntries(pairId).map { RemoteEntry(it.path, it.isDir, it.fileId, it.etag, it.mtime, it.size) })
    }
    override fun putRemoteIndex(index: RemoteIndex) = dao.putRemoteIndex(
        RemoteIndexRow(pairId, index.rootEtag),
        index.entries.map { RemoteEntryRow(pairId, it.path, it.isDir, it.fileId, it.etag, it.mtime, it.size) },
    )

    override fun noteChange(path: RelPath, isDir: Boolean, at: Long, source: ChangeSource) =
        dao.insertChange(ChangeRow(pairId = pairId, path = path, isDir = isDir, at = at, source = source.name))
    override fun changeCounts(since: Long): List<PathChangeCount> =
        countChanges(dao.changesSince(pairId, since).map { Triple(it.path, it.isDir, it.at) })

    private fun RecordRow.toRecord() = FileRecord(path, isDir, fileId, etag, localMtime, localSize, remoteMtime, hash)
    private fun FileRecord.toRow() = RecordRow(pairId, path, isDir, fileId, etag, localMtime, localSize, remoteMtime, hash)
}
