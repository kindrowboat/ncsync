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
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a run did. Nothing in [conflicts] or [failed] was changed on either side. */
data class RunReport(
    val done: List<Action>,
    /** The plan's own conflicts, plus actions that found the other side changed since the plan. */
    val conflicts: List<Action.Conflict>,
    /** Actions that hit an error; the next sync tries them again. */
    val failed: List<Pair<Action, String>>,
    /** Set when a safety check stopped the run before it started. Nothing was done. */
    val paused: RunPause? = null,
    /** What happened to each path that was changed on both sides (or was a file against a folder). */
    val resolved: List<Resolution> = emptyList(),
    /** Set when the run was told to stop partway ([Executor]'s `stopped`). What's in [done] was done and recorded; the rest wasn't tried. */
    val stopped: Boolean = false,
    /** Downloads the server cut off partway that were resumed in this run (finding (d)), with how many bytes had come. */
    val resumed: List<Pair<RelPath, Long>> = emptyList(),
)

/** How a path that both sides had touched was settled. Nothing is ever lost: see [KeptBoth]. */
sealed class Resolution {
    abstract val path: RelPath
    /** The edits didn't overlap; the merged text is now on both sides. */
    data class Merged(override val path: RelPath) : Resolution()
    /** Both sides held the same content; the path is recorded as synced. */
    data class Same(override val path: RelPath) : Resolution()
    /** Both versions kept. The [renamed] side's version is at [copyPath] (on both sides), the other keeps [path]. */
    data class KeptBoth(override val path: RelPath, val copyPath: RelPath, val renamed: Side) : Resolution()
}

/** Names for conflict copies, as Nextcloud's desktop client writes them. */
object ConflictNames {
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss")

    /**
     * `name (conflicted copy 2026-11-29 101500).ext` for the leaf [leaf]. The extension is what follows the last
     * dot, but a leaf that starts with the only dot has none (`.gitignore (conflicted copy ...)`).
     * [n] > 1 adds " n" before the closing parenthesis.
     */
    fun copyLeaf(leaf: String, mtime: Long, zone: ZoneId, n: Int = 1): String {
        val dot = leaf.lastIndexOf('.')
        val stem = if (dot <= 0) leaf else leaf.substring(0, dot)
        val ext = if (dot <= 0) "" else leaf.substring(dot)
        val stamp = STAMP.format(Instant.ofEpochMilli(mtime).atZone(zone))
        return "$stem (conflicted copy $stamp${if (n > 1) " $n" else ""})$ext"
    }
}

/**
 * When a run would delete too much. A limit that is null is off. A run pauses if it would delete more than
 * [maxFiles] files, or more than [maxShare] of the pair's synced files; the share rule only applies when at
 * least [shareFromFiles] files would be deleted, so deleting one of two files doesn't pause.
 */
data class DeleteLimits(val maxFiles: Int? = 50, val maxShare: Double? = 1.0 / 3, val shareFromFiles: Int = 10)

/** Why a run did nothing. The caller shows [message] and may offer to run again with the matching override. */
sealed class RunPause {
    abstract val message: String

    /** The run would delete [files] files of the pair's [total] synced files, past a limit in [limits]. */
    data class MassDelete(val files: Int, val total: Int, val limits: DeleteLimits, val byCount: Boolean, val byShare: Boolean) : RunPause() {
        override val message: String get() {
            val reasons = buildList {
                if (byCount) add("more than ${limits.maxFiles}")
                if (byShare) add("more than ${shareWords(limits.maxShare!!)} of the $total synced files")
            }
            return "This run would delete $files files (${reasons.joinToString(", and ")}). Nothing was done."
        }
        private fun shareWords(share: Double): String = when {
            Math.abs(share - 1.0 / 3) < 1e-9 -> "a third"
            Math.abs(share - 0.5) < 1e-9 -> "half"
            Math.abs(share - 0.25) < 1e-9 -> "a quarter"
            else -> "${Math.round(share * 100)}%"
        }
    }

