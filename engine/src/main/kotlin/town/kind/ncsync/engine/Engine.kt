package town.kind.ncsync.engine

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lists everything under a local folder. Symlinks are not followed, and a folder that can't be read
 * is skipped (as before: [Files.walkFileTree]'s visitFileFailed).
 *
 * On Android's shared storage each folder read waits on the FUSE layer, not the CPU; the layer serves
 * several at once. Timed on a Pixel 8 (36k entries): 21–31 s one at a time, 9.5–11 s eight at a time,
 * slower again at 12–16 (logs of session 36). [scan]'s `parallelism` is how many folders are read at once.
 */
object LocalScanner {
    fun scan(root: Path, parallelism: Int = 1): List<LocalEntry> {
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "not a folder: $root" }
        return if (parallelism <= 1) walk(root) else ParallelWalk(root, parallelism).run()
    }

    /**
     * A scan that reads only [scope]'s folders and takes everything else from [records], as it was at
     * the last sync. For a run started by a change trigger that named the changed paths: what wasn't
     * named is assumed unchanged, and the next full scan checks it. A path is read if it's a direct child
     * of a folder in [scope] mapped to false, or anywhere under one mapped to true ("" is the root).
     * Folders in [scope] that exist on disk, and their ancestors, are listed as folders too.
     *
     * Safe to be wrong in one direction only: a file outside the scope that changed is simply not seen
     * this run (the Executor still checks the disk before writing or deleting, see `expectLocal`).
     * A scope folder that is gone is a reason for a full scan: [scanScoped] returns null.
     */
    fun scanScoped(root: Path, scope: Map<RelPath, Boolean>, records: Collection<FileRecord>, parallelism: Int = 1): List<LocalEntry>? {
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "not a folder: $root" }
        if (scope.keys.any { !Files.isDirectory(at(root, it), LinkOption.NOFOLLOW_LINKS) }) return null
        if (scope[""] == true) return scan(root, parallelism)
        fun inScope(p: RelPath) = scope.any { (folder, deep) ->
            if (deep) folder.isEmpty() || p.startsWith("$folder/") else (p.parent() ?: "") == folder
        }
        val out = linkedMapOf<RelPath, LocalEntry>()
        for (r in records) if (!inScope(r.path)) out[r.path] = LocalEntry(r.path, r.isDir, r.localMtime, r.localSize)
        for ((folder, deep) in scope) {
            var a: RelPath? = folder
            while (!a.isNullOrEmpty()) { out[a] = LocalEntry(a, true); a = a.parent() }
            val dir = at(root, folder)
            if (deep) scan(dir, parallelism).forEach { e -> val p = join(folder, e.path); out[p] = e.copy(path = p) }
            else listOne(dir) { name, attrs -> entry(join(folder, name), attrs)?.let { out[it.path] = it } }
        }
        return out.values.toList()
    }

    private fun at(root: Path, rel: RelPath): Path = if (rel.isEmpty()) root else root.resolve(rel)
    private fun join(folder: RelPath, name: String) = if (folder.isEmpty()) name else "$folder/$name"

    /** A file or folder as [scan] lists it, or null for what it skips (links, part files). */
    private fun entry(path: RelPath, attrs: BasicFileAttributes): LocalEntry? = when {
        attrs.isDirectory -> LocalEntry(path, true)
        attrs.isRegularFile && !Transfers.isPartFile(path.name()) -> LocalEntry(path, false, attrs.lastModifiedTime().toMillis(), attrs.size())
        else -> null
    }

    /** Calls [each] for every entry directly in [dir]; a folder that can't be read is skipped. */
    private fun listOne(dir: Path, each: (String, BasicFileAttributes) -> Unit) {
        try {
            Files.newDirectoryStream(dir).use { stream ->
                for (p in stream) {
                    val attrs = try { Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
                        catch (e: java.io.IOException) { continue }
                    each(p.fileName.toString(), attrs)
                }
            }
        } catch (e: java.io.IOException) { }
    }

    private fun walk(root: Path): List<LocalEntry> {
        val out = mutableListOf<LocalEntry>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root) out += LocalEntry(rel(root, dir), true)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                entry(rel(root, file), attrs)?.takeIf { !it.isDir }?.let { out += it }
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: java.io.IOException) = FileVisitResult.CONTINUE
        })
        return out
    }

    /**
     * One task per folder on a fixed pool: a task lists its folder and queues a task for each folder in it,
     * so big and small branches share the workers without planning. Anything but an IOException stops the
     * scan and is thrown: a half scan would look like deletes.
     */
    private class ParallelWalk(private val root: Path, parallelism: Int) {
        private val pool = Executors.newFixedThreadPool(parallelism)
        private val out = ConcurrentLinkedQueue<LocalEntry>()
        private val pending = AtomicInteger()
        private val done = CountDownLatch(1)
        private val failure = AtomicReference<Throwable?>()

        fun run(): List<LocalEntry> {
            try {
                submit(root, "")
                done.await()
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(10, TimeUnit.SECONDS)
            }
            failure.get()?.let { throw it }
            return out.toList()
        }

        private fun submit(dir: Path, rel: RelPath) {
            pending.incrementAndGet()
            try {
                pool.execute {
                    try {
                        if (failure.get() == null) listOne(dir) { name, attrs ->
                            val p = join(rel, name)
                            entry(p, attrs)?.let { e -> out += e; if (e.isDir) submit(dir.resolve(name), p) }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        if (pending.decrementAndGet() == 0 || failure.get() != null) done.countDown()
                    }
                }
            } catch (t: Throwable) {
                // Rejected (the pool is shutting down after a failure): count it out.
                failure.compareAndSet(null, t)
                if (pending.decrementAndGet() == 0 || failure.get() != null) done.countDown()
            }
        }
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
        /** Told each step's name and milliseconds, for timing a slow plan. */
        step: (String, Long) -> Unit = { _, _ -> },
    ): Plan {
        var t = System.nanoTime()
        fun lap(name: String) { val now = System.nanoTime(); step(name, (now - t) / 1_000_000); t = now }
        // One read of the records (tens of thousands of rows on a whole server): redate updates its own copy.
        val all = store.allRecords()
        lap("records ${all.size}")
        val (records, redated) = redate(local, all)
        lap("redate ${redated.size}")
        val c = Classifier(ignore, cantStore = cantStore).classify(local, remote, records)
        lap("classify")
        noteChanges(c, firstSync = isFirstSync(c, records.size), source = source)
        lap("note changes")
        // Count only what the sync considers: a wiped folder that still holds an ignored file is still empty.
        val localKept = local.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        val remoteKept = remote.byPath.values.count { !ignore.isIgnored(it.path, it.isDir) }
        lap("counts")
        val p = Planner.plan(c)
        lap("planner")
        return p.copy(scan = ScanFacts(localKept, remoteKept, localRootMissing, remoteRootMissing), redated = redated)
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
     * A first sync, for [noteChanges]: no records yet, or more files without a record than with one. The second
     * catches a first sync that was stopped and resumed: the first part left some records, and without it every
     * file the rest brings in was noted as a change (30,478 of them on the phone, 2026-12-11).
     */
    internal fun isFirstSync(c: Classification, recorded: Int): Boolean =
        recorded == 0 || c.changes.count { it is Change.NewLocal || it is Change.NewRemote || it is Change.NewBoth } > recorded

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
