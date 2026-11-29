package town.kind.ncsync

import android.content.Context
import android.os.Environment
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import town.kind.ncsync.data.RoomStateStore
import town.kind.ncsync.data.RunRow
import town.kind.ncsync.data.SyncDb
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

        /** Queues a sync of [pairId] now; a sync of the same pair already queued or running is kept. */
        fun syncNow(context: Context, pairId: Long, allowMassDelete: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(KEY_PAIR to pairId, KEY_ALLOW_MASS_DELETE to allowMassDelete))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync-$pairId", ExistingWorkPolicy.KEEP, req)
        }

        fun isRunning(context: Context, pairId: Long) =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("sync-$pairId")
    }
}