    /**
     * One side of the pair is empty (or its folder is missing) although [files] files were synced, which looks
     * like an unmounted card or a wiped folder, not a real change.
     */
    data class EmptySide(val side: Side, val missing: Boolean, val files: Int = 0) : RunPause() {
        override val message: String get() {
            val where = if (side == Side.LOCAL) "phone" else "server"
            return "The $where folder is ${if (missing) "missing" else "empty"} but $files files were synced. Nothing was done."
        }
    }
}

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
 * - **The mass-delete limits** ([limits]): if the plan would delete more than the limits allow (files counted
 *   inside deleted folders too, deletes on both sides together), nothing runs unless `allowMassDelete` is set.
 *   The caller asks the user and runs again.
 * - **The empty-side guard**: if there are records and the phone's scan or the server's listing has no entries,
 *   or a root is missing, nothing runs unless `allowEmptySide` is set. It is checked first, whatever the plan
 *   holds, and it is not configurable.
 *
 * Changes on both sides ([Action.Merge], [Action.KeepBoth]):
 * - **Merge** (needs a [bases] store): the three-way text merge of the saved base, the phone's and the server's
 *   text. Only when the edits touch different lines is the merged file written, to the server first (`If-Match`),
 *   then to the phone (temp file, renamed after a last mtime and size check). Identical content is just recorded
 *   as synced. Anything else, such as no valid base, a binary or big file, or overlapping edits, keeps both.
 * - **Keep both**: the only decision is a rename (the phone's file on the phone, or, for a file on the server
 *   against a folder on the phone, the server's file on the server). Everything after it is ordinary sync, so a
 *   run cut short leaves both versions safe and the next run finishes the job. Neither version is overwritten
 *   or deleted. [RunReport.resolved] says what was done to each path.
 * - A side that changed since the plan was made is reported as an [Action.Conflict] and left alone.
 *
 * The [bases] store holds the last synced bytes of text files. It is written right after a record is, with that
 * record's fingerprint, so a base that doesn't match the record is never used.
 */
class Executor(
    private val store: StateStore,
    private val transfers: Transfers,
    private val localRoot: File,
    private val localTrash: File,
    private val limits: DeleteLimits = DeleteLimits(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** How many transfers run at once. The [store] must be safe to use from several threads. */
    private val parallelism: Int = 4,
    /** Days a local delete stays in [localTrash] before a run empties it. The app's settings choose it. */
    private val trashKeepDays: Int = 30,
    /** Bases for merging. None: nothing is merged and every double change keeps both versions. */
    private val bases: BaseStore? = null,
    /** The zone for the time in a conflict copy's name. */
    private val zone: ZoneId = ZoneId.systemDefault(),
    /**
     * Told after each action finishes, done or not: how many of the run's actions have finished, how many
     * there are, and the path of the one that just finished. Called from the transfer threads, one at a time.
     */
    private val progress: ((finished: Int, total: Int, path: RelPath) -> Unit)? = null,
    /** Told when a bulk batch of [files] new files starts: none of them is counted in [progress] until it's done. */
    private val batchStarted: ((files: Int) -> Unit)? = null,
    /**
     * Asked before each action and batch: true ends the run there, with what's done recorded. The app passes
     * its worker's "stopped": Android can stop a long job (a timeout) and start it again, and the old run's
     * transfers must not go on filling the folder the new run is planning against.
     */
    private val stopped: () -> Boolean = { false },
) {
    /** This run's [RunReport.resumed]; added to from the transfer threads. */
    private val resumed: MutableList<Pair<RelPath, Long>> = java.util.Collections.synchronizedList(mutableListOf())

    init {
        require(!localTrash.canonicalFile.toPath().startsWith(localRoot.canonicalFile.toPath())) { "the trash folder must be outside the pair root" }
    }

    /**
     * Runs [plan]. What each side looked like is taken from the plan's own
     * classification, so every check is against what the plan saw.
     */
    fun run(plan: Plan, allowMassDelete: Boolean = false, allowEmptySide: Boolean = false): RunReport {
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

        if (!allowEmptySide) emptySidePause(plan)?.let { return RunReport(emptyList(), plan.conflicts, emptyList(), it) }
        if (!allowMassDelete) massDeletePause(plan)?.let { return RunReport(emptyList(), plan.conflicts, emptyList(), it) }

        resumed.clear()
        val done = mutableListOf<Action>()
        val conflicts = plan.conflicts.toMutableList()
        val failed = mutableListOf<Pair<Action, String>>()
        val resolved = mutableListOf<Resolution>()
        val trashRun = File(localTrash, TRASH_NAME.format(Instant.ofEpochMilli(clock())))
        val total = plan.actions.count { it !is Action.Conflict }
        var finished = 0
        // Called with [done] locked.
        fun tick(n: Int, path: RelPath) { finished += n; progress?.invoke(finished, total, path) }

        // The report lists are shared by the parallel transfers. [counted]: false for a second try,
        // whose action was already counted the first time.
        // Set by the first error that means the network is gone. Every action after it would
        // fail the same way, so the run stops there and is tried again later.
        var lost: java.io.IOException? = null
        fun attempt(a: Action, onTaken: String = CHANGED, counted: Boolean = true, body: () -> Unit) {
            synchronized(done) { lost }?.let { throw it }
            if (stopped()) throw RunStopped()
            val outcome: () -> Unit = try { body(); { done += a } }
            catch (e: PreconditionFailed) { { conflicts += Action.Conflict(a.path, onTaken) } }
            catch (e: ChangedLocally) { { conflicts += Action.Conflict(a.path, e.message!!) } }
            catch (e: DavException) { if (e.status == 401) throw e; { failed += a to (e.message ?: "HTTP ${e.status}") } }
            catch (e: java.io.IOException) {
                if (e.isNetworkGone()) { synchronized(done) { if (lost == null) lost = e }; throw e }
                { failed += a to (e.message ?: e.toString()) }
            }
            synchronized(done) { outcome(); if (counted) tick(1, a.path) }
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
            for (a in actions) if (a !is Action.Conflict) attempt(a, if (a is Action.KeepBoth) TAKEN_OR_CHANGED else CHANGED) { runOne(a, local, remote, trashRun, resolved) }
        }
        try { sequential(before) } catch (e: RunStopped) {
            return RunReport(done.toList(), conflicts.toList(), failed.toList(), resolved = resolved.toList(), stopped = true, resumed = resumed.toList())
        }
        // New files: large ones are tasks of their own, small ones go in bulk
        // batches, one task each. Anything a batch leaves for plain PUT goes in a
        // second round, so no more than [parallelism] requests run at once.
        val newUploads = transfers.filterIsInstance<Action.Upload>().filter { it.ifMatch == null }
        val (inBulk, alone) = newUploads.partition { this.transfers.goesInBulk(file(it.path)) }
        val byPath = inBulk.associateBy { it.path }
        val sendAgain = mutableListOf<Pair<Action.Upload, Pair<Long, Long>>>()
        val tasks: List<() -> Unit> = transfers.filter { it !in newUploads }.map { a ->
            { attempt(a) { if (a is Action.Upload) upload(a) else runOne(a, local, remote, trashRun, resolved) } }
        } + alone.map { a -> { attempt(a, TAKEN) { uploadAlone(a) } } } +
            this.transfers.bulkBatches(inBulk.map { it.path to file(it.path) }).map { batch ->
                {
                    if (stopped()) throw RunStopped()
                    val actions = batch.map { byPath.getValue(it.first) }
                    if (actions.size > 1) synchronized(done) { batchStarted?.invoke(actions.size) }
                    uploadBatch(actions, done, conflicts, failed, sendAgain)
                    if (actions.isNotEmpty()) synchronized(done) { tick(actions.size, actions.last().path) }
                }
            }
        try {
            inParallel(tasks)
            inParallel(sendAgain.map { (a, stat) -> {
                attempt(a, TAKEN, counted = false) { putUploaded(a.path, this.transfers.sendAgain(a.path, file(a.path)), stat.first, stat.second, null) }
            } })
            sequential(after)
        } catch (e: RunStopped) {
            // The transfers already under way finished (they block), and each recorded itself.
            return synchronized(done) { RunReport(done.toList(), conflicts.toList(), failed.toList(), resolved = resolved.toList(), stopped = true, resumed = resumed.toList()) }
        }
        // A trash that can't be emptied shouldn't fail the sync; the next run tries again.
        runCatching { emptyTrash(trashKeepDays) }
        return RunReport(done, conflicts, failed, resolved = resolved.toList(), resumed = resumed.toList())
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

    private fun runOne(a: Action, local: Map<RelPath, LocalEntry>, remote: Map<RelPath, RemoteEntry>, trashRun: File, resolved: MutableList<Resolution>) {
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
                downloadTo(a.path, r?.etag, r?.fileId)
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
                if (l != null && r != null) { val rec = Records.of(l, r); store.put(rec); adoptBase(rec, l, r) }
            }
            is Action.Forget -> { store.remove(a.path); dropBase(a.path) }
            is Action.Merge -> merge(a, resolved)
            is Action.KeepBoth -> keepBoth(a, resolved)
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
        val rec = FileRecord(path, false, if (res.fileId >= 0) res.fileId else knownId ?: -1, res.etag, mtime, size, remoteMtime = mtime / 1000 * 1000)
        store.put(rec)
        saveBase(rec)
    }

    /** Downloads [path] and records it. */
    private fun downloadTo(path: RelPath, expectedEtag: String?, knownId: Long?) {
        val target = file(path)
        val res = transfers.download(path, target, expectedEtag)
        res.resumedAt?.let { resumed += path to it }
        val rec = FileRecord(path, false, if (res.fileId >= 0) res.fileId else knownId ?: -1, res.etag,
            target.lastModified(), target.length(), remoteMtime = target.lastModified(), hash = res.sha256)
        store.put(rec)
        saveBase(rec)
    }

    // ---- bases ----

    /**
     * Saves the phone file's bytes as [rec]'s base, if it's a mergeable text file that still looks as the record says
     * (mtime and size, before and after reading). Otherwise drops any old base. Never fails the sync.
     */
    private fun saveBase(rec: FileRecord) {
        val b = bases ?: return
        try {
            val f = file(rec.path)
            fun same() = f.isFile && f.lastModified() == rec.localMtime && f.length() == rec.localSize
            if (rec.isDir || !same() || rec.localSize > TextMerge.MAX_BYTES) { b.remove(rec.path); return }
            val bytes = f.readBytes()
            if (!same() || bytes.size.toLong() != rec.localSize || !TextMerge.isMergeable(rec.path, bytes)) b.remove(rec.path)
            else b.put(rec, bytes)
        } catch (e: Exception) { dropBase(rec.path) }
    }

    /** A base straight from bytes already in hand, for the same record. */
    private fun saveBase(rec: FileRecord, bytes: ByteArray) {
        val b = bases ?: return
        try {
            if (TextMerge.isMergeable(rec.path, bytes)) b.put(rec, bytes) else b.remove(rec.path)
        } catch (e: Exception) { dropBase(rec.path) }
    }

    private fun dropBase(path: RelPath) { bases?.let { runCatching { it.remove(path) } } }

    /**
     * Adopt trusts size and mtime, which isn't proof the bytes agree, so the base is saved only after the server's
     * bytes are read and found equal to the phone's.
     */
    private fun adoptBase(rec: FileRecord, l: LocalEntry, r: RemoteEntry) {
        if (bases == null) return
        try {
            if (rec.isDir || l.size > TextMerge.MAX_BYTES || r.size > TextMerge.MAX_BYTES) { dropBase(rec.path); return }
            val f = file(rec.path)
            val bytes = f.readBytes()
            if (f.lastModified() != l.mtime || bytes.size.toLong() != l.size || !TextMerge.isMergeable(rec.path, bytes)) { dropBase(rec.path); return }
            val remoteBytes = transfers.getBytes(rec.path, TextMerge.MAX_BYTES)
            if (remoteBytes != null && remoteBytes.etag == r.etag && remoteBytes.bytes.contentEquals(bytes)) saveBase(rec, bytes)
            else dropBase(rec.path)
        } catch (e: Exception) { dropBase(rec.path) }
    }

    // ---- merge and keep both ----

    private fun mergeable(path: RelPath, bytes: ByteArray) = TextMerge.isMergeable(path, bytes)

    /** The phone file's bytes, which must still be the version the plan saw ([expected] mtime, size) before and after reading. */
    private fun readStable(path: RelPath, expected: Pair<Long, Long>): ByteArray {
        expectLocal(path, expected)
        val bytes = file(path).readBytes()
        expectLocal(path, expected)
        return bytes
    }

    private fun merge(a: Action.Merge, resolved: MutableList<Resolution>) {
        val path = a.path
        val keepBoth = Action.KeepBoth(path, Side.LOCAL, "changed on both sides", a.local, a.remote)
        if (a.local.size > TextMerge.MAX_BYTES || a.remote.size > TextMerge.MAX_BYTES) return keepBoth(keepBoth, resolved)
        val stat = a.local.mtime to a.local.size
        val localBytes = readStable(path, stat)
        val rb = transfers.getBytes(path, TextMerge.MAX_BYTES) ?: return keepBoth(keepBoth, resolved)
        if (rb.etag != a.remote.etag) throw PreconditionFailed(path)
        val fileId = if (rb.fileId >= 0) rb.fileId else a.remote.fileId

        fun synced(): Resolution {
            val rec = FileRecord(path, false, fileId, rb.etag, a.local.mtime, a.local.size, remoteMtime = a.remote.mtime,
                hash = Hashes.sha256(localBytes))
            store.put(rec); saveBase(rec, localBytes)
            return Resolution.Same(path)
        }
        if (localBytes.contentEquals(rb.bytes)) { resolved += synced(); return }

        val base = bases?.get(a.record)
        if (base == null || !mergeable(path, base) || !mergeable(path, localBytes) || !mergeable(path, rb.bytes)) return keepBoth(keepBoth, resolved)
        when (val m = TextMerge.merge(String(base, Charsets.UTF_8), String(localBytes, Charsets.UTF_8), String(rb.bytes, Charsets.UTF_8))) {
            is MergeResult.Conflict -> keepBoth(keepBoth, resolved)
            is MergeResult.Same -> resolved += synced()
            is MergeResult.Merged -> {
                val merged = m.text.toByteArray(Charsets.UTF_8)
                if (merged.size > TextMerge.MAX_BYTES) return keepBoth(keepBoth, resolved)
                val target = file(path)
                val tmp = File(target.parentFile, ".${target.name}.merge.ncsync-part")
                try {
                    tmp.writeBytes(merged)
                    // Server first, only if it is still what we read; then the phone, only if it still is.
                    val res = transfers.upload(path, tmp, a.remote.etag, a.remote.fileId)
                    expectLocal(path, stat)
                    replaceKeepingDate(tmp, target)
                    val rec = FileRecord(path, false, if (res.fileId >= 0) res.fileId else fileId, res.etag,
                        target.lastModified(), target.length(), remoteMtime = target.lastModified() / 1000 * 1000,
                        hash = Hashes.sha256(merged))
                    store.put(rec); saveBase(rec, merged)
                    resolved += Resolution.Merged(path)
                } finally { tmp.delete() }
            }
        }
    }

    private fun keepBoth(a: Action.KeepBoth, resolved: MutableList<Resolution>) {
        val path = a.path
        val firstError = arrayOfNulls<Exception>(1)
        // After the rename every step is plain sync; one failing doesn't stop the others, and the next run finishes it.
        fun step(body: () -> Unit) { try { body() } catch (e: Exception) { if (firstError[0] == null) firstError[0] = e } }
        when {
            !a.local.isDir && !a.remote.isDir -> {
                expectLocal(path, a.local.mtime to a.local.size)
                val copy = freeCopyPath(path, a.local.mtime)
                // The record stays: with the file gone from the phone and changed on the server, the next run downloads it.
                renameLocal(path, copy)
                resolved += Resolution.KeptBoth(path, copy, Side.LOCAL)
                step { uploadCopy(copy) }
                step { expectLocal(path, null); downloadTo(path, a.remote.etag, a.remote.fileId) }
            }
            a.rename == Side.LOCAL -> {
                // A file on the phone, a folder on the server: the folder keeps the name.
                expectLocal(path, a.local.mtime to a.local.size)
                val copy = freeCopyPath(path, a.local.mtime)
                // A record of the old file would read as a type conflict again.
                store.remove(path); dropBase(path)
                renameLocal(path, copy)
                resolved += Resolution.KeptBoth(path, copy, Side.LOCAL)
                step { file(path).mkdirs(); store.put(FileRecord(path, true, a.remote.fileId, a.remote.etag, 0, 0)) }
                step { uploadCopy(copy) }
            }
            else -> {
                // A file on the server, a folder on the phone: the server's file moves to the copy name.
                val copy = freeCopyPath(path, a.remote.mtime.takeIf { it > 0 } ?: clock())
                store.remove(path); dropBase(path)
                transfers.moveRemote(path, copy, false, a.remote.etag)
                resolved += Resolution.KeptBoth(path, copy, Side.REMOTE)
                step { val id = transfers.mkdir(path); store.put(FileRecord(path, true, id, "", 0, 0)) }
                step { expectLocal(copy, null); downloadTo(copy, null, a.remote.fileId) }
            }
        }
        firstError[0]?.let { throw it }
    }

    private fun renameLocal(from: RelPath, to: RelPath) {
        val dest = file(to)
        dest.parentFile.mkdirs()
        // No REPLACE_EXISTING: it throws if something is there now.
        Files.move(file(from).toPath(), dest.toPath())
    }

    private fun uploadCopy(copy: RelPath) {
        val f = file(copy)
        val (mtime, size) = statFile(copy, f)
        putUploaded(copy, transfers.upload(copy, f, null), mtime, size, null)
    }

    /** `name (conflicted copy ...)` beside [path], with " 2", " 3"… until nothing is at that name on either side. */
    private fun freeCopyPath(path: RelPath, mtime: Long): RelPath {
        val dir = path.parent()?.let { "$it/" } ?: ""
        var n = 1
        while (true) {
            val candidate = dir + ConflictNames.copyLeaf(path.name(), mtime, zone, n)
            val taken = Files.exists(file(candidate).toPath(), LinkOption.NOFOLLOW_LINKS) ||
                store.record(candidate) != null || transfers.existsRemote(candidate)
            if (!taken) return candidate
            n++
        }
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
        moved.forEach { old ->
            val new = old.copy(path = to + old.path.removePrefix(from))
            store.put(new)
            if (!old.isDir) bases?.let { runCatching { it.move(old.path, new.path, old, new) } }
        }
    }

    private fun forget(path: RelPath) {
        store.allRecords().filter { it.path.isAtOrUnder(path) }.forEach { store.remove(it.path); dropBase(it.path) }
        dropBase(path)
    }

    /** The empty-side guard: the one place that decides it. Needs records, so a first sync never pauses. */
    private fun emptySidePause(plan: Plan): RunPause.EmptySide? {
        val records = store.allRecords()
        if (records.isEmpty()) return null
        val files = records.count { !it.isDir }
        val s = plan.scan
        val localMissing = s.localRootMissing || !localRoot.isDirectory
        return when {
            localMissing -> RunPause.EmptySide(Side.LOCAL, missing = true, files = files)
            s.localEntries == 0 -> RunPause.EmptySide(Side.LOCAL, missing = false, files = files)
            s.remoteRootMissing -> RunPause.EmptySide(Side.REMOTE, missing = true, files = files)
            s.remoteEntries == 0 -> RunPause.EmptySide(Side.REMOTE, missing = false, files = files)
            else -> null
        }
    }

    private fun massDeletePause(plan: Plan): RunPause.MassDelete? {
        // Nothing to delete, nothing to pause for: skip reading every record.
        if (plan.localDeletes.isEmpty() && plan.remoteDeletes.isEmpty()) return null
        val records = store.allRecords()
        val total = records.count { !it.isDir }
        val files = (plan.localDeletes.map { it.path to it.isDir } + plan.remoteDeletes.map { it.path to it.isDir }).sumOf { (p, isDir) ->
            if (isDir) records.count { !it.isDir && it.path.isAtOrUnder(p) } else 1
        }
        val byCount = limits.maxFiles != null && files > limits.maxFiles
        val byShare = limits.maxShare != null && files >= limits.shareFromFiles && total > 0 && files.toDouble() / total > limits.maxShare
        return if (byCount || byShare) RunPause.MassDelete(files, total, limits, byCount, byShare) else null
    }

    private fun file(rel: RelPath) = File(localRoot, rel)

    private class ChangedLocally(message: String) : Exception(message)

    private companion object {
        const val TAKEN_OR_CHANGED = "changed on the server since the plan was made, or something is already at a copy's name"
        const val CHANGED = "changed on the server since the plan was made"
        const val TAKEN = "something new is at this path on the server"
        val TRASH_NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss").withZone(ZoneOffset.UTC)
    }
}

/** Thrown inside a run when its `stopped` says so; [Executor.run] turns it into a report with `stopped`. */
private class RunStopped : RuntimeException("the run was stopped")

/**
 * Whether this error means the network itself is gone (no name lookup, no route,
 * nothing listening) rather than one file failing. Seen on the phone when it
 * dozed during a run: every later file failed with UnknownHostException.
 */
internal fun Throwable.isNetworkGone(): Boolean =
    generateSequence(this) { it.cause }.take(5).any {
        it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException
    }
