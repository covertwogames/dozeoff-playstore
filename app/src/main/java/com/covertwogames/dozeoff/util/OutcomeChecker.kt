package com.covertwogames.dozeoff.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateFormat
import androidx.annotation.RequiresApi
import java.util.Calendar
import java.util.Date

/**
 * The two checks that prove the phone setup by what actually happens, rather
 * than by what the user says they did.
 *
 *  1. Restart check: after the phone restarts, did DozeOff come back by
 *     itself? Android's restart signal either reached DozeOff or it didn't.
 *  2. Stopped check: Android keeps a short record of why an app last stopped
 *     (Android 11 and later). If the phone's cleaner or battery manager
 *     stopped DozeOff, the record says so.
 *
 * It also holds the conditions DozeOff watches live: Samsung putting it to
 * sleep, and Battery Saver being on where that stops DozeOff.
 */
object OutcomeChecker {

    /** A warning to show at the top of the dashboard. */
    class Alert(
        val kind: Kind,
        val text: String,
        /** The button, or null when the message itself says what to do. */
        val actionLabel: String?,
        val canDismiss: Boolean,
        /** Checklist steps to bring into view when the action is tapped. */
        val focusSteps: List<String> = emptyList()
    ) {
        enum class Kind { STOPPED, RESTART_MISS, SAMSUNG_SLEEP }
    }

    /** How long after the phone starts before a missing restart signal counts. */
    private const val RESTART_SETTLE_MS = 3 * 60 * 1000L

    // Whether DozeOff was already set up when this process started. A brand
    // new install must not be mistaken for an app that was force-stopped.
    @Volatile
    private var priorLife: Boolean? = null

    @Volatile
    private var forceStopChecked = false

    /** Call as early as possible in every way the app can be started. */
    fun noteProcessStart(context: Context) {
        if (priorLife == null) {
            priorLife = PrefsManager(context).isOnboardingComplete
        }
    }

