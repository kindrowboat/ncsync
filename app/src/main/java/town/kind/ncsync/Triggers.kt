package town.kind.ncsync

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import town.kind.ncsync.data.SyncDb
import town.kind.ncsync.engine.ChangeSource
import town.kind.ncsync.engine.Transfers
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Idle mode: no service runs. Two things queue a sync of the pair:
 * - [ChangeWorker], woken by a content-URI trigger on MediaStore.Files when
 *   something on shared storage changes (spike 0b: instant, even with the app
 *   killed; Obsidian's saves are reported, some in-place edits aren't).
 * - [PeriodicWorker], every 15 minutes, which is how server changes arrive
 *   while idle. A sync it starts scans the whole phone folder, so an edit the
 *   trigger missed is still found then. A sync a trigger starts reads only the
 *   folders the trigger named ([Scan]).
 * Neither syncs on its own: both go through [SyncWorker.syncNow], so one pair
 * never has two syncs at once.
 */
object Triggers {
    private val FILES: Uri = MediaStore.Files.getContentUri("external")

    /** Sets up both triggers for the pair (again, harmlessly, if they're already set). */
    fun arm(context: Context, pairId: Long) {
        armChange(context, pairId, ExistingWorkPolicy.KEEP)
        val periodic = PeriodicWorkRequestBuilder<PeriodicWorker>(15, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_PAIR to pairId))
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("periodic-$pairId", ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    fun disarm(context: Context, pairId: Long) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork("change-$pairId"); wm.cancelUniqueWork("periodic-$pairId"); wm.cancelUniqueWork("sync-$pairId")
    }

    /** A content trigger is one-shot: [ChangeWorker] re-arms it each time it runs. */
    internal fun armChange(context: Context, pairId: Long, policy: ExistingWorkPolicy) {
        val req = OneTimeWorkRequestBuilder<ChangeWorker>()
            .setInputData(workDataOf(KEY_PAIR to pairId))
            .setConstraints(Constraints.Builder()
                .addContentUriTrigger(FILES, true)
                // Obsidian autosaves every 2–3 s while typing: wait for a pause, but not forever.
                .setTriggerContentUpdateDelay(Duration.ofSeconds(5))
                .setTriggerContentMaxDelay(Duration.ofSeconds(30))
                .build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("change-$pairId", policy, req)
    }

    internal const val KEY_PAIR = "pair"
}

/** Woken by a change on shared storage: queue a sync if it's in the pair's folder, then re-arm. */
class ChangeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val pairId = inputData.getLong(Triggers.KEY_PAIR, -1)
        val pair = SyncDb.get(applicationContext).dao().pair(pairId) ?: return@withContext Result.success()
        val uris = triggeredContentUris
        // An empty list means too many changes to list: treat that as relevant.
        val paths = uris.map { pathOf(it) }
        val inPair = paths.filter { it == null || it == pair.localPath || it.startsWith(pair.localPath + "/") }
        // Our own downloads and folders fire the trigger too. A path whose file still
        // matches its sync record (mtime and size) is that echo, and so is a download's
        // part file; neither alone queues a sync. A row that's gone (null) is a delete or
        // a temporary file (our part files are renamed or deleted when a download ends),
        // so it counts only if a file we synced is now missing from disk.
        val dao = SyncDb.get(applicationContext).dao()
        val missing by lazy { anySyncedFileMissing(dao, pairId, pair.localPath) }
        val verdicts = inPair.map { p ->
            p to when {
                p == null -> missing
                Transfers.isPartFile(p.substringAfterLast('/')) -> false
                else -> !isOwnEcho(dao, pairId, pair.localPath, p)
            }
        }
        val relevant = uris.isEmpty() || verdicts.any { it.second }
        if (Logs.detailed) Log.d(TAG, "change trigger: ${uris.size} uri(s), ${inPair.size} in the pair, relevant=$relevant")
        // What Android handed over, when a URI didn't resolve to a path (the trigger test: in-place edits).
        if (Logs.detailed) uris.zip(paths).filter { it.second == null }.forEach { Log.d(TAG, "  unresolved uri: ${it.first}") }
        if (Logs.detailed) verdicts.forEach { (p, r) -> Log.d(TAG, "  ${if (r) "change" else "echo"}: ${p?.removePrefix(pair.localPath + "/") ?: "(row gone)"}") }
        if (relevant) {
            // What the run should read: the folders of the changed paths. A path that didn't resolve (a delete, the
            // old half of a rename) names nothing to read, and an empty list is too many to list: both read it all.
            val changed = verdicts.filter { it.second }.map { it.first }
            Scan.noteChanged(applicationContext, pairId,
                changed.filterNotNull().map { it.removePrefix(pair.localPath).removePrefix("/") to java.io.File(it).isDirectory },
                full = uris.isEmpty() || changed.any { it == null })
            SyncWorker.syncNow(applicationContext, pairId, source = ChangeSource.CONTENT_TRIGGER)
        }
        // Re-arm. This worker is still running, so APPEND queues the next one behind it
        // (REPLACE would cancel this one); the next one waits for the next change.
        Triggers.armChange(applicationContext, pairId, ExistingWorkPolicy.APPEND_OR_REPLACE)
        Result.success()
    }

    private fun isOwnEcho(dao: town.kind.ncsync.data.SyncDao, pairId: Long, root: String, path: String): Boolean {
        if (path == root) return false
        val rec = dao.record(pairId, path.removePrefix("$root/")) ?: return false
        val f = java.io.File(path)
        return if (rec.isDir) f.isDirectory else f.isFile && f.lastModified() == rec.localMtime && f.length() == rec.localSize
    }

    private fun anySyncedFileMissing(dao: town.kind.ncsync.data.SyncDao, pairId: Long, root: String): Boolean =
        dao.records(pairId).any { !java.io.File("$root/${it.path}").exists() }

    /** The file's path, or null if its row is gone (a delete or the old half of a rename). */
    @Suppress("DEPRECATION")
    private fun pathOf(uri: Uri): String? = runCatching {
        applicationContext.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private companion object { const val TAG = "ncsync" }
}

/** Every 15 minutes: queue a sync, which checks the server's root ETag (one request if nothing changed). */
class PeriodicWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SyncWorker.syncNow(applicationContext, inputData.getLong(Triggers.KEY_PAIR, -1))
        return Result.success()
    }
}
