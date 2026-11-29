package town.kind.ncsync.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a run did. Nothing in [conflicts] or [failed] was changed on either side. */
data class RunReport(
    val done: List<Action>,
    /** The plan's own conflicts, plus actions that found the other side changed since the plan. */
    val conflicts: List<Action.Conflict>,
    /** Actions that hit an error; the next sync tries them again. */
    val failed: List<Pair<Action, String>>,
    /** Set when the mass-delete limit stopped the run before it started. */
    val paused: MassDeletePause? = null,
)

/** The run would delete [files] files, more than [limit]; nothing was done. */
data class MassDeletePause(val files: Int, val limit: Int)

/**
 * Carries out a [Plan] for one folder pair, in the plan's order (moves, folders,
 * transfers, deletes), and writes the [StateStore] record after each action, so
 * a run cut short leaves records that match what was really done. Transfers run
 * [parallelism] at a time; everything else runs one by one.
 *
 * Safety:
 * - **Each action checks its side is still as the plan saw it**, just before it
 *   acts: uploads and server deletes by `If-Match` (412 becomes a conflict);
 *   downloads, local moves and local deletes by the file's mtime and size. A file
 *   changed in between is left alone and reported as a conflict.
 * - **Server deletes go to Nextcloud's trash** (a plain WebDAV `DELETE` does that
 *   when the server has the trash bin). A file delete carries `If-Match`. A
 *   folder is listed again just before its delete, and is deleted only if
 *   everything inside still matches its sync record (Nextcloud refuses
 *   `If-Match` on a folder delete; see [Transfers.deleteRemoteFolder]).
 * - **Local deletes move to [localTrash]**, under a folder named for the run's
 *   time, keeping their paths. [localTrash] must be outside the pair root.
 *   At the end of each run, [emptyTrash] removes run folders older than
 *   [trashKeepDays] days (30 by default, Nextcloud's own default).
 * - **The mass-delete limit**: if the plan would delete more than
 *   [massDeleteLimit] files (counted inside deleted folders too), nothing runs
 *   unless [allowMassDelete] is set. The caller asks the user and runs again.
 *
 * Conflicts are only reported for now (milestone 5 resolves them).
 */
