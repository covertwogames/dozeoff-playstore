package com.covertwogames.dozeoff.receiver

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.covertwogames.dozeoff.MainActivity
import com.covertwogames.dozeoff.service.DozeOffService
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.TestLog

class HeartbeatReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "HeartbeatReceiver"
        private const val WAKELOCK_TIMEOUT = 10000L // safety cap; released in finally

        // Four distinct alarms. Each needs its own action as well as its own
        // request code, because PendingIntent matching takes the action into
        // account and they must be cancellable independently.
        //
        //  ACTION_HEARTBEAT       periodic wake-up. Used by Balanced mode, while
        //                         paused for Do Not Disturb, and while the
        //                         phone is plugged in.
        //  ACTION_SHORT_LEAD      the brief alarm clock, placed a few seconds out
        //                         to pull the device out of deep Doze. Balanced
        //                         places it when a wake-up finds the device
        //                         dozing; Max places it if the phone enters
        //                         deep Doze despite the standing clock.
        //  ACTION_STANDING_CLOCK  Max mode's standing alarm clock, always one
        //                         interval out. Android will not enter deep Doze
        //                         while a wake-from-idle alarm is due soon, so
        //                         this keeps the device out of Doze rather than
        //                         repeatedly pulling it out.
        //  ACTION_SAFETY          the safety alarm. It sits well behind the
        //                         others and is pushed back every time one of
        //                         them is scheduled, so on a healthy phone it
        //                         never fires. If the chain is ever lost, it
        //                         fires and puts the chain back.
        const val ACTION_HEARTBEAT = "com.covertwogames.dozeoff.HEARTBEAT"
        const val ACTION_SHORT_LEAD = "com.covertwogames.dozeoff.SHORT_LEAD"
        const val ACTION_STANDING_CLOCK = "com.covertwogames.dozeoff.STANDING_CLOCK"
        const val ACTION_SAFETY = "com.covertwogames.dozeoff.SAFETY"

        private const val REQUEST_CODE_HEARTBEAT = 0
        private const val REQUEST_CODE_SHORT_LEAD = 1
        private const val REQUEST_CODE_STANDING = 2
        private const val REQUEST_CODE_SAFETY = 3

        // How far ahead Balanced places its brief alarm clock. Long enough for
        // the system to act on it, short enough that it is almost never the
        // device's "next alarm" on the lock screen.
        private const val SHORT_LEAD_MS = 3000L

        // Android ends deep Doze as soon as the brief clock is placed, before the
        // clock itself fires. For this long after placing one, the service's
        // recovery check leaves the chain alone, so it cannot cancel the clock
        // before it has fired.
        private const val SHORT_LEAD_GUARD_MS = 30_000L

        // The slow keep-alive. While there is nothing to do (paused for Do Not
        // Disturb, or on a charger) the chain only needs to stay alive, so it
        // ticks at this pace instead of the user's interval.
        private const val SLOW_KEEP_ALIVE_MS = 30 * 60 * 1000L

        // The safety alarm sits this far behind two full periods.
        private const val SAFETY_MARGIN_MS = 5 * 60 * 1000L

        // When the brief clock was last placed, on the elapsed-realtime clock,
        // or 0 once that clock has fired or been cancelled. Held in memory
        // only: the service that reads it always runs in this same process,
        // and a value from before a reboot must never count.
        @Volatile
        private var lastShortLeadPlacedAt = 0L

        /**
         * When the alarm scheduled last should have fired by, on the
         * elapsed-realtime clock, or 0 if nothing has been scheduled in this
         * process yet. The service's recovery check measures lateness from
         * this, not from the last pulse: when the pace changes, for example
         * from the 30-minute keep-alive back to the user's interval, the last
         * pulse can be long ago while the chain is perfectly on time.
         */
        @Volatile
        var nextPulseDueAt = 0L
            private set

        // What Android last announced about the charger, and when. The battery
        // status that isPluggedIn reads can lag a moment behind the plugged-in
        // and unplugged announcements. For a few seconds after one, anything
        // that schedules goes by the announcement, so a pulse landing in that
        // moment can't undo what the announcement just set up.
        private const val CHARGER_EVENT_TRUST_MS = 5000L

        @Volatile
        private var lastChargerEvent: Boolean? = null

        @Volatile
        private var lastChargerEventAt = 0L

        // True only while the service's charger and Do Not Disturb watchers
        // are registered. DozeOff may only step back (the slow keep-alive, and
        // Max dropping its standing clock on a charger) when something is
        // guaranteed to bring it back the moment the charger is pulled or Do
        // Not Disturb ends. Without the watchers, stepping back could leave
        // the phone unprotected for up to half an hour. In memory only, so it
        // resets by itself if the process dies.
        @Volatile
        var serviceWatching = false

        fun isDndActive(context: Context): Boolean {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                    as NotificationManager
            return when (notificationManager.currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                NotificationManager.INTERRUPTION_FILTER_NONE,
                NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
                else -> false
            }
        }

        /** Protection is on, but paused because DND / Bedtime Mode is active. */
        fun isPausedForDnd(context: Context): Boolean {
            val p = PrefsManager(context)
            return p.protectionLevel != PrefsManager.LEVEL_OFF &&
                    p.respectDnd && isDndActive(context)
        }

        /** Max selected and not paused. */
        fun isUsingMaxScheduling(context: Context): Boolean =
            PrefsManager(context).protectionLevel == PrefsManager.LEVEL_MAX &&
                    !isPausedForDnd(context)

        /** Balanced selected and not paused. */
        fun isUsingBalancedScheduling(context: Context): Boolean =
            PrefsManager(context).protectionLevel == PrefsManager.LEVEL_BALANCED &&
                    !isPausedForDnd(context)

        /**
         * Whether the phone is on any charger, wired, wireless or dock. This is
         * the same test Android's Doze uses (battery present and plugged), and
         * Doze never runs while it is true. Reads the battery status Android
         * keeps on hand, which needs no receiver and is allowed from any
         * context. If the status can't be read, reports unplugged, which keeps
         * DozeOff doing exactly what it does off the charger.
         */
        fun isPluggedIn(context: Context): Boolean {
            return try {
                val status = context.applicationContext.registerReceiver(
                    null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                ) ?: return false
                val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val present = status.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
                present && plugged != 0
            } catch (e: Exception) {
                Log.e(TAG, "Battery status unreadable, assuming unplugged: ${e.message}")
                false
            }
        }

        /**
         * Whether the phone is on a charger, for scheduling decisions.
         * [pluggedInOverride] is what Android has just announced, when the
         * caller is the charger watcher itself.
         */
        private fun pluggedNow(context: Context, pluggedInOverride: Boolean?): Boolean {
            if (pluggedInOverride != null) {
                lastChargerEvent = pluggedInOverride
                lastChargerEventAt = SystemClock.elapsedRealtime()
                return pluggedInOverride
            }
            val recent = lastChargerEvent
            if (recent != null &&
                SystemClock.elapsedRealtime() - lastChargerEventAt in 0 until CHARGER_EVENT_TRUST_MS
            ) return recent
            return isPluggedIn(context)
        }

        /**
         * True while Balanced's brief clock is pending: placed within the last
         * 30 seconds and not yet fired or cancelled. The service checks this
         * before re-arming the chain, because re-arming cancels that clock
         * before it fires.
         */
        fun shortLeadRecentlyPlaced(): Boolean {
            val placedAt = lastShortLeadPlacedAt
            if (placedAt == 0L) return false
            val since = SystemClock.elapsedRealtime() - placedAt
            return since in 0 until SHORT_LEAD_GUARD_MS
        }

        /**
         * True while the chain is on its slow keep-alive: protection is on,
         * the service is watching, and there is nothing to do because the
         * phone is in Do Not Disturb or on a charger.
         *
         * [pluggedInOverride] is for callers that have just been told the
         * charger state by Android itself (the power connected and disconnected
         * broadcasts), so the decision doesn't depend on how quickly Android
         * updates the battery status that would otherwise be read.
         */
        fun isOnSlowKeepAlive(context: Context, pluggedInOverride: Boolean? = null): Boolean {
            if (!serviceWatching) return false
            if (PrefsManager(context).protectionLevel == PrefsManager.LEVEL_OFF) return false
            if (isPausedForDnd(context)) return true
            return pluggedNow(context, pluggedInOverride)
        }

        /** How far apart pulses are expected to be right now. */
        fun currentPeriodMs(context: Context, pluggedInOverride: Boolean? = null): Long =
            if (isOnSlowKeepAlive(context, pluggedInOverride)) {
                SLOW_KEEP_ALIVE_MS
            } else {
                PrefsManager(context).pulseIntervalMinutes * 60 * 1000L
            }

        /**
         * Whether Max should have its standing clock in place right now.
         *
         * Max steps back while the phone is plugged in. Doze can't run on a
         * charger, so the standing clock would do nothing there except show as
         * the phone's next alarm and wake other apps that watch for alarm
         * changes. It only steps back while the service's charger watcher is
         * running, because that watcher is what puts the clock back the moment
         * the phone is unplugged.
         */
        private fun wantsStandingClock(context: Context, pluggedInOverride: Boolean?): Boolean {
            if (!isUsingMaxScheduling(context)) return false
            if (!serviceWatching) return true
            return !pluggedNow(context, pluggedInOverride)
        }

        /** Whether the next pulse scheduled now would be Max's standing clock. */
        fun usesStandingClockNow(context: Context): Boolean =
            wantsStandingClock(context, null)

        /**
         * Schedules the next alarm for the selected mode.
         *
         * The alarm that is wanted is set first, and only then are the other
         * kinds cleared, so there is never a moment with nothing scheduled.
         * Setting an alarm that is already pending simply replaces it.
         */
        fun scheduleNextPulse(context: Context, pluggedInOverride: Boolean? = null) {
            val prefsManager = PrefsManager(context)
            if (prefsManager.protectionLevel == PrefsManager.LEVEL_OFF) return

            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intervalMs = prefsManager.pulseIntervalMinutes * 60 * 1000L
            var periodMs = intervalMs

            try {
                periodMs = currentPeriodMs(context, pluggedInOverride)
                if (wantsStandingClock(context, pluggedInOverride) &&
                    placeStandingAlarmClock(context, alarmManager, intervalMs)
                ) {
                    cancelAlarm(context, alarmManager, ACTION_HEARTBEAT, REQUEST_CODE_HEARTBEAT)
                    cancelShortLead(context, alarmManager)
                    TestLog.log(context, "SCHEDULE standing clock in ${intervalMs / 60000}m")
                } else {
                    // Balanced, paused for DND, on a charger, or Max on a
                    // phone that refuses alarm clocks. Either way the next
                    // thing to happen is a plain wake-up; what it does is
                    // decided when it fires, in onReceive.
                    scheduleWakeUp(context, alarmManager, periodMs)
                    cancelAlarm(context, alarmManager, ACTION_STANDING_CLOCK, REQUEST_CODE_STANDING)
                    cancelShortLead(context, alarmManager)
                    TestLog.log(context, "SCHEDULE wake-up in ${periodMs / 60000}m")
                }
            } catch (e: Exception) {
                // Something unexpected went wrong while re-arming. Whatever
                // else happens, leave a plain wake-up in place so the chain
                // carries on.
                Log.e(TAG, "Re-arm failed, falling back to a plain wake-up: ${e.message}")
                TestLog.log(context, "SCHEDULE failed (${e.javaClass.simpleName}), falling back")
                try {
                    scheduleWakeUp(context, alarmManager, periodMs)
                } catch (e2: Exception) {
                    Log.e(TAG, "Fallback wake-up failed too: ${e2.message}")
                }
            }

            nextPulseDueAt = SystemClock.elapsedRealtime() + periodMs
            scheduleSafetyAlarm(context, alarmManager, periodMs)
            DozeOffService.refreshNotificationIfShowing(context)
        }

        private fun pendingIntentFor(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, HeartbeatReceiver::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * Max: standing alarm clock, one interval out. Returns false if the
         * device refuses alarm clocks, so the caller can fall back to a plain
         * wake-up rather than let the chain die silently.
         */
        private fun placeStandingAlarmClock(
            context: Context,
            alarmManager: AlarmManager,
            intervalMs: Long
        ): Boolean {
            return try {
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(
                        System.currentTimeMillis() + intervalMs, showIntent(context)
                    ),
                    pendingIntentFor(context, ACTION_STANDING_CLOCK, REQUEST_CODE_STANDING)
                )
                Log.d(TAG, "MAX: standing clock set ${intervalMs / 60000}m out")
                true
            } catch (e: SecurityException) {
                Log.e(TAG, "MAX: setAlarmClock refused, falling back: ${e.message}")
                false
            }
        }

        /**
         * The brief alarm clock, a few seconds out. Android ends deep Doze the
         * moment it is placed.
         *
         * Balanced places it when a wake-up finds the device dozing; the next
         * wake-up is always scheduled first, so if the clock is refused or
         * lost, Balanced carries on at the next interval. Max places it when
         * the phone enters deep Doze despite the standing clock; Max's own
         * schedule doesn't depend on it at all. [mode] only labels the log.
         *
         * Any reschedule cancels a pending brief clock. That is what keeps one
         * from firing during Do Not Disturb, which would switch it off.
         */
        fun placeShortLeadAlarmClock(context: Context, mode: String = "BALANCED") {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            try {
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(
                        System.currentTimeMillis() + SHORT_LEAD_MS, showIntent(context)
                    ),
                    pendingIntentFor(context, ACTION_SHORT_LEAD, REQUEST_CODE_SHORT_LEAD)
                )
                lastShortLeadPlacedAt = SystemClock.elapsedRealtime()
                Log.d(TAG, "$mode: brief clock placed")
                TestLog.log(context, "$mode brief clock placed")
            } catch (e: Exception) {
                // This time the device stays in Doze until its next scheduled
                // alarm. That alarm is already in place, so nothing else is
                // needed.
                Log.e(TAG, "$mode: brief clock refused: ${e.message}")
                TestLog.log(context, "$mode brief clock REFUSED (${e.javaClass.simpleName})")
            }
        }

        /**
         * The periodic wake-up. Exact rather than inexact: aggressive OEM
         * schedulers defer inexact allow-while-idle alarms heavily (observed
         * over 80 minutes late on one device) while honouring exact ones.
         */
        private fun scheduleWakeUp(
            context: Context,
            alarmManager: AlarmManager,
            delayMs: Long
        ) {
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs,
                    pendingIntentFor(context, ACTION_HEARTBEAT, REQUEST_CODE_HEARTBEAT)
                )
                Log.d(TAG, "Wake-up scheduled ${delayMs / 60000}m out")
            } catch (e: SecurityException) {
                // Android refuses exact alarms when DozeOff has neither the
                // Alarms & reminders permission nor a battery exemption. Log
                // and stop rather than crash. Nothing is scheduled, so the
                // dashboard reports "Protection Not Working" until the user
                // restores the permission, at which point the chain is re-armed.
                Log.e(TAG, "Exact alarm refused, nothing scheduled: ${e.message}")
                TestLog.log(context, "SCHEDULE wake-up REFUSED (exact alarms not allowed)")
            }
        }

        /**
         * The safety alarm, two periods plus five minutes out. Every pulse
         * calls this again and pushes it back, so it only ever fires when the
         * chain has gone quiet for that long. It falls back to an inexact
         * alarm if exact ones are refused, because a late safety net is still
         * better than none.
         */
        private fun scheduleSafetyAlarm(
            context: Context,
            alarmManager: AlarmManager,
            periodMs: Long
        ) {
            try {
                val pendingIntent = pendingIntentFor(context, ACTION_SAFETY, REQUEST_CODE_SAFETY)
                val at = SystemClock.elapsedRealtime() + 2 * periodMs + SAFETY_MARGIN_MS
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent
                    )
                } catch (e: SecurityException) {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Safety alarm not set: ${e.message}")
            }
        }

        /** Where the alarm indicator points, on devices that show one. */
        private fun showIntent(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        private fun cancelAlarm(
            context: Context,
            alarmManager: AlarmManager,
            action: String,
            requestCode: Int
        ) {
            alarmManager.cancel(pendingIntentFor(context, action, requestCode))
        }

        private fun cancelShortLead(context: Context, alarmManager: AlarmManager) {
            cancelAlarm(context, alarmManager, ACTION_SHORT_LEAD, REQUEST_CODE_SHORT_LEAD)
            lastShortLeadPlacedAt = 0L
        }

        /** Clears everything, the safety alarm included. Used when protection is turned off. */
        fun cancelPulses(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            cancelAlarm(context, alarmManager, ACTION_HEARTBEAT, REQUEST_CODE_HEARTBEAT)
            cancelAlarm(context, alarmManager, ACTION_STANDING_CLOCK, REQUEST_CODE_STANDING)
            cancelAlarm(context, alarmManager, ACTION_SAFETY, REQUEST_CODE_SAFETY)
            cancelShortLead(context, alarmManager)
            Log.d(TAG, "All pulses cancelled")
            TestLog.log(context, "CANCEL all alarms")
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != ACTION_HEARTBEAT &&
            action != ACTION_SHORT_LEAD &&
            action != ACTION_STANDING_CLOCK &&
            action != ACTION_SAFETY
        ) return

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DozeOff::HeartbeatWakeLock"
        )
        wakeLock.acquire(WAKELOCK_TIMEOUT)

        try {
            val prefsManager = PrefsManager(context)

            // A stray alarm from before protection was switched off.
            if (prefsManager.protectionLevel == PrefsManager.LEVEL_OFF) return

            val idleNow = powerManager.isDeviceIdleMode
            val lightIdleNow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                powerManager.isDeviceLightIdleMode
            } else false
            val state = "idle=$idleNow light=$lightIdleNow screen=${powerManager.isInteractive} " +
                    "plugged=${isPluggedIn(context)} dnd=${isDndActive(context)} " +
                    "service=$serviceWatching"

            when (action) {
                ACTION_STANDING_CLOCK -> {
                    // Max. The standing clock is itself the pulse. Rescheduling
                    // immediately means a clock is always pending, which is what
                    // keeps the device out of deep Doze rather than repeatedly
                    // pulling it out.
                    Log.d(TAG, "MAX: clock fired, idle=$idleNow")
                    TestLog.log(context, "PULSE standing clock fired $state")
                    countPulse(prefsManager)
                    scheduleNextPulse(context)
                }

                ACTION_SHORT_LEAD -> {
                    // The brief clock. Placing it is what pulled the device out
                    // of Doze; by the time it fires there is nothing left to
                    // do. It is not a pulse, and the next alarm is already in
                    // place.
                    lastShortLeadPlacedAt = 0L
                    Log.d(TAG, "Brief clock fired, idle=$idleNow")
                    TestLog.log(context, "BRIEF clock fired $state")
                }

                ACTION_SAFETY -> {
                    // The chain went quiet. Put it back, and treat this as the
                    // wake-up that was missed.
                    Log.w(TAG, "Safety alarm fired, re-arming the chain")
                    TestLog.log(context, "SAFETY alarm fired, re-arming $state")
                    handleWakeUp(context, prefsManager, idleNow)
                }

                else -> {
                    TestLog.log(context, "PULSE wake-up fired $state")
                    handleWakeUp(context, prefsManager, idleNow)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Pulse failed: ${e.message}")
            TestLog.log(context, "PULSE FAILED ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (e: Exception) {
                Log.e(TAG, "Wakelock release failed: ${e.message}")
            }
        }
    }

    /**
     * A plain wake-up. The pulse is counted here and the next wake-up is
     * scheduled before anything else, every time. Only then, if Balanced finds
     * the device dozing, does it place the brief clock that pulls it out.
     */
    private fun handleWakeUp(context: Context, prefsManager: PrefsManager, idleNow: Boolean) {
        countPulse(prefsManager)
        scheduleNextPulse(context)
        if (isUsingBalancedScheduling(context) && idleNow) {
            placeShortLeadAlarmClock(context)
        }
    }

    private fun countPulse(prefsManager: PrefsManager) {
        prefsManager.lastPulseTime = System.currentTimeMillis()
    }
}