    /** Android's count of how many times this phone has started, or 0 if unreadable. */
    fun currentBoot(context: Context): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (e: Throwable) {
            0
        }
    }

    // -----------------------------------------------------------------------
    // Entry points
    // -----------------------------------------------------------------------

    /** Android's restart signal reached DozeOff. */
    fun onBootHandled(context: Context) {
        noteProcessStart(context)
        val prefs = PrefsManager(context)
        val boot = currentBoot(context)
        prefs.bootHandledAt = System.currentTimeMillis()
        prefs.bootHandledBoot = boot
        if (boot != 0) prefs.lastAliveBoot = boot
        // A miss recorded for this same restart was a false alarm: the signal
        // was only late.
        if (prefs.restartMissBoot == boot) {
            prefs.restartMissAt = 0L
            prefs.restartMissBoot = 0
        }
        TestLog.log(context, "OUTCOME restart signal handled, boot=$boot")
    }

    /** The service has started. */
    fun onServiceStart(context: Context) {
        noteProcessStart(context)
        val boot = currentBoot(context)
        if (boot != 0) PrefsManager(context).lastAliveBoot = boot
        TestLog.log(context, DeviceInfo.get(context).summary)
        TestLog.log(context, describeState(context))
        checkStops(context)
    }

    /**
     * The dashboard has been opened. Runs before anything is restarted, so it
     * sees the state the phone left DozeOff in.
     */
    fun onAppOpened(context: Context) {
        noteProcessStart(context)
        val prefs = PrefsManager(context)
        if (!prefs.isOnboardingComplete) return

        val boot = currentBoot(context)
        // Android can take a little while after unlock to deliver its restart
        // signal. Opened in that window, DozeOff would look as if it hadn't
        // come back when it simply hasn't been told yet, so the restart check
        // waits, and nothing about this restart is recorded until it can tell.
        val settled = android.os.SystemClock.elapsedRealtime() > RESTART_SETTLE_MS
        if (boot != 0 && settled) {
            val restartedSinceAlive = prefs.lastAliveBoot != 0 && prefs.lastAliveBoot != boot
            if (prefs.protectionLevel != PrefsManager.LEVEL_OFF &&
                restartedSinceAlive &&
                prefs.bootHandledBoot != boot &&
                prefs.restartMissBoot != boot &&
                !HealthChecker.isServiceRunning(context)
            ) {
                prefs.restartMissAt = System.currentTimeMillis()
                prefs.restartMissBoot = boot
                prefs.restartMissDismissed = false
                TestLog.log(context, "OUTCOME restart MISSED, boot=$boot (DozeOff did not start by itself)")
            }
            prefs.lastAliveBoot = boot
        }

        val foundStop = checkStops(context)
        checkForceStopped(context, alreadyExplained = foundStop)
    }

    // -----------------------------------------------------------------------
    // What to show
    // -----------------------------------------------------------------------

    /** True while the newest evidence about restarts is a miss. */
    fun restartCurrentlyFailing(prefs: PrefsManager): Boolean =
        prefs.restartMissAt != 0L && prefs.restartMissAt > prefs.bootHandledAt

    /** True once DozeOff has been seen starting by itself, with no miss since. */
    fun restartProven(prefs: PrefsManager): Boolean =
        prefs.bootHandledAt != 0L && prefs.bootHandledAt >= prefs.restartMissAt

    /** The most important warning right now, or null. */
    fun currentAlert(context: Context): Alert? {
        val prefs = PrefsManager(context)
        if (!prefs.isOnboardingComplete) return null
        if (prefs.protectionLevel == PrefsManager.LEVEL_OFF) return null

        val stopText = stopMessage(context)
        if (stopText != null && !prefs.stopAlertDismissed) {
            val focus = prefs.stopAlertSteps.split(',').filter { it.isNotEmpty() }
            return Alert(
                kind = Alert.Kind.STOPPED,
                text = stopText,
                actionLabel = if (focus.isNotEmpty()) "See the fix" else null,
                canDismiss = true,
                focusSteps = focus
            )
        }

        if (restartCurrentlyFailing(prefs) && !prefs.restartMissDismissed) {
            val focus = SetupGuide.restartStepIds(context)
            return Alert(
                kind = Alert.Kind.RESTART_MISS,
                text = "Your phone restarted and DozeOff didn't start by itself.",
                actionLabel = if (focus.isNotEmpty()) "See the fix" else null,
                canDismiss = true,
                focusSteps = focus
            )
        }

        val family = DeviceInfo.get(context).family
        if (family == Family.SAMSUNG && samsungAsleep(context)) {
            return Alert(
                kind = Alert.Kind.SAMSUNG_SLEEP,
                text = "Samsung has put DozeOff to sleep. Find DozeOff in the list, tap the " +
                        "three dots, and tap Remove. If Settings opens instead, go to " +
                        "Battery > Background usage limits.",
                actionLabel = "Open list",
                canDismiss = false
            )
        }

        return null
    }

    fun dismiss(context: Context, kind: Alert.Kind) {
        val prefs = PrefsManager(context)
        when (kind) {
            Alert.Kind.STOPPED -> prefs.stopAlertDismissed = true
            Alert.Kind.RESTART_MISS -> prefs.restartMissDismissed = true
            else -> {}
        }
    }

    // -----------------------------------------------------------------------
    // Live conditions
    // -----------------------------------------------------------------------

    fun isBatterySaverOn(context: Context): Boolean {
        return try {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        } catch (e: Throwable) {
            false
        }
    }

    /** Android's standby bucket for DozeOff, or -1 where it can't be read. */
    fun standbyBucket(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return -1
        return try {
            (context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager)
                .appStandbyBucket
        } catch (e: Throwable) {
            -1
        }
    }

    /**
     * Samsung has put DozeOff to sleep even though it is Unrestricted.
     *
     * Android always places an Unrestricted app in its exempt group, so
     * finding it in the restricted group means the phone has overridden that.
     * Only checked while DozeOff is Unrestricted: otherwise the Battery row
     * already shows the problem, with its own fix, and an app that is merely
     * Optimized drops into the restricted group on plain Android too after a
     * week unopened. The Restricted setting itself is also left to the
     * Battery row, so one problem never shows two warnings.
     */
    fun samsungAsleep(context: Context): Boolean =
        HealthChecker.isBatteryOptimizationExempt(context) &&
                !HealthChecker.isBackgroundRestricted(context) &&
                standbyBucket(context) >= UsageStatsManager.STANDBY_BUCKET_RESTRICTED

    private fun describeState(context: Context): String {
        val prefs = PrefsManager(context)
        return "STATE level=${prefs.protectionLevel} interval=${prefs.pulseIntervalMinutes}m " +
                "exempt=${HealthChecker.isBatteryOptimizationExempt(context)} " +
                "restricted=${HealthChecker.isBackgroundRestricted(context)} " +
                "bucket=${standbyBucket(context)} " +
                "pauseIfUnusedOff=${HealthChecker.isUnusedPauseOff(context)} " +
                "batterySaver=${isBatterySaverOn(context)} " +
                "exactAlarms=${HealthChecker.canScheduleExactAlarms(context)} " +
                "notifications=${HealthChecker.isNotificationPermissionGranted(context)} " +
                "boot=${currentBoot(context)} bootHandled=${prefs.bootHandledBoot}"
    }

    // -----------------------------------------------------------------------
    // Stopped check
    // -----------------------------------------------------------------------

    /** Looks at Android's stop records. Returns true if it raised a warning. */
    private fun checkStops(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val prefs = PrefsManager(context)
        val now = System.currentTimeMillis()

        // First run of this check: start from now, so stops from before this
        // version was installed are not reported as news.
        val lastSeen = prefs.lastExitSeen
        if (lastSeen == 0L) {
            prefs.lastExitSeen = now
            return false
        }

        val found = Api30Impl.newestStop(context, lastSeen) ?: return false
        prefs.lastExitSeen = found.newestSeen
        val stop = found.stop ?: return false
        if (!prefs.isOnboardingComplete) return false
        if (prefs.protectionLevel == PrefsManager.LEVEL_OFF) return false

        prefs.stopAlertKind = stop.kind.name
        prefs.stopAlertAt = found.stopAt
        prefs.stopAlertSteps = SetupGuide.stepIdsFor(context, stop.kind).joinToString(",")
        // A plain kill leaves nothing for the user to do: Android brings the
        // service back by itself. It is kept for the Phone setup screen, but
        // doesn't raise a warning on the dashboard.
        prefs.stopAlertDismissed =
            stop.kind == StopKind.KILLED || stop.kind == StopKind.LOW_MEMORY
        return true
    }

    /**
     * Android 15 and later: Android says outright if DozeOff was
     * force-stopped before this start. This catches a force-stop that left no
     * stop record because DozeOff's process was already gone.
     */
    private fun checkForceStopped(context: Context, alreadyExplained: Boolean) {
        if (forceStopChecked) return
        forceStopChecked = true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val prefs = PrefsManager(context)

        val forceStopped = Api35Impl.wasForceStopped(context)
        TestLog.log(context, "OUTCOME wasForceStopped=$forceStopped priorLife=$priorLife")

        if (!forceStopped) return
        if (priorLife != true) return
        if (prefs.protectionLevel == PrefsManager.LEVEL_OFF) return
        // A dated stop record has just told the story better than this can.
        if (alreadyExplained) return

        prefs.stopAlertKind = StopKind.FORCE_STOP_FOUND_ON_OPEN.name
        prefs.stopAlertAt = System.currentTimeMillis()
        prefs.stopAlertSteps =
            SetupGuide.stepIdsFor(context, StopKind.FORCE_STOP_FOUND_ON_OPEN).joinToString(",")
        prefs.stopAlertDismissed = false
    }

    enum class StopKind {
        XIAOMI_CLEANER, VIVO_CLEANER, OPPO_MANAGER, SWIPED, FORCE_STOP, LOW_MEMORY, KILLED,
        /** Android 15 and later reported a force-stop that left no dated record. */
        FORCE_STOP_FOUND_ON_OPEN
    }

    /**
     * The sentence for the last stop on record, or null if there is none.
     * The time is worked out when it is shown, so "at 2:14 AM" gains its date
     * once it is no longer today.
     */
    fun stopMessage(context: Context): String? {
        val prefs = PrefsManager(context)
        if (prefs.stopAlertAt == 0L) return null
        val kind = StopKind.values().firstOrNull { it.name == prefs.stopAlertKind } ?: return null
        return Stop(kind).message(formatTime(context, prefs.stopAlertAt), DeviceInfo.get(context).family)
    }

    /**
     * The sentence for a stop. Where clearing from recent apps is what did
     * it, and this brand has a way to lock an app there, the sentence says
     * how. This is the only place DozeOff asks anyone to lock it in recents.
     */
    private class Stop(val kind: StopKind) {
        fun message(whenText: String, family: Family): String {
            val lock = SetupGuide.lockHowTo(family)
            val base = baseMessage(whenText)
            return when (kind) {
                StopKind.XIAOMI_CLEANER, StopKind.VIVO_CLEANER ->
                    if (lock != null) "$base Locking DozeOff in your recent apps keeps the " +
                            "cleaner away from it. $lock" else base
                StopKind.SWIPED, StopKind.FORCE_STOP, StopKind.FORCE_STOP_FOUND_ON_OPEN ->
                    if (lock != null) "$base To keep it from being cleared, lock it in " +
                            "your recent apps. $lock" else base
                else -> base
            }
        }

        private fun baseMessage(whenText: String): String = when (kind) {
            StopKind.FORCE_STOP_FOUND_ON_OPEN ->
                "DozeOff was force-stopped and stayed off until you opened it. If you " +
                        "didn't do that yourself, your phone did."
            StopKind.XIAOMI_CLEANER ->
                "Your phone's cleaner stopped DozeOff $whenText."
            StopKind.VIVO_CLEANER ->
                "Your phone's cleaner stopped DozeOff $whenText."
            StopKind.OPPO_MANAGER ->
                "Your phone's battery manager stopped DozeOff $whenText."
            StopKind.SWIPED ->
                "Your phone stopped DozeOff $whenText when it was swiped away in your " +
                        "recent apps."
            StopKind.FORCE_STOP ->
                "DozeOff was force-stopped $whenText. If you didn't do that yourself, " +
                        "your phone did."
            StopKind.LOW_MEMORY ->
                "Your phone ran low on memory and stopped DozeOff $whenText."
            StopKind.KILLED ->
                "Your phone stopped DozeOff $whenText."
        }
    }

    /** What looking through Android's stop records turned up. */
    private class StopSearch(
        /** Time of the newest record looked at, whatever it was. */
        val newestSeen: Long,
        /** The newest record that was the phone's doing, if any. */
        val stop: Stop?,
        val stopAt: Long
    )

    /**
     * Everything that touches Android 11's stop records lives in here, so
     * phones on older versions never load it.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private object Api30Impl {

        fun newestStop(context: Context, lastSeen: Long): StopSearch? {
            val records = try {
                (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                    .getHistoricalProcessExitReasons(context.packageName, 0, 16)
            } catch (e: Throwable) {
                return null
            }

            val fresh = records.filter { it.timestamp > lastSeen }.sortedBy { it.timestamp }
            if (fresh.isEmpty()) return null

            var stop: Stop? = null
            var stopAt = 0L
            for (record in fresh) {
                val found = classify(record)
                TestLog.log(
                    context,
                    "EXIT ${formatTime(context, record.timestamp)} reason=${record.reason} " +
                            "importance=${record.importance} status=${record.status} " +
                            "desc=\"${record.description ?: ""}\" -> ${found?.kind ?: "ignored"}"
                )
                if (found != null) {
                    stop = found
                    stopAt = record.timestamp
                }
            }
            return StopSearch(fresh.last().timestamp, stop, stopAt)
        }

        /**
         * Decides whether a stop record is the phone's doing. Returns null for
         * everything that isn't: crashes, app updates, permission changes, and
         * Android tidying away a process that had nothing running.
         */
        private fun classify(record: ApplicationExitInfo): Stop? {
            val description = (record.description ?: "").lowercase()
            val reason = record.reason
            // Whether DozeOff's service was running when it was stopped.
            val serviceWasRunning = record.importance <=
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE

            // Named cleaners and battery managers. These are force-stops, which
            // also delete DozeOff's alarms, so they count whatever DozeOff was
            // doing at the time.
            if (reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
                reason == ApplicationExitInfo.REASON_OTHER
            ) {
                if (listOf("swipeupclean", "onekeyclean", "lockscreenclean", "garbageclean")
                        .any { description.contains(it) }
                ) return Stop(StopKind.XIAOMI_CLEANER)
                if (description.contains("single-cleaner")) return Stop(StopKind.VIVO_CLEANER)
                if (description.contains("com.oplus.battery") || description.contains("o-kill")) {
                    return Stop(StopKind.OPPO_MANAGER)
                }
            }

            if (reason == ApplicationExitInfo.REASON_USER_REQUESTED) {
                // Installs, updates and the like stop the app as a matter of course.
                if (listOf("install", "replace", "update", "disab", "clear", "restore", "removed")
                        .any { description.contains(it) }
                ) return null
                // Plain Android only does this to a process with nothing
                // running, which is harmless. With the service running, it was
                // the phone's doing.
                if (description.contains("remove task")) {
                    return if (serviceWasRunning) Stop(StopKind.SWIPED) else null
                }
                if (description.startsWith("stop ")) return Stop(StopKind.FORCE_STOP)
            }

            // Everything below is a plain kill. It only matters if DozeOff's
            // service was running at the time; Android clearing out an idle
            // process is normal and does no harm.
            if (!serviceWasRunning) return null

            return when (reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> Stop(StopKind.LOW_MEMORY)
                ApplicationExitInfo.REASON_SIGNALED,
                ApplicationExitInfo.REASON_OTHER,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                ApplicationExitInfo.REASON_USER_REQUESTED -> Stop(StopKind.KILLED)
                else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    reason == ApplicationExitInfo.REASON_FREEZER
                ) Stop(StopKind.KILLED) else null
            }
        }
    }

    /** Android 15's start records, kept apart for the same reason. */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private object Api35Impl {
        fun wasForceStopped(context: Context): Boolean {
            return try {
                (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                    .getHistoricalProcessStartReasons(1)
                    .firstOrNull()
                    ?.wasForceStopped() ?: false
            } catch (e: Throwable) {
                false
            }
        }
    }

    /** "at 2:14 AM", or "at 2:14 AM on Nov 24" when it wasn't today. */
    private fun formatTime(context: Context, timestamp: Long): String {
        val time = DateFormat.getTimeFormat(context).format(Date(timestamp))
        val then = Calendar.getInstance().apply { timeInMillis = timestamp }
        val today = Calendar.getInstance()
        val sameDay = then.get(Calendar.YEAR) == today.get(Calendar.YEAR) &&
                then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) {
            "at $time"
        } else {
            "at $time on ${DateFormat.format("MMM d", Date(timestamp))}"
        }
    }

    /** A date for the checklist, such as "Nov 24". */
    fun formatDate(timestamp: Long): String =
        DateFormat.format("MMM d", Date(timestamp)).toString()
}