class Executor(
    private val store: StateStore,
    private val transfers: Transfers,
    private val localRoot: File,
    private val localTrash: File,
    private val massDeleteLimit: Int = 50,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How many transfers run at once. The [store] must be safe to use from several threads. */
    private val parallelism: Int = 4,
    /** Days a local delete stays in [localTrash] before a run empties it. The app's settings choose it. */
    private val trashKeepDays: Int = 30,
) {
    init {
        require(!localTrash.canonicalFile.toPath().startsWith(localRoot.canonicalFile.toPath())) { "the trash folder must be outside the pair root" }
    }

    /**
     * Runs [plan]. What each side looked like is taken from the plan's own
     * classification, so every check is against what the plan saw.
     */
    fun run(plan: Plan, allowMassDelete: Boolean = false): RunReport {
        val local = HashMap<RelPath, LocalEntry>(); val remote = HashMap<RelPath, RemoteEntry>()
        for (ch in plan.classification.changes) {
            val (l, r) = when (ch) {
                is Change.LocalChanged -> ch.local to ch.remote
                is Change.RemoteChanged -> ch.local to ch.remote
                is Change.BothChanged -> ch.local to ch.remote
                is Change.NewBoth -> ch.local to ch.remote
                is Change.NewLocal -> ch.local to null
                is Change.NewRemote -> null to ch.remote
                is Change.DeletedLocal -> null to ch.remote
                is Change.DeletedRemote -> ch.local to null
                else -> null to null
            }
            l?.let { local[ch.path] = it }; r?.let { remote[ch.path] = it }
        }

        val deleting = countDeletedFiles(plan)
        if (deleting > massDeleteLimit && !allowMassDelete)
            return RunReport(emptyList(), plan.conflicts, emptyList(), MassDeletePause(deleting, massDeleteLimit))

        val done = mutableListOf<Action>()
        val conflicts = plan.conflicts.toMutableList()
        val failed = mutableListOf<Pair<Action, String>>()
        val trashRun = File(localTrash, TRASH_NAME.format(Instant.ofEpochMilli(clock())))

        // The report lists are shared by the parallel transfers.
        fun attempt(a: Action, onTaken: String = "changed on the server since the plan was made", body: () -> Unit) {
            val outcome: () -> Unit = try { body(); { done += a } }
            catch (e: PreconditionFailed) { { conflicts += Action.Conflict(a.path, onTaken) } }
            catch (e: ChangedLocally) { { conflicts += Action.Conflict(a.path, e.message!!) } }
            catch (e: DavException) { if (e.status == 401) throw e; { failed += a to (e.message ?: "HTTP ${e.status}") } }
            catch (e: java.io.IOException) { { failed += a to (e.message ?: e.toString()) } }
            synchronized(done) { outcome() }
        }

        // In the plan's order: moves and folders, then transfers, then deletes.
        // The transfers (each its own path, their folders already made) run
        // [parallelism] at a time.
        val isTransfer = { a: Action -> a is Action.Upload || a is Action.Download }
        val before = plan.actions.takeWhile { !isTransfer(it) }
        val transfers = plan.actions.drop(before.size).takeWhile(isTransfer)
        val after = plan.actions.drop(before.size + transfers.size)
        check((before + after).none(isTransfer)) { "the plan's transfers aren't together" }

        fun sequential(actions: List<Action>) {
            for (a in actions) if (a !is Action.Conflict) attempt(a) { runOne(a, local, remote, trashRun) }
        }
        sequential(before)
        // New files: large ones are tasks of their own, small ones go in bulk
        // batches, one task each. Anything a batch leaves for plain PUT goes in a
        // second round, so no more than [parallelism] requests run at once.
        val newUploads = transfers.filterIsInstance<Action.Upload>().filter { it.ifMatch == null }
        val (inBulk, alone) = newUploads.partition { this.transfers.goesInBulk(file(it.path)) }
        val byPath = inBulk.associateBy { it.path }
        val sendAgain = mutableListOf<Pair<Action.Upload, Pair<Long, Long>>>()
        val tasks: List<() -> Unit> = transfers.filter { it !in newUploads }.map { a ->
            { attempt(a) { if (a is Action.Upload) upload(a) else runOne(a, local, remote, trashRun) } }
        } + alone.map { a -> { attempt(a, TAKEN) { uploadAlone(a) } } } +
            this.transfers.bulkBatches(inBulk.map { it.path to file(it.path) }).map { batch ->
                { uploadBatch(batch.map { byPath.getValue(it.first) }, done, conflicts, failed, sendAgain) }
            }
        inParallel(tasks)
        inParallel(sendAgain.map { (a, stat) -> {
            attempt(a, TAKEN) { putUploaded(a.path, this.transfers.sendAgain(a.path, file(a.path)), stat.first, stat.second, null) }
        } })
        sequential(after)
        // A trash that can't be emptied shouldn't fail the sync; the next run tries again.
        runCatching { emptyTrash(trashKeepDays) }
        return RunReport(done, conflicts, failed)
    }

    /** Runs [tasks], [parallelism] at a time, and waits for them all. The first exception is rethrown. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun inParallel(tasks: List<() -> Unit>) {
        if (parallelism <= 1 || tasks.size <= 1) { tasks.forEach { it() }; return }
        val io = Dispatchers.IO.limitedParallelism(parallelism)
        runBlocking { coroutineScope { tasks.map { t -> async(io) { t() } }.awaitAll() } }
    }

    /**
     * Empties run folders in [localTrash] older than [keepDays] days, judged by
     * the run time in each folder's name. Anything in the trash not named like
     * a run folder is left alone. Returns the folders removed.
     */
    fun emptyTrash(keepDays: Int = 30): List<File> {
        require(keepDays >= 0)
        val cutoff = Instant.ofEpochMilli(clock()).minusSeconds(keepDays * 86_400L)
        val old = localTrash.listFiles().orEmpty().filter { f ->
            f.isDirectory && runCatching { Instant.from(TRASH_NAME.parse(f.name)) }.getOrNull()?.isBefore(cutoff) == true
        }
        old.forEach { it.deleteRecursively() }
        return old
    }

    private fun runOne(a: Action, local: Map<RelPath, LocalEntry>, remote: Map<RelPath, RemoteEntry>, trashRun: File) {
        when (a) {
            is Action.MoveLocal -> {
                val from = file(a.from); val to = file(a.path)
                if (!from.exists()) throw ChangedLocally("${a.from} is gone from the phone")
                if (to.exists()) throw ChangedLocally("${a.path} already exists on the phone")
                to.parentFile.mkdirs()
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
                rekey(a.from, a.path)
            }
            is Action.MoveRemote -> {
                val isDir = store.record(a.from)?.isDir ?: file(a.path).isDirectory
                transfers.moveRemote(a.from, a.path, isDir)
                rekey(a.from, a.path)
            }
            is Action.MkdirLocal -> {
                val dir = file(a.path)
                if (dir.exists() && !dir.isDirectory) throw ChangedLocally("${a.path} is a file on the phone now")
                dir.mkdirs()
                val r = remote[a.path]
                store.put(FileRecord(a.path, true, r?.fileId ?: -1, r?.etag ?: "", 0, 0))
            }
            is Action.MkdirRemote -> {
                val id = transfers.mkdir(a.path)
                store.put(FileRecord(a.path, true, id, "", 0, 0))
            }
            is Action.Download -> {
                val target = file(a.path)
                expectLocal(a.path, local[a.path]?.let { it.mtime to it.size })
                val r = remote[a.path]
                val res = transfers.download(a.path, target, r?.etag)
                store.put(FileRecord(a.path, false, if (res.fileId >= 0) res.fileId else r?.fileId ?: -1, res.etag,
                    target.lastModified(), target.length(), remoteMtime = target.lastModified()))
            }
            is Action.DeleteLocal -> {
                val f = file(a.path)
                if (f.exists()) {
                    checkUnchangedSince(a.path, f)
                    val dest = File(trashRun, a.path)
                    dest.parentFile.mkdirs()
                    Files.move(f.toPath(), dest.toPath())
                }
                forget(a.path)
            }
            is Action.DeleteRemote -> {
                if (a.isDir) transfers.deleteRemoteFolder(a.path, store.allRecords().filter { it.path.isAtOrUnder(a.path) })
                else transfers.deleteRemote(a.path, a.ifMatch)
                forget(a.path)
            }
            is Action.Adopt -> {
                val l = local[a.path]; val r = remote[a.path]
                if (l != null && r != null) store.put(Records.of(l, r))
            }
            is Action.Forget -> store.remove(a.path)
            is Action.Upload, is Action.Conflict -> error("handled in run()")
        }
    }

    private fun upload(a: Action.Upload) {
        val f = file(a.path)
        val (mtime, size) = statFile(a.path, f)
        val knownId = store.record(a.path)?.fileId
        val res = transfers.upload(a.path, f, a.ifMatch, knownId ?: -1)
        putUploaded(a.path, res, mtime, size, knownId)
    }

    /** A new file too big for the bulk endpoint: one upload, `If-None-Match: *`. */
    private fun uploadAlone(a: Action.Upload) {
        val f = file(a.path)
        val (mtime, size) = statFile(a.path, f)
        putUploaded(a.path, transfers.upload(a.path, f, null), mtime, size, null)
    }

    /** One bulk batch. Paths the reply didn't confirm go to [sendAgain], with what they looked like. */
    private fun uploadBatch(
        actions: List<Action.Upload>,
        done: MutableList<Action>, conflicts: MutableList<Action.Conflict>, failed: MutableList<Pair<Action, String>>,
        sendAgain: MutableList<Pair<Action.Upload, Pair<Long, Long>>>,
    ) {
        val stats = mutableMapOf<RelPath, Pair<Long, Long>>()
        val ready = actions.filter { a ->
            try { stats[a.path] = statFile(a.path, file(a.path)); true }
            catch (e: ChangedLocally) { synchronized(done) { conflicts += Action.Conflict(a.path, e.message!!) }; false }
        }
        if (ready.isEmpty()) return
        val o = transfers.sendBatch(ready.map { it.path to file(it.path) })
        val again = o.sendAgain.map { it.first }.toSet()
        synchronized(done) {
            for (a in ready) {
                if (a.path in again) { sendAgain += a to stats.getValue(a.path); continue }
                o.results.getValue(a.path).fold(
                    onSuccess = { res -> val (m, s) = stats.getValue(a.path); putUploaded(a.path, res, m, s, null); done += a },
                    onFailure = { e ->
                        when (e) {
                            is PreconditionFailed -> conflicts += Action.Conflict(a.path, TAKEN)
                            else -> failed += a to (e.message ?: e.toString())
                        }
                    },
                )
            }
        }
    }

    private fun putUploaded(path: RelPath, res: TransferResult, mtime: Long, size: Long, knownId: Long?) {
        // The server keeps the phone's mtime to the second (X-OC-Mtime).
        store.put(FileRecord(path, false, if (res.fileId >= 0) res.fileId else knownId ?: -1, res.etag, mtime, size, remoteMtime = mtime / 1000 * 1000))
    }

    /** The file's mtime and size now, read before it's sent. */
    private fun statFile(path: RelPath, f: File): Pair<Long, Long> {
        if (!f.isFile) throw ChangedLocally("$path is gone from the phone")
        return f.lastModified() to f.length()
    }

    /** The phone copy must still be what the plan saw: [expected] (mtime, size), or no file at all. */
    private fun expectLocal(path: RelPath, expected: Pair<Long, Long>?) {
        val f = file(path)
        val now = if (Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) f.lastModified() to f.length() else null
        if (now != expected) throw ChangedLocally(if (expected == null) "$path appeared on the phone since the plan was made" else "$path changed on the phone since the plan was made")
    }

    /** Refuses to trash anything at or under [path] that changed, or was added, since the last sync. */
    private fun checkUnchangedSince(path: RelPath, f: File) {
        val entries = if (f.isDirectory) LocalScanner.scan(f.toPath()).map { it.copy(path = "$path/${it.path}") } else
            listOf(LocalEntry(path, false, f.lastModified(), f.length()))
        for (e in entries) {
            if (e.isDir) continue
            val rec = store.record(e.path)
            if (rec == null || rec.localMtime != e.mtime || rec.localSize != e.size)
                throw ChangedLocally("${e.path} changed on the phone since the last sync")
        }
    }

    /** Moves the records at and under [from] to [to]. Content changes at [to] are their own actions. */
    private fun rekey(from: RelPath, to: RelPath) {
        val moved = store.allRecords().filter { it.path.isAtOrUnder(from) }
        moved.forEach { store.remove(it.path) }
        moved.forEach { store.put(it.copy(path = to + it.path.removePrefix(from))) }
    }

    private fun forget(path: RelPath) = store.allRecords().filter { it.path.isAtOrUnder(path) }.forEach { store.remove(it.path) }

    private fun countDeletedFiles(plan: Plan): Int {
        val records = store.allRecords()
        return (plan.localDeletes.map { it.path to it.isDir } + plan.remoteDeletes.map { it.path to it.isDir }).sumOf { (p, isDir) ->
            if (isDir) records.count { !it.isDir && it.path.isAtOrUnder(p) } else 1
        }
    }

    private fun file(rel: RelPath) = File(localRoot, rel)

    private class ChangedLocally(message: String) : Exception(message)

    private companion object {
        const val TAKEN = "something new is at this path on the server"
        val TRASH_NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss").withZone(ZoneOffset.UTC)
    }
}
