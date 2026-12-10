package town.kind.ncsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.OkHttpClient
import town.kind.ncsync.data.SyncDb
import town.kind.ncsync.engine.ChangeSource
import town.kind.ncsync.engine.PushClient
import town.kind.ncsync.engine.ServerProbe
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Live mode: a foreground service that holds the server's push socket, so a
 * change on the server is synced within about 20 s (the server batches its
 * messages) instead of at the next 15-minute check. Local changes still come
 * from the content trigger, as in idle mode. Every message queues the pair's
 * one sync ([SyncWorker.syncNow]); the remote listing then walks only the
 * folders whose ETag changed. Our own uploads echo back as one empty sync.
 *
 * It runs while the "Live mode" toggle is on, and also while the app is on
 * screen ([appOpen]), so changes show up at once as you watch. The toggle
 * survives a reboot through [BootReceiver].
 *
 * "While charging" ([whileCharging]): Android won't let a charger broadcast
 * start a foreground service, so [ChargingWorker], a WorkManager job that
 * waits for the charging constraint, starts it instead. That start from the
 * background is allowed only when the user has exempted ncsync from battery
 * optimisation ([isExempt]). The running service hears the unplug itself and
 * re-arms the job.
 */
class LiveService : Service() {
    private val work = Executors.newSingleThreadExecutor()
    private var http: OkHttpClient? = null
    private var push: PushClient? = null
    // The last status shown, so a repeat start (the app opening or closing) doesn't reset it.
    @Volatile private var status = "Connecting to the server…"
    @Volatile private var connecting = false

    override fun onBind(intent: Intent?): IBinder? = null

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refresh(context) }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, unplugged, IntentFilter(Intent.ACTION_POWER_DISCONNECTED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!wanted(this)) { stopSelf(); return START_NOT_STICKY }
        // Not listening and not trying: (re)connect, which also retries after a failed server check.
        val start = push == null && !connecting
        if (start) { status = "Connecting to the server…"; connecting = true }
        // Already listening: the reason may have changed (the app closed, the charger went in).
        else if (push != null && status.startsWith("Listening")) status = listening()
        ServiceCompat.startForeground(this, NOTE_ID, note(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (start) work.execute { try { connect() } finally { connecting = false } }
        return START_STICKY
    }

    private fun connect() {
        val pair = SyncDb.get(this).dao().firstPair()
        val account = CredentialStore(this).load()
        // Nothing to listen for yet (the app was opened before setup): go quietly.
        if (pair == null || account == null) { stopSelf(); return }
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build().also { http = it }
        val ws = runCatching { ServerProbe.detect(client, account).pushWebSocket }.getOrElse {
            Log.w(TAG, "live: server check failed: ${Logs.err(it)}")
            update("Couldn't reach the server; live mode will try again when it restarts.")
            return
        }
        if (ws == null) { update("This server has no Client Push (notify_push), so changes there arrive every 15 minutes."); return }
        push = PushClient(client, account, ws, object : PushClient.Listener {
            override fun onConnected(firstTime: Boolean) {
                if (Logs.detailed) Log.d(TAG, "live: connected (first time: $firstTime)")
                update(listening())
                // Catch up on anything that changed before we were listening.
                if (firstTime) SyncWorker.syncNow(this@LiveService, pair.id, source = ChangeSource.PUSH)
            }
            override fun onChange(fileIds: List<Long>?) {
                if (Logs.detailed) Log.d(TAG, "push: ${fileIds?.size ?: "unknown"} id(s)")
                SyncWorker.syncNow(this@LiveService, pair.id, source = ChangeSource.PUSH)
            }
            override fun onDisconnected(reason: String) { Log.w(TAG, "push: disconnected: ${if (Logs.detailed) reason else "(detail hidden)"}"); update("Reconnecting to the server…") }
            override fun onRefused(message: String) { update("The server refused the push sign-in: $message") }
        }).also { it.start() }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(unplugged) }
        push?.close(); push = null
        // Closing TLS sockets writes to the network, which Android forbids on the main thread.
        http?.let { h -> Thread { h.dispatcher.executorService.shutdown(); h.connectionPool.evictAll() }.start() }
        http = null
        work.shutdownNow()
    }

    private fun listening() = when {
        isOn(this) -> "Listening for changes on the server."
        appOpen -> "Listening while ncsync is open."
        else -> "Listening while the phone charges."
    }

    private fun update(text: String) = also { status = text }.getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(text))

    private fun note(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Live mode", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ncsync live")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ncsync"
        private const val CHANNEL = "live"
        private const val NOTE_ID = 1
        private const val PREFS = "live"
        private const val CHARGING_WORK = "live-charging"

        /** Set by [MainActivity] while it's on screen. */
        @Volatile var appOpen = false

        fun isOn(context: Context) = context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("on", false)

        fun whileCharging(context: Context) = context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("charging", false)

        fun setWhileCharging(context: Context, on: Boolean) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("charging", on).commit()
            if (!on) WorkManager.getInstance(context).cancelUniqueWork(CHARGING_WORK)
            refresh(context)
        }

        /** Whether Android lets ncsync start live mode from the background (battery optimisation off). */
        fun isExempt(context: Context) =
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

        private fun plugged(context: Context): Boolean {
            val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            return b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }

        private fun wanted(context: Context) =
            appOpen || isOn(context) || (whileCharging(context) && plugged(context))

        /** Starts live mode afresh, e.g. after signing in again, so it uses the new app password. */
        fun restart(context: Context) {
            context.stopService(Intent(context, LiveService::class.java))
            refresh(context)
        }

        fun set(context: Context, on: Boolean) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("on", on).commit()
            refresh(context)
        }

        /** Starts or stops the service to match the toggle and [appOpen]. */
        fun refresh(context: Context) {
            // Not plugged in: wait for the charger. (KEEP: one waiting job is enough.)
            if (whileCharging(context) && !plugged(context)) {
                val req = OneTimeWorkRequestBuilder<ChargingWorker>()
                    .setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()
                WorkManager.getInstance(context).enqueueUniqueWork(CHARGING_WORK, ExistingWorkPolicy.KEEP, req)
            }
            val i = Intent(context, LiveService::class.java)
            if (wanted(context)) ContextCompat.startForegroundService(context, i) else context.stopService(i)
        }
    }
}

/** Runs when the phone starts charging, to start live mode if "while charging" is on. */
class ChargingWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        // Refused unless ncsync is exempt from battery optimisation; the app shows that.
        runCatching { LiveService.refresh(applicationContext) }
            .onFailure { Log.w("ncsync", "live mode couldn't start on charging: ${Logs.err(it)}") }
        return Result.success()
    }
}
