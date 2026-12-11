package town.kind.ncsync.engine

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Lists everything under a local folder. Symlinks are not followed. */
object LocalScanner {
    fun scan(root: Path): List<LocalEntry> {
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "not a folder: $root" }
        val out = mutableListOf<LocalEntry>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root) out += LocalEntry(rel(root, dir), true)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && !Transfers.isPartFile(file.fileName.toString()))
                    out += LocalEntry(rel(root, file), false, attrs.lastModifiedTime().toMillis(), attrs.size())
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: java.io.IOException) = FileVisitResult.CONTINUE
        })
        return out
    }

    private fun rel(root: Path, p: Path) = root.relativize(p).joinToString("/") { it.toString() }
}

/**
 * Ties the parts together for one folder pair: classify, count changes for
 * the ignore picker, plan. [Executor] runs the plan.
 *
 * With [localRoot], a file whose size matches its record but whose mtime doesn't is checked by content before
 * it counts as edited (see [redate]). [bases] lets records without a [FileRecord.hash] be checked against their
 * saved base.
 */
class SyncEngine(
    private val store: StateStore,
    private val ignore: IgnoreRules,
    private val clock: () -> Long = System::currentTimeMillis,
    private val localRoot: java.io.File? = null,
    private val bases: BaseStore? = null,
    /** See [Classifier]'s `cantStore`: on a phone, [PhoneNames.problem]. */
    private val cantStore: (RelPath) -> String? = { null },
) {
    fun plan(
        local: Snapshot<LocalEntry>, remote: Snapshot<RemoteEntry>, source: ChangeSource = ChangeSource.SCAN,
        localRootMissing: Boolean = false, remoteRootMissing: Boolean = false,
    ): Plan {
        // One read of the records (tens of thousands of rows on a whole server): redate updates its own copy.
        val (records, redated) = redate(local, store.allRecords())
        val c = Classifier(ignore, cantStore = cantStore).classify(local, remote, records)
        noteChanges(c, firstSync = records.isEmpty(), source = source)
        // Count only what the sync considers: a wiped folder that still holds an ignored file is still empty.
        val localKept = local.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        val remoteKept = remote.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        return Planner.plan(c).copy(scan = ScanFacts(localKept, remoteKept, localRootMissing, remoteRootMissing), redated = redated)
    }

    /**
     * Finding (f): on Android's shared storage, a file renamed over an existing one sometimes takes back the
     * replaced file's mtime a few seconds later, though the new content stays. The app reads the right mtime
     * right after the write and records it, so the next scan sees a different mtime and would call the file
     * edited on the phone (and, if the server changed too, keep both).
     *
     * So: a file whose size matches its record but whose mtime doesn't is hashed and compared with the record's
     * [FileRecord.hash], or failing that with its saved base. If the content is the same, the file wasn't
     * edited: its record takes the mtime on disk (and its base moves along), so it classifies as unchanged.
     * Only the date is changed, and only when the content is proven the same. Returns [records] with the re-dated ones updated, and the paths re-dated.
     */
    private fun redate(local: Snapshot<LocalEntry>, records: Collection<FileRecord>): Pair<Collection<FileRecord>, List<RelPath>> {
        val root = localRoot ?: return records to emptyList()
        val out = mutableListOf<RelPath>()
        val updated = hashMapOf<RelPath, FileRecord>()
        for (rec in records) {
            if (rec.isDir) continue
            val l = local[rec.path] ?: continue
            if (l.isDir || l.size != rec.localSize || l.mtime == rec.localMtime || l.size > Hashes.MAX_BYTES) continue
            val base = if (rec.hash == null) runCatching { bases?.get(rec) }.getOrNull() else null
            val expected = rec.hash ?: base?.let(Hashes::sha256) ?: continue
            val f = java.io.File(root, rec.path)
            val actual = try {
                if (f.lastModified() != l.mtime || f.length() != l.size) continue
                Hashes.sha256(f).takeIf { f.lastModified() == l.mtime && f.length() == l.size }
            } catch (e: java.io.IOException) { null } ?: continue
            if (actual != expected) continue
            val now = rec.copy(localMtime = l.mtime, hash = actual)
            store.put(now)
            updated[rec.path] = now
            bases?.let { b -> runCatching { (base ?: b.get(rec))?.let { b.put(now, it) } ?: b.remove(rec.path) } }
            out += rec.path
        }
        return (if (updated.isEmpty()) records else records.map { updated[it.path] ?: it }) to out
    }

    /**
     * Count what changed, for the ignore picker. On a first sync everything
     * looks new, which says nothing about how often it changes, so nothing is
     * counted. Ignored paths aren't seen, so they aren't counted either.
     */
    private fun noteChanges(c: Classification, firstSync: Boolean, source: ChangeSource) {
        if (firstSync) return
        val now = clock()
        for (ch in c.changes) when (ch) {
            is Change.Unchanged, is Change.NewBoth -> {}
            is Change.MovedLocal, is Change.MovedRemote -> store.noteChange(ch.path, ch.isDir, now, source)
            else -> if (!ch.isDir) store.noteChange(ch.path, false, now, source)
        }
    }
}

/**
 * Builds records from a state where both sides agree: after a sync has run,
 * or for adopting files that are already the same on both sides.
 */
object Records {
    fun of(local: LocalEntry, remote: RemoteEntry) = FileRecord(
        path = remote.path, isDir = remote.isDir, fileId = remote.fileId, etag = remote.etag,
        localMtime = local.mtime, localSize = local.size, remoteMtime = remote.mtime, hash = local.hash,
    )
}
