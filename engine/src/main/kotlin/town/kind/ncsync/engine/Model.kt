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
    /**
     * SHA-256 (lower-case hex) of the phone file's content as synced, when known: set when the app
     * writes the file itself (downloads, merges), for files up to [Hashes.MAX_BYTES]. See [SyncEngine.plan].
     */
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

/** Content hashes for [FileRecord.hash]. */
object Hashes {
    /** Bigger files aren't hashed: reading them again costs more than the check is worth. */
    const val MAX_BYTES: Long = 64L * 1024 * 1024

    fun sha256(bytes: ByteArray): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256(f: java.io.File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return hex(md.digest())
    }

    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }
}
