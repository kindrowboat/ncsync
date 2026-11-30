package town.kind.ncsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import android.os.Environment
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import town.kind.ncsync.data.RoomStateStore
import town.kind.ncsync.data.RunRow
import town.kind.ncsync.data.SyncDb
import town.kind.ncsync.engine.ChangeSource
import town.kind.ncsync.engine.DeleteLimits
import town.kind.ncsync.engine.DryRun
import town.kind.ncsync.engine.FileBaseStore
import town.kind.ncsync.engine.Resolution
import town.kind.ncsync.engine.Executor
import town.kind.ncsync.engine.IgnoreRules
import town.kind.ncsync.engine.LocalScanner
import town.kind.ncsync.engine.RemoteLister
import town.kind.ncsync.engine.RunPause
import town.kind.ncsync.engine.ServerProbe
import town.kind.ncsync.engine.Side
import town.kind.ncsync.engine.SyncEngine
import town.kind.ncsync.engine.Transfers
import town.kind.ncsync.engine.WebDav
import town.kind.ncsync.engine.localSnapshot
import java.io.File
import kotlin.io.OnErrorAction
import java.util.concurrent.TimeUnit

/**
 * One sync of one pair, run by WorkManager so it keeps its network while the
 * app is in the background. Every run, failed or not, leaves a [RunRow].
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val pairId = inputData.getLong(KEY_PAIR, -1)
        val allowMassDelete = inputData.getBoolean(KEY_ALLOW_MASS_DELETE, false)
        val allowEmptySide = inputData.getBoolean(KEY_ALLOW_EMPTY_SIDE, false)
        val dao = SyncDb.get(applicationContext).dao()
        val started = System.currentTimeMillis()
        fun log(done: Int = 0, conflicts: Int = 0, failed: Int = 0, paused: RunPause? = null, detail: String) =
            dao.insertRun(RunRow(pairId = pairId, startedAt = started, finishedAt = System.currentTimeMillis(),
                done = done, conflicts = conflicts, failed = failed, pausedDeletes = (paused as? RunPause.MassDelete)?.files,
                pauseKind = when (paused) { is RunPause.MassDelete -> "mass"; is RunPause.EmptySide -> "empty"; null -> null },
                pauseMessage = paused?.message, detail = detail))

        var lastShown = 0L
        var lastDone = 0; var lastTotal = 0
        /** Shows [step] in the app while this run works; per-file updates come at most four times a second. */
        fun show(step: String, finished: Int = 0, total: Int = 0, always: Boolean = true) {
            val now = System.currentTimeMillis()
            if (!always && now - lastShown < 250 && finished < total) return
            lastShown = now
            setProgressAsync(workDataOf(PROGRESS_STEP to step, PROGRESS_DONE to finished, PROGRESS_TOTAL to total))
        }

        val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        try {
            val pair = dao.pair(pairId) ?: return@withContext Result.failure()
            val account = CredentialStore(applicationContext).load()
                ?: run { log(detail = "Not signed in: sign in again, then sync."); return@withContext Result.failure() }
            if (!Environment.isExternalStorageManager()) { log(detail = "ncsync doesn't have all-files access."); return@withContext Result.failure() }
            val root = File(pair.localPath)
            if (!root.isDirectory) {
                val msg = "The phone folder ${pair.localPath} doesn't exist."
                log(detail = msg)
                // Not a pause: there's nothing to "run anyway" until the folder is back (an unmounted card, say).
                notifyStopped(pairId, "missing", "Sync stopped: the phone folder is missing", "$msg Nothing was done. Put it back, or change the pair in ncsync.")
                return@withContext Result.failure()
            }

            show("Checking the server")
            val info = ServerProbe.detect(http, account)
            val dav = WebDav(http, account, info.userId, pair.remotePath)
            if (dav.stat() == null) {
                // Make the pair's server folder if only the last part is missing.
                val parent = pair.remotePath.substringBeforeLast('/', "")
                val name = pair.remotePath.substringAfterLast('/')
                val parentDav = WebDav(http, account, info.userId, parent)
                if (parentDav.stat() == null) { log(detail = "The server folder ${pair.remotePath} doesn't exist, nor its parent."); return@withContext Result.failure() }
                Transfers(parentDav, false).mkdir(name)
            }

            val store = RoomStateStore(dao, pairId)
            val transfers = Transfers(dav, info.chunkingV2, bulkUpload = info.bulkUpload)
            val trash = trashFolder(root, pairId)
            show("Looking through the phone folder")
            val localSnap = localSnapshot(LocalScanner.scan(root.toPath()))
            show("Listing the server folder")
            val remoteSnap = RemoteLister(dav).snapshot(store).snapshot
            show("Working out what changed")
            val plan = SyncEngine(store, IgnoreRules.NONE).plan(
                localSnap,
                remoteSnap,
                runCatching { ChangeSource.valueOf(inputData.getString(KEY_SOURCE) ?: "") }.getOrDefault(ChangeSource.SCAN),
            )
            val limits = DeleteLimits(
                maxFiles = if (pair.limitFilesOn) pair.limitFiles else null,
                maxShare = if (pair.limitShareOn) (if (pair.limitSharePct == 33) 1.0 / 3 else pair.limitSharePct / 100.0) else null,
            )
            val report = Executor(store, transfers, root, trash, limits, trashKeepDays = pair.trashKeepDays, bases = FileBaseStore(baseDir(applicationContext, pairId)),
                progress = { finished, total, path -> lastDone = finished; lastTotal = total
                    show("Syncing $finished of $total: ${path.substringAfterLast('/')}", finished, total, always = false) },
                // A batch is one request: until it's back, say so rather than seem stuck.
                batchStarted = { n -> show("Sending $n files together", lastDone, lastTotal.takeIf { it > 0 } ?: plan.actions.count { it !is town.kind.ncsync.engine.Action.Conflict }) })
                .run(plan, allowMassDelete, allowEmptySide)
            val lines = buildList {
                add(DryRun.summary(plan, report.resolved))
                report.paused?.let { add("Paused: ${it.message}") }
                report.resolved.forEach { r ->
                    add(when (r) {
                        is Resolution.Merged -> "merged ${r.path}"
                        is Resolution.Same -> "same on both sides: ${r.path}"
                        is Resolution.KeptBoth -> "kept both: ${r.path} → ${r.copyPath}"
                    })
                }
                report.conflicts.forEach { add("Conflict: ${it.path}: ${it.reason}") }
                report.failed.forEach { (a, e) -> add("Failed: ${a.path}: $e") }
            }
            log(report.done.size, report.conflicts.size, report.failed.size, report.paused, lines.joinToString("\n"))
            notifyConflicts(report.resolved.filterIsInstance<Resolution.KeptBoth>())
            notifyPause(pairId, report.paused)
            Result.success()
        } catch (e: java.io.IOException) {
            // Seen on the phone: a job runs while Android still blocks the app's network
            // (UnknownHostException). Nothing was done, so WorkManager tries again with backoff.
            Log.w(TAG, "sync couldn't reach the server, will retry: $e")
            log(detail = "Couldn't reach the server (${e.javaClass.simpleName}); trying again shortly.")
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: $e")
            log(detail = "Stopped: ${e.javaClass.simpleName}: ${e.message}")
            Result.failure()
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    /**
     * "ncsync trash" at the root of shared storage, outside the pair, so it shows in a file manager. If the pair
     * is that root or holds the folder, the executor couldn't keep the trash outside it: use the old private
     * folder instead. The first time the shared one is used, the private one's run folders are moved into it.
     */
    private fun trashFolder(root: File, pairId: Long): File {
        val private = File(applicationContext.filesDir, "trash/$pairId")
        val shared = File(Environment.getExternalStorageDirectory(), TRASH_DIR)
        val inside = shared.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())
        if (inside) {
            Log.w(TAG, "using the private trash: the pair folder ${root.path} is or holds ${shared.path}")
            return private
        }
        if (private.isDirectory && private.list().orEmpty().isNotEmpty()) {
            runCatching { moveTrash(private, shared) }.onFailure { Log.w(TAG, "couldn't move the old trash to ${shared.path}: $it") }
        }
        return shared
    }

    /** Copies each run folder, deleting a source only once every file in it is in [to] with the same size. */
    private fun moveTrash(from: File, to: File) {
        to.mkdirs()
        for (run in from.listFiles().orEmpty()) {
            val dest = File(to, run.name)
            try {
                if (run.isDirectory) {
                    // Never overwrites: a name already in the shared trash keeps its file.
                    run.copyRecursively(dest, overwrite = false) { _, _ -> OnErrorAction.SKIP }
                    val complete = run.walkTopDown().filter { it.isFile }.all { f ->
                        val d = File(dest, f.relativeTo(run).path); sameBytes(f, d)
                    }
                    if (complete) run.deleteRecursively() else Log.w(TAG, "old trash folder ${run.name} didn't copy fully; left in place")
                } else if (!dest.exists()) {
                    run.copyTo(dest)
                    if (sameBytes(run, dest)) run.delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "couldn't move old trash ${run.name}: $e")
            }
        }
    }

    /** Whether [b] is a file holding exactly [a]'s bytes: a same-named, same-sized file already there isn't proof. */
    private fun sameBytes(a: File, b: File): Boolean {
        if (!b.isFile || a.length() != b.length()) return false
        a.inputStream().buffered().use { x ->
            b.inputStream().buffered().use { y ->
                while (true) {
                    val c = x.read()
                    if (c != y.read()) return false
                    if (c < 0) return true
                }
            }
        }
    }

    private fun notifyConflicts(kept: List<Resolution.KeptBoth>) {
        if (kept.isEmpty()) return
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CONFLICT_CHANNEL, "Conflicts", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val names = kept.take(3).joinToString("\n") { it.copyPath.substringAfterLast('/') } + if (kept.size > 3) "\n…and ${kept.size - 3} more" else ""
        val title = if (kept.size == 1) "1 conflict: both versions kept" else "${kept.size} conflicts: both versions kept"
        // Without the notification permission (Android 13+) this is dropped; the sync log still lists it.
        nm.notify(CONFLICT_NOTE_ID, NotificationCompat.Builder(applicationContext, CONFLICT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title).setContentText(names.substringBefore('\n')).setStyle(NotificationCompat.BigTextStyle().bigText(names))
            .setContentIntent(open).setAutoCancel(true).build())
    }

    /**
     * Tells the user a run paused, once per pause: later runs that pause the same way stay quiet, and a run
     * that isn't paused clears the notification and the memory of it. Tapping it opens the app, where
     * "Run it anyway" is. One notification per pair, updated in place.
     */
    /** Tells the user a run paused (see [notifyStopped]); a run that isn't paused clears it. */
    private fun notifyPause(pairId: Long, paused: RunPause?) {
        if (paused == null) { clearStopped(pairId); return }
        val (kind, title) = when (paused) {
            is RunPause.MassDelete -> "mass" to "Sync paused: it would delete many files"
            is RunPause.EmptySide -> "empty" to "Sync paused: the ${if (paused.side == Side.LOCAL) "phone" else "server"} folder is ${if (paused.missing) "missing" else "empty"}"
        }
        notifyStopped(pairId, kind, title, paused.message + " Open ncsync to check, or to run it anyway.")
    }

    /**
     * Tells the user a background run stopped for [kind] of reason, once: later runs that stop the same way stay
     * quiet, until a run that isn't stopped clears the notification and the memory of it ([clearStopped]).
     * Tapping it opens the app. One notification per pair, updated in place.
     */
    private fun notifyStopped(pairId: Long, kind: String, title: String, text: String) {
        val prefs = applicationContext.getSharedPreferences(PAUSE_PREFS, Context.MODE_PRIVATE)
        val key = "pair-$pairId"
        if (prefs.getString(key, null) == kind) return
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(PAUSE_CHANNEL, "Paused syncs", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        // Without the notification permission (Android 13+) this is dropped; the app still shows it.
        nm.notify(PAUSE_NOTE_BASE + pairId.toInt(), NotificationCompat.Builder(applicationContext, PAUSE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(title).setContentText(text.substringBefore(". ") + ".").setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).build())
        prefs.edit().putString(key, kind).apply()
    }

    private fun clearStopped(pairId: Long) {
        val prefs = applicationContext.getSharedPreferences(PAUSE_PREFS, Context.MODE_PRIVATE)
        val key = "pair-$pairId"
        if (!prefs.contains(key)) return
        applicationContext.getSystemService(NotificationManager::class.java).cancel(PAUSE_NOTE_BASE + pairId.toInt())
        prefs.edit().remove(key).apply()
    }

    companion object {
        private const val PAUSE_CHANNEL = "paused"
        private const val PAUSE_PREFS = "pause_notes"
        private const val PAUSE_NOTE_BASE = 1000
        private const val TRASH_DIR = "ncsync trash"
        private const val CONFLICT_CHANNEL = "conflicts"
        private const val CONFLICT_NOTE_ID = 2
        private const val KEY_ALLOW_EMPTY_SIDE = "allowEmptySide"

        /** A running sync's progress, read by the app from its WorkInfo: a step to show, and files finished of total (0 of 0 before the transfers). */
        const val PROGRESS_STEP = "step"
        const val PROGRESS_DONE = "done"
        const val PROGRESS_TOTAL = "total"

        /** Where a pair's base copies for merging live: private, and kept out of backups. */
        fun baseDir(context: Context, pairId: Long) = File(context.noBackupFilesDir, "bases/$pairId")

        private const val TAG = "ncsync"
        private const val KEY_PAIR = "pair"
        private const val KEY_ALLOW_MASS_DELETE = "allowMassDelete"
        private const val KEY_SOURCE = "source"

        /**
         * Queues a sync of [pairId]. One pair never has two syncs at once:
         * - one already waiting will see this change too, so nothing is added;
         * - one already running may have scanned before this change, so a new
         *   one is queued to run after it;
         * - otherwise a new one starts.
         * A "run it anyway" ([allowMassDelete] or [allowEmptySide]) always gets its own run.
         * Blocks briefly to read WorkManager's state: call it off the main thread.
         */
        fun syncNow(context: Context, pairId: Long, allowMassDelete: Boolean = false, allowEmptySide: Boolean = false, source: ChangeSource = ChangeSource.SCAN) {
            val wm = WorkManager.getInstance(context)
            val name = "sync-$pairId"
            val states = runCatching { wm.getWorkInfosForUniqueWork(name).get().map { it.state } }.getOrDefault(emptyList())
            if (!allowMassDelete && !allowEmptySide && WorkInfo.State.ENQUEUED in states && WorkInfo.State.RUNNING !in states) return
            val policy = if (WorkInfo.State.RUNNING in states) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(KEY_PAIR to pairId, KEY_ALLOW_MASS_DELETE to allowMassDelete, KEY_ALLOW_EMPTY_SIDE to allowEmptySide, KEY_SOURCE to source.name))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            wm.enqueueUniqueWork(name, policy, req)
        }

        fun isRunning(context: Context, pairId: Long) =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("sync-$pairId")
    }
}
