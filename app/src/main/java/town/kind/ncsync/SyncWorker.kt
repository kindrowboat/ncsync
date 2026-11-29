package town.kind.ncsync

import android.content.Context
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
import town.kind.ncsync.engine.DryRun
import town.kind.ncsync.engine.Executor
import town.kind.ncsync.engine.IgnoreRules
import town.kind.ncsync.engine.LocalScanner
import town.kind.ncsync.engine.RemoteLister
import town.kind.ncsync.engine.ServerProbe
import town.kind.ncsync.engine.SyncEngine
import town.kind.ncsync.engine.Transfers
import town.kind.ncsync.engine.WebDav
import town.kind.ncsync.engine.localSnapshot
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * One sync of one pair, run by WorkManager so it keeps its network while the
 * app is in the background. Every run, failed or not, leaves a [RunRow].
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val pairId = inputData.getLong(KEY_PAIR, -1)
        val allowMassDelete = inputData.getBoolean(KEY_ALLOW_MASS_DELETE, false)
        val dao = SyncDb.get(applicationContext).dao()
        val started = System.currentTimeMillis()
        fun log(done: Int = 0, conflicts: Int = 0, failed: Int = 0, paused: Int? = null, detail: String) =
            dao.insertRun(RunRow(pairId = pairId, startedAt = started, finishedAt = System.currentTimeMillis(),
                done = done, conflicts = conflicts, failed = failed, pausedDeletes = paused, detail = detail))

        val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        try {
            val pair = dao.pair(pairId) ?: return@withContext Result.failure()
            val account = CredentialStore(applicationContext).load()
                ?: run { log(detail = "Not signed in: sign in again, then sync."); return@withContext Result.failure() }
            if (!Environment.isExternalStorageManager()) { log(detail = "ncsync doesn't have all-files access."); return@withContext Result.failure() }
            val root = File(pair.localPath)
            if (!root.isDirectory) { log(detail = "The phone folder ${pair.localPath} doesn't exist."); return@withContext Result.failure() }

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
            // Local deletes go to the app's own storage, which is always outside the pair.
            val trash = File(applicationContext.filesDir, "trash/$pairId")
            val plan = SyncEngine(store, IgnoreRules.NONE).plan(
                localSnapshot(LocalScanner.scan(root.toPath())),
                RemoteLister(dav).snapshot(store).snapshot,
                runCatching { ChangeSource.valueOf(inputData.getString(KEY_SOURCE) ?: "") }.getOrDefault(ChangeSource.SCAN),
            )
            val report = Executor(store, transfers, root, trash).run(plan, allowMassDelete)
            val lines = buildList {
                add(DryRun.summary(plan))
                report.paused?.let { add("Paused: this run would delete ${it.files} files (the limit is ${it.limit}). Nothing was done.") }
                report.conflicts.forEach { add("Conflict: ${it.path}: ${it.reason}") }
                report.failed.forEach { (a, e) -> add("Failed: ${a.path}: $e") }
            }
            log(report.done.size, report.conflicts.size, report.failed.size, report.paused?.files, lines.joinToString("\n"))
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

    companion object {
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
         * A "run it anyway" ([allowMassDelete]) always gets its own run.
         * Blocks briefly to read WorkManager's state: call it off the main thread.
         */
        fun syncNow(context: Context, pairId: Long, allowMassDelete: Boolean = false, source: ChangeSource = ChangeSource.SCAN) {
            val wm = WorkManager.getInstance(context)
            val name = "sync-$pairId"
            val states = runCatching { wm.getWorkInfosForUniqueWork(name).get().map { it.state } }.getOrDefault(emptyList())
            if (!allowMassDelete && WorkInfo.State.ENQUEUED in states && WorkInfo.State.RUNNING !in states) return
            val policy = if (WorkInfo.State.RUNNING in states) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(KEY_PAIR to pairId, KEY_ALLOW_MASS_DELETE to allowMassDelete, KEY_SOURCE to source.name))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            wm.enqueueUniqueWork(name, policy, req)
        }

        fun isRunning(context: Context, pairId: Long) =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("sync-$pairId")
    }
}
