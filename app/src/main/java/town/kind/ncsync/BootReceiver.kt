package town.kind.ncsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings live mode back after a reboot, or after the app is updated (which
 * kills the service), if the toggle is on, and re-arms "while charging". Idle mode needs nothing here:
 * WorkManager keeps its own jobs across reboots.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!LiveService.isOn(context) && !LiveService.whileCharging(context)) return
        // Android lets BOOT_COMPLETED start a foreground service; other broadcasts may be
        // refused (ForegroundServiceStartNotAllowedException), and then the app's next
        // opening brings it back.
        runCatching { LiveService.refresh(context) }
            .onFailure { Log.w("ncsync", "live mode didn't restart after ${intent.action}: ${Logs.err(it)}") }
    }
}
