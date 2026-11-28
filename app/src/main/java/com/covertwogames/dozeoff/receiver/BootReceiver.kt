package com.covertwogames.dozeoff.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.covertwogames.dozeoff.service.DozeOffService
import com.covertwogames.dozeoff.util.OutcomeChecker
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.TestLog

/**
 * Restarts protection after a reboot or an app update.
 *
 * Only the normal boot broadcast is handled, which Android sends after the
 * user first unlocks the phone. DozeOff's settings live in storage that stays
 * locked until then, so it cannot run before the first unlock, and the apps it
 * protects mostly can't either.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        Log.d(TAG, "Received $action, checking if DozeOff should restart")
        TestLog.log(context, "BOOT receiver ran for $action")


        val prefsManager = PrefsManager(context)
        if (prefsManager.protectionLevel == PrefsManager.LEVEL_OFF) {
            Log.d(TAG, "Protection is off, not starting service")
            // The restart signal arrived, and there was nothing to start.
            recordRestartHandled(context, action)
            return
        }

        Log.d(TAG, "Starting DozeOff service")
        val serviceIntent = Intent(context, DozeOffService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            // Only now has DozeOff come back by itself.
            recordRestartHandled(context, action)
        } catch (e: Exception) {
            // If the system refuses the background start for any reason,
            // fail quietly rather than crashing. The user will see the
            // "Background service: Stopped" warning on the dashboard.
            Log.e(TAG, "Could not start service: ${e.message}")
            TestLog.log(context, "BOOT service start REFUSED (${e.javaClass.simpleName})")
        }
    }

    /**
     * Notes that DozeOff came back by itself after the phone restarted. This
     * is what the "starts by itself after a restart" check on the Phone setup
     * screen is proven by. An app update is not a restart.
     */
    private fun recordRestartHandled(context: Context, action: String?) {
        if (action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            OutcomeChecker.onBootHandled(context)
        } catch (e: Exception) {
            Log.e(TAG, "Could not record the restart: ${e.message}")
        }
    }
}
