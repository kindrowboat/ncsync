package town.kind.ncsync.engine

/**
 * Paths inside a folder pair are relative to the pair's root, use `/` as the
 * separator, and have no leading or trailing slash: `notes/today.md`.
 * The pair root itself is never an entry.
 */
typealias RelPath = String

fun RelPath.parent(): RelPath? = lastIndexOf('/').let { if (it < 0) null else substring(0, it) }
fun RelPath.name(): String = substringAfterLast('/')

/** True if [this] is [ancestor] or lies somewhere below it. */
fun RelPath.isAtOrUnder(ancestor: RelPath): Boolean =
    this == ancestor || startsWith("$ancestor/")

/** A file or folder as the phone sees it now. */
data class LocalEntry(
    val path: RelPath,
    val isDir: Boolean,
    /** Milliseconds since the epoch. Folders: ignored. */
    val mtime: Long = 0,
    val size: Long = 0,
    /** Only when hashing is on for this pair. */
    val hash: String? = null,
)

/** A file or folder as the server sees it now. */
data class RemoteEntry(
    val path: RelPath,
    val isDir: Boolean,
    /** Nextcloud's `oc:fileid`. Survives renames and moves. */
    val fileId: Long,
    val etag: String,
    /** Milliseconds since the epoch, from `getlastmodified` (second precision). */
    val mtime: Long = 0,
    val size: Long = 0,
)

/**
 * What both sides looked like at the end of the last sync of this path.
 * Each side is compared with this record, never with the other side directly.
 */
data class FileRecord(
    val path: RelPath,
    val isDir: Boolean,
    val fileId: Long,
    val etag: String,
    val localMtime: Long,
    val localSize: Long,
    val remoteMtime: Long = 0,
    val hash: String? = null,
)

/** Everything one side holds under a pair root, keyed by path. */
class Snapshot<E>(entries: Collection<E>, key: (E) -> RelPath) {
    val byPath: Map<RelPath, E> = entries.associateBy(key)
    operator fun get(path: RelPath): E? = byPath[path]
    val paths: Set<RelPath> get() = byPath.keys
    val size: Int get() = byPath.size
}

fun localSnapshot(entries: Collection<LocalEntry>) = Snapshot(entries) { it.path }
fun remoteSnapshot(entries: Collection<RemoteEntry>) = Snapshot(entries) { it.path }
