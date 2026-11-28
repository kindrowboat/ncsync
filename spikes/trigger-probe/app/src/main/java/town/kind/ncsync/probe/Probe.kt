package town.kind.ncsync.probe

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Spike 0b: does a content-URI job on MediaStore.Files wake us for any file change? */

const val TAG = "NCTRIG"
private const val JOB_ID = 1

object ProbeLog {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    fun file(ctx: Context) = File(ctx.filesDir, "probe.log")
    fun log(ctx: Context, msg: String) {
        val line = "${fmt.format(Date())}  $msg"
        Log.i(TAG, line)
        file(ctx).appendText(line + "\n")
    }
}

/** Arms (or re-arms) the one-shot content trigger. */
fun armTrigger(ctx: Context, why: String) {
    val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, ChangeJob::class.java))
        .addTriggerContentUri(JobInfo.TriggerContentUri(uri, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
        .setTriggerContentUpdateDelay(500)   // wait for 0.5 s of quiet...
        .setTriggerContentMaxDelay(3000)     // ...but no more than 3 s in total
        .build()
    val r = ctx.getSystemService(JobScheduler::class.java).schedule(job)
    ProbeLog.log(ctx, "armed ($why) result=${if (r == JobScheduler.RESULT_SUCCESS) "ok" else "FAIL"}")
}

class ProbeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ProbeLog.log(this, "process start pid=${Process.myPid()}")
    }
}

class ChangeJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val uris = params.triggeredContentUris?.map { it.toString() } ?: emptyList()
        ProbeLog.log(this, "JOB FIRED: ${uris.size} uri(s), authorities=${params.triggeredContentAuthorities?.toList()}")
        uris.take(30).forEach { u -> ProbeLog.log(this, "   $u -> ${describe(u)}") }
        if (uris.isEmpty()) ProbeLog.log(this, "   (no URIs: too many changes, Android only says 'something changed')")
        armTrigger(this, "after job")
        return false
    }

    override fun onStopJob(params: JobParameters) = false

    /** Look the row up in MediaStore to see which file it is (needs all-files access). */
    private fun describe(uri: String): String = try {
        contentResolver.query(
            android.net.Uri.parse(uri),
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) "${c.getString(0)}${c.getString(1)} (mtime=${c.getLong(2)}, ${c.getLong(3)} B)"
            else "row gone (deleted or renamed)"
        } ?: "query returned null"
    } catch (e: Exception) {
        "lookup failed: ${e.javaClass.simpleName}: ${e.message}"
    }
}
