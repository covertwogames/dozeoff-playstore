package com.covertwogames.dozeoff.util

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("dozeoff_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ENABLED = "protection_enabled"
        private const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
        private const val KEY_PULSE_INTERVAL = "pulse_interval_minutes"
        private const val KEY_LAST_PULSE = "last_pulse_time"
        private const val KEY_BATTERY_STEP_COMPLETED = "battery_step_completed"
        private const val KEY_PROTECTION_LEVEL = "protection_level"
        private const val KEY_INTRO_SHOWN = "intro_shown"
        private const val KEY_DASHBOARD_OPEN_COUNT = "dashboard_open_count"
        private const val KEY_LAST_REVIEW_REQUEST_OPEN = "last_review_request_open"
        private const val KEY_NOTIFICATION_PROMPT_ASKED = "notification_prompt_asked"

        // Phone setup checklist. One entry per step, keyed by the step's id.
        private const val KEY_STEP_PREFIX = "setup_step_"

        // Restart check.
        private const val KEY_LAST_ALIVE_BOOT = "last_alive_boot"
        private const val KEY_BOOT_HANDLED_AT = "boot_handled_at"
        private const val KEY_BOOT_HANDLED_BOOT = "boot_handled_boot"
        private const val KEY_RESTART_MISS_AT = "restart_miss_at"
        private const val KEY_RESTART_MISS_BOOT = "restart_miss_boot"
        private const val KEY_RESTART_MISS_DISMISSED = "restart_miss_dismissed"

        // Stopped check.
        private const val KEY_LAST_EXIT_SEEN = "last_exit_seen"
        private const val KEY_STOP_ALERT_KIND = "stop_alert_kind"
        private const val KEY_STOP_ALERT_AT = "stop_alert_at"
        private const val KEY_STOP_ALERT_STEPS = "stop_alert_steps"
        private const val KEY_STOP_ALERT_DISMISSED = "stop_alert_dismissed"

        const val DEFAULT_INTERVAL = 10 // minutes

        const val LEVEL_OFF = 0
        const val LEVEL_BALANCED = 1
        const val LEVEL_MAX = 2

        const val STEP_NOT_DONE = 0L
        const val STEP_SKIPPED = -1L
    }

    var isEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var isOnboardingComplete: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETE, value).apply()

    var pulseIntervalMinutes: Int
        get() = prefs.getInt(KEY_PULSE_INTERVAL, DEFAULT_INTERVAL)
        set(value) = prefs.edit().putInt(KEY_PULSE_INTERVAL, value).apply()

    var lastPulseTime: Long
        get() = prefs.getLong(KEY_LAST_PULSE, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_PULSE, value).apply()

    var isBatteryStepCompleted: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_STEP_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY_STEP_COMPLETED, value).apply()

    var protectionLevel: Int
        get() = prefs.getInt(KEY_PROTECTION_LEVEL, LEVEL_OFF)
        set(value) = prefs.edit().putInt(KEY_PROTECTION_LEVEL, value).apply()

    // Whether the first-run mode explainer has been shown.
    var isIntroShown: Boolean
        get() = prefs.getBoolean(KEY_INTRO_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_INTRO_SHOWN, value).apply()

    // Always on. The Settings toggle was removed because turning this off lets
    // Max mode's alarm clock switch off the user's Do Not Disturb / Bedtime
    // mode, which reads as a bug rather than a setting.
    val respectDnd: Boolean
        get() = true

    var dashboardOpenCount: Int
        get() = prefs.getInt(KEY_DASHBOARD_OPEN_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_DASHBOARD_OPEN_COUNT, value).apply()

    var lastReviewRequestOpen: Int
        get() = prefs.getInt(KEY_LAST_REVIEW_REQUEST_OPEN, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_REVIEW_REQUEST_OPEN, value).apply()

    // True once DozeOff has shown Android's notification prompt at least
    // once. Android stops showing that prompt after two refusals, and this is
    // how the Fix button knows to open the settings screen instead.
    var notificationPromptAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_PROMPT_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_PROMPT_ASKED, value).apply()

    // -----------------------------------------------------------------------
    // Phone setup checklist
    // -----------------------------------------------------------------------

    /**
     * What the user has told DozeOff about a step it can't check for itself:
     * [STEP_NOT_DONE], [STEP_SKIPPED], or the time they tapped "I've done
     * this". The time matters: a later restart miss or recorded stop outranks
     * an earlier confirmation.
     */
    fun getStepState(stepId: String): Long =
        prefs.getLong(KEY_STEP_PREFIX + stepId, STEP_NOT_DONE)

    fun setStepState(stepId: String, value: Long) =
        prefs.edit().putLong(KEY_STEP_PREFIX + stepId, value).apply()

    // -----------------------------------------------------------------------
    // Restart check: did DozeOff come back by itself after the phone restarted
    // -----------------------------------------------------------------------

    /** Android's boot counter the last time DozeOff was known to be running. */
    var lastAliveBoot: Int
        get() = prefs.getInt(KEY_LAST_ALIVE_BOOT, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_ALIVE_BOOT, value).apply()

    /** When DozeOff last handled Android's restart signal, or 0 if never. */
    var bootHandledAt: Long
        get() = prefs.getLong(KEY_BOOT_HANDLED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_BOOT_HANDLED_AT, value).apply()

    var bootHandledBoot: Int
        get() = prefs.getInt(KEY_BOOT_HANDLED_BOOT, 0)
        set(value) = prefs.edit().putInt(KEY_BOOT_HANDLED_BOOT, value).apply()

    /** When a restart was last found to have left DozeOff off, or 0. */
    var restartMissAt: Long
        get() = prefs.getLong(KEY_RESTART_MISS_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_RESTART_MISS_AT, value).apply()

    var restartMissBoot: Int
        get() = prefs.getInt(KEY_RESTART_MISS_BOOT, 0)
        set(value) = prefs.edit().putInt(KEY_RESTART_MISS_BOOT, value).apply()

    var restartMissDismissed: Boolean
        get() = prefs.getBoolean(KEY_RESTART_MISS_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_RESTART_MISS_DISMISSED, value).apply()

    // -----------------------------------------------------------------------
    // Stopped check: did the phone stop DozeOff
    // -----------------------------------------------------------------------

    /** Time of the newest stop record already looked at. */
    var lastExitSeen: Long
        get() = prefs.getLong(KEY_LAST_EXIT_SEEN, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_EXIT_SEEN, value).apply()

    /** What kind of stop the last one was, or empty if none is on record. */
    var stopAlertKind: String
        get() = prefs.getString(KEY_STOP_ALERT_KIND, "") ?: ""
        set(value) = prefs.edit().putString(KEY_STOP_ALERT_KIND, value).apply()

    var stopAlertAt: Long
        get() = prefs.getLong(KEY_STOP_ALERT_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_STOP_ALERT_AT, value).apply()

    /** Comma-separated ids of the checklist steps the last stop points at. */
    var stopAlertSteps: String
        get() = prefs.getString(KEY_STOP_ALERT_STEPS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_STOP_ALERT_STEPS, value).apply()

    var stopAlertDismissed: Boolean
        get() = prefs.getBoolean(KEY_STOP_ALERT_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_STOP_ALERT_DISMISSED, value).apply()
}
