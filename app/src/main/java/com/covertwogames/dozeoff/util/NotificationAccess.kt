package com.covertwogames.dozeoff.util

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Asks for the notification permission, falling back to DozeOff's notification
 * settings when Android won't show its prompt any more.
 *
 * Android stops showing the prompt after it has been refused twice. Asking
 * again then does nothing at all, which is why a Fix button wired straight to
 * the prompt can appear dead. Must be created while the activity is being
 * constructed, as a field, because that is when Android allows a result
 * handler to be registered.
 */
class NotificationAccess(
    private val activity: AppCompatActivity,
    private val onChanged: () -> Unit
) {

    private var launchedAt = 0L

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // An answer that comes back at once means Android never showed the
        // prompt. Open the settings screen instead.
        if (!granted && SystemClock.elapsedRealtime() - launchedAt < 600) {
            SettingsLinks.openNotificationSettings(activity, "notifications")
        }
        onChanged()
    }

    fun request() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            SettingsLinks.openNotificationSettings(activity, "notifications")
            return
        }
        val prefs = PrefsManager(activity)
        val promptWontShow = prefs.notificationPromptAsked &&
                !activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        if (promptWontShow) {
            SettingsLinks.openNotificationSettings(activity, "notifications")
            return
        }
        prefs.notificationPromptAsked = true
        launchedAt = SystemClock.elapsedRealtime()
        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
