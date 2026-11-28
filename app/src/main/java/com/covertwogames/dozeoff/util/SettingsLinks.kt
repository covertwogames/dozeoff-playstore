package com.covertwogames.dozeoff.util

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * One place a setup step's button can lead. Every step carries a short list
 * of these, best first. Opening walks down the list until one works, so a
 * manufacturer screen that has been renamed or locked costs one fallback,
 * never a crash or a dead button.
 */
sealed class Link {
    /** A named screen inside a manufacturer's own app. */
    data class Screen(
        val packageName: String,
        val className: String,
        val extras: Map<String, String> = emptyMap()
    ) : Link()

    /** A manufacturer's own link, addressed by name. */
    data class Named(
        val action: String,
        val packageName: String? = null,
        val extras: Map<String, String> = emptyMap(),
        val intExtras: Map<String, Int> = emptyMap()
    ) : Link()

    /** A manufacturer app's front page. */
    data class App(val packageName: String) : Link()

    /** Android's "let this app run in the background" prompt. */
    object ExemptionPrompt : Link()

    /** Android's Alarms & reminders screen for DozeOff. */
    object AlarmAccess : Link()

    /** DozeOff's own App info page. */
    object AppInfo : Link()

    /** DozeOff's notification settings. */
    object NotificationSettings : Link()

    /** The front page of Settings. */
    object PlainSettings : Link()
}

object SettingsLinks {

    /** Stands for DozeOff's own package name in a link's extras. */
    const val OWN_PACKAGE = "{package}"

    /** Stands for DozeOff's own name in a link's extras. */
    const val OWN_LABEL = "{label}"

    /**
     * Opens the first link that works and returns true, or returns false if
     * none did. [logTag] names the step in the test log.
     */
    fun open(activity: Activity, logTag: String, links: List<Link>): Boolean {
        for (link in links) {
            val intent = buildIfAvailable(activity, link)
            if (intent == null) {
                TestLog.log(activity, "LINK $logTag ${describe(link)} -> not available")
                continue
            }
            try {
                activity.startActivity(intent)
                TestLog.log(activity, "LINK $logTag ${describe(link)} -> OPENED")
                return true
            } catch (e: Exception) {
                TestLog.log(
                    activity,
                    "LINK $logTag ${describe(link)} -> refused (${e.javaClass.simpleName})"
                )
            }
        }
        TestLog.log(activity, "LINK $logTag nothing opened")
        return false
    }

    /**
     * What to print on a step's button, from the first link that can be
     * offered on this phone, or null if none can (the step then has no
     * button). Saying where the button leads keeps the written steps right
     * even when a manufacturer's own screen isn't there and the button falls
     * back to App info or Settings.
     */
    fun buttonLabel(context: Context, links: List<Link>): String? {
        val first = links.firstOrNull { buildIfAvailable(context, it) != null } ?: return null
        return when (first) {
            Link.AppInfo -> "Open App info"
            Link.PlainSettings -> "Open Settings"
            else -> "Open"
        }
    }

    fun openAppInfo(activity: Activity, logTag: String): Boolean =
        open(activity, logTag, listOf(Link.AppInfo, Link.PlainSettings))

    fun openNotificationSettings(activity: Activity, logTag: String): Boolean =
        open(activity, logTag, listOf(Link.NotificationSettings, Link.AppInfo, Link.PlainSettings))

    /**
     * Builds the intent for a link, or returns null if the link can't be
     * offered. A manufacturer screen is only offered when it exists on this
     * phone and other apps are allowed to open it. Android's own screens are
     * always offered; starting them is still wrapped in a try by [open].
     */
    private fun buildIfAvailable(context: Context, link: Link): Intent? {
        val pm = context.packageManager
        val own = context.packageName
        return when (link) {
            is Link.Screen -> {
                val component = ComponentName(link.packageName, link.className)
                val info = try {
                    pm.getActivityInfo(component, 0)
                } catch (e: Throwable) {
                    return null
                }
                if (!info.exported || info.permission != null) return null
                Intent().apply {
                    this.component = component
                    putExtras(context, this, link.extras)
                }
            }

            is Link.Named -> {
                val intent = Intent(link.action).apply {
                    link.packageName?.let { setPackage(it) }
                    putExtras(context, this, link.extras)
                    for ((key, value) in link.intExtras) putExtra(key, value)
                }
                val matches = try {
                    pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                } catch (e: Throwable) {
                    return null
                }
                val target = matches.firstOrNull()?.activityInfo ?: return null
                if (!target.exported || target.permission != null) return null
                intent
            }

            is Link.App -> try {
                pm.getLaunchIntentForPackage(link.packageName)
            } catch (e: Throwable) {
                null
            }

            Link.ExemptionPrompt -> Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$own")
            )

            Link.AlarmAccess -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:$own")
                )
            } else null

            Link.AppInfo -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$own")
            )

            Link.NotificationSettings -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, own)
                }
            } else null

            Link.PlainSettings -> Intent(Settings.ACTION_SETTINGS)
        }
    }

    private fun putExtras(context: Context, intent: Intent, extras: Map<String, String>) {
        for ((key, raw) in extras) {
            val value = when (raw) {
                OWN_PACKAGE -> context.packageName
                OWN_LABEL -> try {
                    context.applicationInfo.loadLabel(context.packageManager).toString()
                } catch (e: Throwable) {
                    "DozeOff"
                }
                else -> raw
            }
            intent.putExtra(key, value)
        }
    }

    private fun describe(link: Link): String = when (link) {
        is Link.Screen -> "screen ${link.packageName}/${link.className}"
        is Link.Named -> "named ${link.action}"
        is Link.App -> "app ${link.packageName}"
        Link.ExemptionPrompt -> "exemption prompt"
        Link.AlarmAccess -> "alarms & reminders"
        Link.AppInfo -> "app info"
        Link.NotificationSettings -> "notification settings"
        Link.PlainSettings -> "settings"
    }
}
