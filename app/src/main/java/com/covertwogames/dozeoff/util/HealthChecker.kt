package com.covertwogames.dozeoff.util

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.covertwogames.dozeoff.service.DozeOffService

data class HealthStatus(
    val batteryOptimizationExempt: Boolean,
    val backgroundRestricted: Boolean,
    val notificationPermissionGranted: Boolean,
    val serviceRunning: Boolean
)

object HealthChecker {

    fun check(context: Context): HealthStatus {
        return HealthStatus(
            batteryOptimizationExempt = isBatteryOptimizationExempt(context),
            backgroundRestricted = isBackgroundRestricted(context),
            notificationPermissionGranted = isNotificationPermissionGranted(context),
            serviceRunning = isServiceRunning(context)
        )
    }

    fun isBatteryOptimizationExempt(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * True when the app's battery setting is Restricted, the harshest of
     * Android's three. Android 9 and later; older versions have no such
     * setting.
     */
    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return try {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .isBackgroundRestricted
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * Whether "Pause app activity if unused" is switched off for DozeOff.
     * Android 12 and later, where an app left unopened for a few months is
     * paused and loses its alarms. Returns null on older versions, where the
     * step doesn't apply.
     */
    fun isUnusedPauseOff(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            context.packageManager.isAutoRevokeWhitelisted
        } catch (e: Throwable) {
            null
        }
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                    .canScheduleExactAlarms()
            } catch (e: Throwable) {
                false
            }
        } else {
            // Pre-Android 12, exact alarms need no permission
            true
        }
    }

    fun isNotificationPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            // Pre-Android 13, notification permission is auto-granted
            // but user can still disable notifications in settings
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.areNotificationsEnabled()
        }
    }

    @Suppress("DEPRECATION")
    fun isServiceRunning(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (service in manager.getRunningServices(Integer.MAX_VALUE)) {
            if (DozeOffService::class.java.name == service.service.className) {
                return true
            }
        }
        return false
    }
}
