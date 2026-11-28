package town.kind.ncsync.engine

/** Where a change was noticed. Kept with each count so the picker can explain itself. */
enum class ChangeSource { SCAN, PUSH, CONTENT_TRIGGER }

/** How often one path changed in a time window. */
data class PathChangeCount(val path: RelPath, val isDir: Boolean, val count: Int, val lastChange: Long)

/**
 * The sync state of one folder pair: a [FileRecord] per path as of the last
 * sync, and a log of changes per path for the ignore picker.
 *
 * In memory for now ([InMemoryStateStore]); the Android app backs it with Room.
 */
interface StateStore {
    fun record(path: RelPath): FileRecord?
    fun allRecords(): Collection<FileRecord>
    fun recordByFileId(fileId: Long): FileRecord?
    fun put(record: FileRecord)
    fun remove(path: RelPath)

    /** The last complete server listing of this pair, if any. */
    fun remoteIndex(): RemoteIndex?
    fun putRemoteIndex(index: RemoteIndex)

    /** Note that [path] changed at [at] (ms since epoch). */
    fun noteChange(path: RelPath, isDir: Boolean, at: Long, source: ChangeSource)

    /**
     * Paths by how often they changed since [since], most frequent first.
     * Files count their own changes; a folder counts every change below it,
     * so a churning folder (a log folder, say) rises as a whole.
     */
    fun changeCounts(since: Long): List<PathChangeCount>
}

/**
 * The server side of a pair as last listed, whole, with the root's ETag at the
 * time. Separate from the [FileRecord]s: records only cover what has been
 * synced, the index covers everything the server had.
 */
data class RemoteIndex(val rootEtag: String, val entries: List<RemoteEntry>)

class InMemoryStateStore : StateStore {
    private var index: RemoteIndex? = null
    @Synchronized override fun remoteIndex() = index
    @Synchronized override fun putRemoteIndex(index: RemoteIndex) { this.index = index }

    private val records = linkedMapOf<RelPath, FileRecord>()
    private val byId = hashMapOf<Long, RelPath>()

    private data class Change(val path: RelPath, val isDir: Boolean, val at: Long, val source: ChangeSource)
    private val changes = mutableListOf<Change>()

    @Synchronized override fun record(path: RelPath) = records[path]
    @Synchronized override fun allRecords(): Collection<FileRecord> = records.values.toList()
    @Synchronized override fun recordByFileId(fileId: Long) = byId[fileId]?.let { records[it] }

    @Synchronized override fun put(record: FileRecord) {
        records.remove(record.path)?.let { byId.remove(it.fileId) }
        // A file ID belongs to one path only: drop a stale record that still claims it.
        byId[record.fileId]?.let { if (it != record.path) records.remove(it) }
        records[record.path] = record
        byId[record.fileId] = record.path
    }

    @Synchronized override fun remove(path: RelPath) {
        records.remove(path)?.let { byId.remove(it.fileId) }
    }

    @Synchronized override fun noteChange(path: RelPath, isDir: Boolean, at: Long, source: ChangeSource) {
        changes += Change(path, isDir, at, source)
    }

    @Synchronized override fun changeCounts(since: Long): List<PathChangeCount> =
        countChanges(changes.filter { it.at >= since }.map { Triple(it.path, it.isDir, it.at) })
}

/**
 * Shared by store implementations: count each change against its own path and
 * every folder above it. Input triples are (path, isDir, time).
 */
fun countChanges(changes: List<Triple<RelPath, Boolean, Long>>): List<PathChangeCount> {
    data class Acc(var isDir: Boolean, var count: Int, var last: Long)
    val acc = hashMapOf<RelPath, Acc>()
    for ((path, isDir, at) in changes) {
        acc.getOrPut(path) { Acc(isDir, 0, 0) }.apply { count++; last = maxOf(last, at); this.isDir = this.isDir || isDir }
        var p = path.parent()
        while (p != null) {
            acc.getOrPut(p) { Acc(true, 0, 0) }.apply { count++; last = maxOf(last, at); this.isDir = true }
            p = p.parent()
        }
    }
    return acc.map { (path, a) -> PathChangeCount(path, a.isDir, a.count, a.last) }
        .sortedWith(compareByDescending<PathChangeCount> { it.count }.thenByDescending { it.lastChange }.thenBy { it.path })
}
