package town.kind.ncsync.engine

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Which synced state a stored base belongs to: the server's ETag and file ID,
 * and the phone file's size and mtime, as in the [FileRecord]. A base is used
 * only while the record still has exactly this fingerprint. A stale base is
 * dangerous: it can make one side look unchanged and silently drop its edit.
 */
data class BaseFingerprint(val etag: String, val fileId: Long, val size: Long, val mtime: Long) {
    companion object { fun of(r: FileRecord) = BaseFingerprint(r.etag, r.fileId, r.localSize, r.localMtime) }
}

/**
 * The last synced bytes of each text file, for three-way merges. Every base
 * is stored with the fingerprint of the record it belongs to.
 */
interface BaseStore {
    /** The base for [record]'s path, only if it was saved for exactly this record's state; else null. */
    fun get(record: FileRecord): ByteArray?
    /** Saves [bytes] as the base for [record] (replacing any earlier one at that path). */
    fun put(record: FileRecord, bytes: ByteArray)
    fun remove(path: RelPath)
    /**
     * A synced file moved from [from] to [to]. Its base moves too, if it was
     * valid for [old]; it is then stamped with [new]'s fingerprint. A base
     * that wasn't valid is dropped, never carried over.
     */
    fun move(from: RelPath, to: RelPath, old: FileRecord, new: FileRecord)
}

class InMemoryBaseStore : BaseStore {
    private class Entry(val fp: BaseFingerprint, val bytes: ByteArray)
    private val map = HashMap<RelPath, Entry>()
    @Synchronized override fun get(record: FileRecord) =
        map[record.path]?.takeIf { it.fp == BaseFingerprint.of(record) }?.bytes?.copyOf()
    @Synchronized override fun put(record: FileRecord, bytes: ByteArray) { map[record.path] = Entry(BaseFingerprint.of(record), bytes.copyOf()) }
    @Synchronized override fun remove(path: RelPath) { map.remove(path) }
    @Synchronized override fun move(from: RelPath, to: RelPath, old: FileRecord, new: FileRecord) {
        val e = map.remove(from)
        map.remove(to)
        if (e != null && e.fp == BaseFingerprint.of(old)) map[to] = Entry(BaseFingerprint.of(new), e.bytes)
    }
    @Synchronized fun size() = map.size
    @Synchronized fun paths(): Set<RelPath> = map.keys.toSet()
}

/**
 * Bases as files in [dir], each named by the SHA-256 of its path. A file holds
 * a header (path and fingerprint) and then the bytes; it is written to a
 * temporary file and renamed, so a crash leaves the old base or the new one.
 * A file that can't be read, or whose header doesn't match, counts as no base.
 */
class FileBaseStore(private val dir: File) : BaseStore {
    private fun fileFor(path: RelPath) = File(dir, sha256(path))

    private fun header(path: RelPath, fp: BaseFingerprint) =
        "ncsync-base 1\n${path.replace("\n", "\\n")}\n${fp.etag.replace("\n", " ")}\n${fp.fileId}\n${fp.size}\n${fp.mtime}\n"

    @Synchronized override fun get(record: FileRecord): ByteArray? = try {
        val f = fileFor(record.path)
        if (!f.isFile) null else {
            val data = f.readBytes()
            val h = header(record.path, BaseFingerprint.of(record)).toByteArray(StandardCharsets.UTF_8)
            if (data.size >= h.size && data.copyOfRange(0, h.size).contentEquals(h)) data.copyOfRange(h.size, data.size) else null
        }
    } catch (e: java.io.IOException) { null }

    @Synchronized override fun put(record: FileRecord, bytes: ByteArray) {
        write(record.path, BaseFingerprint.of(record), bytes)
    }

    private fun write(path: RelPath, fp: BaseFingerprint, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, ".tmp-" + sha256(path) + "-" + System.nanoTime())
        try {
            tmp.writeBytes(header(path, fp).toByteArray(StandardCharsets.UTF_8) + bytes)
            Files.move(tmp.toPath(), fileFor(path).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { tmp.delete() }
    }

    @Synchronized override fun remove(path: RelPath) { fileFor(path).delete() }

    @Synchronized override fun move(from: RelPath, to: RelPath, old: FileRecord, new: FileRecord) {
        val bytes = get(old.copy(path = from))
        remove(from); remove(to)
        if (bytes != null) write(to, BaseFingerprint.of(new), bytes)
    }

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
