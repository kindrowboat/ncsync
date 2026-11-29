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
 */
class SyncEngine(
    private val store: StateStore,
    private val ignore: IgnoreRules,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun plan(
        local: Snapshot<LocalEntry>, remote: Snapshot<RemoteEntry>, source: ChangeSource = ChangeSource.SCAN,
        localRootMissing: Boolean = false, remoteRootMissing: Boolean = false,
    ): Plan {
        val records = store.allRecords()
        val c = Classifier(ignore).classify(local, remote, records)
        noteChanges(c, firstSync = records.isEmpty(), source = source)
        // Count only what the sync considers: a wiped folder that still holds an ignored file is still empty.
        val localKept = local.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        val remoteKept = remote.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        return Planner.plan(c).copy(scan = ScanFacts(localKept, remoteKept, localRootMissing, remoteRootMissing))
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
