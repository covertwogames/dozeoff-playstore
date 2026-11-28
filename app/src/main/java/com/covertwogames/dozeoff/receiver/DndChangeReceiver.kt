package com.covertwogames.dozeoff.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.TestLog

/**
 * Listens for DND state changes in real time.
 *
 * When DND turns on, immediately reschedules. That puts a plain wake-up in
 * place and then cancels any pending alarm clock, so the clock cannot fire
 * during DND. An alarm clock firing while DND is active causes Android to
 * switch DND off, which reads to the user as their Bedtime Mode mysteriously
 * turning itself off.
 *
 * When DND ends, reschedules so the selected mode resumes at once.
 */
class DndChangeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "DndChangeReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) return

        val prefsManager = PrefsManager(context)

        // Act for any active mode. Both Max and Balanced register alarm clocks
        // that need cancelling before they can fire during DND.
        if (prefsManager.protectionLevel == PrefsManager.LEVEL_OFF) return
        if (!prefsManager.respectDnd) return
        if (!prefsManager.isEnabled) return

        val dndActive = HeartbeatReceiver.isDndActive(context)

        Log.d(TAG, "DND state changed. Active: $dndActive")
        TestLog.log(context, "DND ${if (dndActive) "ON" else "off"}")

        // Sets the alarm that is wanted now, then clears the other kinds.
        HeartbeatReceiver.scheduleNextPulse(context)
    }
}
