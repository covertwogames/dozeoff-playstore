package com.covertwogames.dozeoff.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import androidx.core.app.NotificationCompat
import com.covertwogames.dozeoff.MainActivity
import com.covertwogames.dozeoff.R
import com.covertwogames.dozeoff.receiver.DndChangeReceiver
import com.covertwogames.dozeoff.receiver.HeartbeatReceiver
import com.covertwogames.dozeoff.util.OutcomeChecker
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.TestLog
import java.util.Date

class DozeOffService : Service() {

    companion object {
        private const val TAG = "DozeOffService"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "dozeoff_service_channel"

        // How late a wake-up may be before the natural-exit recovery steps in.
        private const val RECOVERY_GRACE_MINUTES = 5

        // Max's backstop for phones that enter deep Doze despite the standing
        // clock. After Android ends deep Doze it pauses for about 30 seconds
        // before it may go back in, and some phones do go straight back in.
        // These two limits mean the backstop can never turn that into a loop:
        // no more than one brief clock every 30 seconds, and no more than
        // three per pulse interval. Past either, the phone stays in deep Doze
        // until the next standing clock, which is exactly what happens today.
        private const val MAX_BACKSTOP_COOLDOWN_MS = 30_000L
        private const val MAX_BACKSTOP_PER_INTERVAL = 3

        /**
         * The status notification. Its text is a clock time, so it stays
         * correct without being refreshed every minute.
         */
        fun buildNotification(context: Context): Notification {
            val prefsManager = PrefsManager(context)
            val lastPulse = prefsManager.lastPulseTime
            val level = prefsManager.protectionLevel

            val titleText = when {
                HeartbeatReceiver.isPausedForDnd(context) -> "DozeOff: Paused for Do Not Disturb"
                level == PrefsManager.LEVEL_MAX -> "DozeOff: Max Protection"
                else -> "DozeOff: Balanced Protection"
            }

            val statusText = if (lastPulse > 0) {
                "Last pulse: ${DateFormat.getTimeFormat(context).format(Date(lastPulse))}"
            } else {
                "Starting up..."
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context, 0, tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(titleText)
                .setContentText(statusText)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }

        /**
         * Updates the status notification, but only if it is still on screen.
         * On Android 14 and later the user can swipe it away, and posting it
         * again would bring it straight back. Called whenever a pulse lands or
         * the state changes.
         */
        fun refreshNotificationIfShowing(context: Context) {
            try {
                val notificationManager =
                    context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val showing = notificationManager.activeNotifications.any {
                    it.id == NOTIFICATION_ID
                }
                if (!showing) return
                notificationManager.notify(NOTIFICATION_ID, buildNotification(context))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update notification: ${e.message}")
            }
        }
    }

    private var dndReceiver: DndChangeReceiver? = null
    private var idleReceiver: BroadcastReceiver? = null
    private var powerReceiver: BroadcastReceiver? = null

    // Main thread only: written and read by the idle receiver. All on the
    // elapsed-realtime clock.
    private var lastRecoveryRearmAt = 0L
    private var lastBackstopAt = 0L

    // Max's backstop count for the current pulse interval, and which interval
    // that is (the time of the pulse that started it).
    private var backstopIntervalPulse = 0L
    private var backstopsThisInterval = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Service starting")
        TestLog.log(this, "SERVICE start (intent=${if (intent == null) "restart by Android" else "normal"})")

        // Count a pulse now, before the notification is built, so the
        // dashboard and the notification both show it at once.
        PrefsManager(this).lastPulseTime = System.currentTimeMillis()

        startForeground(NOTIFICATION_ID, buildNotification(this))

        // No service-level wakelock is held. The foreground service is what
        // keeps the process alive; a wakelock would only keep the CPU from
        // suspending, which Doze ignores anyway and which Play's excessive
        // partial wake lock metric penalises.

        // Charger plugged in or pulled out. On a charger Doze can't run, so
        // both modes step back to the slow keep-alive, and the chain has to be
        // back at full pace the moment the phone is unplugged. Android only
        // delivers these to receivers registered at runtime, so it lives here.
        if (powerReceiver == null) {
            powerReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent?) {
                    val pluggedIn = when (intent?.action) {
                        Intent.ACTION_POWER_CONNECTED -> true
                        Intent.ACTION_POWER_DISCONNECTED -> false
                        else -> return
                    }
                    if (PrefsManager(ctx).protectionLevel == PrefsManager.LEVEL_OFF) return
                    Log.d(TAG, "Charger ${if (pluggedIn) "connected" else "disconnected"}, rescheduling")
                    TestLog.log(ctx, "CHARGER ${if (pluggedIn) "connected" else "disconnected"}")
                    HeartbeatReceiver.scheduleNextPulse(ctx, pluggedInOverride = pluggedIn)
                }
            }
            val powerFilter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            registerQuietly(powerReceiver, powerFilter)
        }

        // Do Not Disturb turning on or off. When it turns on, any pending
        // alarm clock has to be cancelled before it fires, because an alarm
        // clock firing during Do Not Disturb makes Android switch it off.
        // Only registered once: a repeat onStartCommand would otherwise stack
        // up receivers that all fire on the same broadcast.
        if (dndReceiver == null) {
            dndReceiver = DndChangeReceiver()
            registerQuietly(
                dndReceiver,
                IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            )
        }

        // Both watchers are in place before the chain is scheduled, so the
        // very first schedule already knows it may step back.
        HeartbeatReceiver.serviceWatching = true

        // Schedule the next alarm in the chain
        HeartbeatReceiver.scheduleNextPulse(this)

        // Deep Doze starting and ending. Two jobs:
        //  - Starting, in Max: the backstop for phones that enter deep Doze
        //    despite the standing clock (see endDozeMaxShouldHaveStopped).
        //  - Ending: recovery. Some OEM schedulers bury our wake-up for far
        //    longer than requested (over 80 minutes observed on one device).
        //    When the device leaves Doze under its own steam and our wake-up
        //    is overdue, re-arm the chain right then rather than waiting for
        //    the buried alarm. The cooldown means this cannot re-arm on every
        //    exit and starve the chain it is protecting.
        if (idleReceiver == null) {
            idleReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent?) {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager

                    if (intent?.action != PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) {
                        // TEST BUILD ONLY: light Doze changes, for the log.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            TestLog.log(
                                ctx,
                                "DOZE light ${if (pm.isDeviceLightIdleMode) "ENTER" else "exit"}"
                            )
                        }
                        return
                    }

                    val idle = pm.isDeviceIdleMode
                    TestLog.log(ctx, "DOZE deep ${if (idle) "ENTER" else "exit"}")
                    if (idle) {
                        endDozeMaxShouldHaveStopped(ctx)
                        return
                    }

                    val prefs = PrefsManager(ctx)
                    if (prefs.protectionLevel == PrefsManager.LEVEL_OFF) return

                    // This exit is DozeOff's own brief clock at work, not a
                    // natural one. Re-arming now would cancel that clock before
                    // it fires.
                    if (HeartbeatReceiver.shortLeadRecentlyPlaced()) return

                    // Overdue means the alarm scheduled last should have fired
                    // by now. Measured from when it was due rather than from
                    // the last pulse: after the 30-minute keep-alive ends, the
                    // last pulse can be long ago while the chain is on time.
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val periodMs = HeartbeatReceiver.currentPeriodMs(ctx)
                    val graceMs = RECOVERY_GRACE_MINUTES * 60 * 1000L
                    val dueAt = HeartbeatReceiver.nextPulseDueAt
                    val overdue = if (dueAt != 0L) {
                        nowElapsed > dueAt + graceMs
                    } else {
                        val lastPulse = prefs.lastPulseTime
                        lastPulse > 0L &&
                                System.currentTimeMillis() - lastPulse > periodMs + graceMs
                    }
                    val coolingDown = lastRecoveryRearmAt != 0L &&
                            nowElapsed - lastRecoveryRearmAt < periodMs
                    if (overdue && !coolingDown) {
                        lastRecoveryRearmAt = nowElapsed
                        Log.w(TAG, "Wake-up overdue on natural Doze exit, re-arming")
                        TestLog.log(ctx, "RECOVERY wake-up overdue on Doze exit, re-arming")
                        HeartbeatReceiver.scheduleNextPulse(ctx)
                    }
                }
            }
            val idleFilter = IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            if (TestLog.ENABLED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                idleFilter.addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
            }
            registerQuietly(idleReceiver, idleFilter)
        }

        // Note that DozeOff is running in this boot, and look at why it last
        // stopped. Never allowed to affect the service itself.
        try {
            OutcomeChecker.onServiceStart(this)
        } catch (e: Exception) {
            Log.e(TAG, "Outcome check failed: ${e.message}")
        }

        Log.d(TAG, "Service fully started, heartbeat chain active")

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "Service destroyed")
        TestLog.log(this, "SERVICE destroyed")

        // The watchers are going away, so nothing may step back any more.
        // Cleared first, before anything below can reschedule.
        HeartbeatReceiver.serviceWatching = false

        dndReceiver?.let {
            try { unregisterReceiver(it) } catch (e: Exception) { /* already unregistered */ }
        }
        dndReceiver = null

        idleReceiver?.let {
            try { unregisterReceiver(it) } catch (e: Exception) { /* already unregistered */ }
        }
        idleReceiver = null

        powerReceiver?.let {
            try { unregisterReceiver(it) } catch (e: Exception) { /* already unregistered */ }
        }
        powerReceiver = null

        try {
            if (PrefsManager(this).protectionLevel == PrefsManager.LEVEL_OFF) {
                // The user switched protection off.
                HeartbeatReceiver.cancelPulses(this)
            } else {
                // The service was stopped by something other than the user.
                // The alarms live in Android, not in the service, so leave
                // them running and put them back at full pace now that
                // nothing is watching the charger or Do Not Disturb.
                HeartbeatReceiver.scheduleNextPulse(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup failed: ${e.message}")
        }

        super.onDestroy()
    }

    /**
     * Max's backstop. Called the moment the phone enters deep Doze.
     *
     * On most phones this never happens under Max: Android won't enter deep
     * Doze while an alarm clock is due soon. Some phones ignore that rule. On
     * those, placing the brief alarm clock makes Android end deep Doze at
     * once, the same way Balanced pulls the phone out.
     *
     * Only while Max's standing clock is meant to be in place. Never while
     * paused for Do Not Disturb, where an alarm clock firing would switch Do
     * Not Disturb off, and never in Balanced, which has its own way of doing
     * this at each wake-up.
     */
    private fun endDozeMaxShouldHaveStopped(ctx: Context) {
        try {
            if (!HeartbeatReceiver.usesStandingClockNow(ctx)) return

            val nowElapsed = SystemClock.elapsedRealtime()
            if (lastBackstopAt != 0L && nowElapsed - lastBackstopAt < MAX_BACKSTOP_COOLDOWN_MS) {
                TestLog.log(ctx, "MAX backstop skipped: less than 30 seconds since the last one")
                return
            }

            // A new pulse starts a new interval, and a fresh allowance.
            val pulse = PrefsManager(ctx).lastPulseTime
            if (pulse != backstopIntervalPulse) {
                backstopIntervalPulse = pulse
                backstopsThisInterval = 0
            }
            if (backstopsThisInterval >= MAX_BACKSTOP_PER_INTERVAL) {
                TestLog.log(
                    ctx,
                    "MAX backstop skipped: already used $MAX_BACKSTOP_PER_INTERVAL times this interval"
                )
                return
            }

            backstopsThisInterval++
            lastBackstopAt = nowElapsed
            Log.d(TAG, "Deep Doze started despite Max's standing clock, ending it")
            TestLog.log(
                ctx,
                "MAX backstop: deep Doze started anyway, ending it " +
                        "($backstopsThisInterval of $MAX_BACKSTOP_PER_INTERVAL this interval)"
            )
            HeartbeatReceiver.placeShortLeadAlarmClock(ctx, "MAX")
        } catch (e: Exception) {
            Log.e(TAG, "Max backstop failed: ${e.message}")
        }
    }

    private fun registerQuietly(receiver: BroadcastReceiver?, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DozeOff Protection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when DozeOff notification protection is active"
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }
}
