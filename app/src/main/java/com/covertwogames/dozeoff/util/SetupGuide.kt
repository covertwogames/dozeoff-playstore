package com.covertwogames.dozeoff.util

import android.content.Context
import android.net.Uri
import android.os.Build

/** How a step on the Phone setup screen currently stands. */
enum class StepStatus {
    /** DozeOff asked Android and the setting is right. */
    CHECKED_OK,
    /** DozeOff asked Android and the setting is wrong. */
    CHECKED_BAD,
    /** DozeOff has seen it work: it started by itself after a restart. */
    PROVEN,
    /** Something went wrong after the user said this was done. */
    FAILED,
    /** The user tapped "I've done this". DozeOff can't check it. */
    CONFIRMED,
    /** The user couldn't find the setting on their phone. */
    SKIPPED,
    /** Not done yet. */
    PENDING
}

/**
 * One step on the Phone setup screen.
 *
 * [check] asks Android directly: true, false, or null when this phone gives
 * no answer, in which case the step falls back to "I've done this".
 *
 * [brand] marks a manufacturer's own setting, as opposed to one of Android's.
 * Brand steps get their own screen at the end of first-run setup.
 */
class SetupStep(
    val id: String,
    val title: String,
    val reason: String,
    val text: String,
    val links: List<Link> = emptyList(),
    val brand: Boolean = false,
    val provenByRestart: Boolean = false,
    val check: ((Context) -> Boolean?)? = null
)

class SetupSummary(
    val done: Int,
    val skipped: Int,
    val pending: Int
) {
    val total: Int get() = done + skipped + pending
    val allGood: Boolean get() = pending == 0
    val rowText: String
        get() = when {
            skipped == 0 -> "Phone setup: $done of $total done"
            pending == 0 -> "Phone setup: $done done, $skipped skipped"
            else -> "Phone setup: $done done, $skipped skipped, $pending to do"
        }
}

class SetupHeader(
    val title: String,
    /** Shown in amber: the honest warning for phones that can still stop DozeOff. */
    val warning: String?,
    /** Shown in grey: anything else worth knowing up front. */
    val notes: List<String>
)

/**
 * The Phone setup checklist: which steps this phone needs, and how each one
 * currently stands.
 *
 * A manufacturer step is only included when the maker documents, or several
 * independent reports show, that the phone's default setting stops an app
 * like DozeOff. Settings that only might help are left out.
 */
object SetupGuide {

    const val STEP_NOTIFICATIONS = "notifications"
    const val STEP_ALARMS = "alarms"
    const val STEP_BATTERY = "battery"
    const val STEP_UNUSED = "unused"

    private const val WARNING_CAN_STILL_STOP =
        "Your phone can still stop DozeOff in some cases. DozeOff will tell you if it does."

    private val EXEMPTION = listOf(Link.ExemptionPrompt, Link.AppInfo, Link.PlainSettings)
    private val APP_INFO = listOf(Link.AppInfo, Link.PlainSettings)
    private val SETTINGS = listOf(Link.PlainSettings)

    // -----------------------------------------------------------------------
    // Status
    // -----------------------------------------------------------------------

    /**
     * True when the newest evidence about this step is a restart that left
     * DozeOff off: later than the last good restart and later than the last
     * time the user said the step was done.
     */
    fun failedByRestart(context: Context, step: SetupStep): Boolean {
        if (!step.provenByRestart) return false
        val prefs = PrefsManager(context)
        val state = prefs.getStepState(step.id)
        val confirmedAt = if (state > 0L) state else 0L
        return OutcomeChecker.restartCurrentlyFailing(prefs) && prefs.restartMissAt > confirmedAt
    }

    fun statusOf(context: Context, step: SetupStep): StepStatus {
        val prefs = PrefsManager(context)
        val state = prefs.getStepState(step.id)
        val confirmedAt = if (state > 0L) state else 0L

        // What actually happened outranks everything else. If DozeOff didn't
        // come back after a restart, the step isn't working, whatever the
        // phone reports and whatever the user said earlier. Tapping "I've
        // done this" again clears it until the next restart has its say.
        if (failedByRestart(context, step)) return StepStatus.FAILED

        when (step.check?.invoke(context)) {
            true -> return StepStatus.CHECKED_OK
            false -> return StepStatus.CHECKED_BAD
            null -> {}
        }

        if (state == PrefsManager.STEP_SKIPPED) return StepStatus.SKIPPED

        if (confirmedAt > 0L) {
            // The phone stopped DozeOff after the user set this.
            val stopSteps = prefs.stopAlertSteps.split(',')
            if (prefs.stopAlertAt > confirmedAt && stopSteps.contains(step.id)) {
                return StepStatus.FAILED
            }
            // Proven only once the user has said it's done and DozeOff has
            // then been seen starting by itself.
            if (step.provenByRestart && OutcomeChecker.restartProven(prefs)) {
                return StepStatus.PROVEN
            }
            return StepStatus.CONFIRMED
        }
        return StepStatus.PENDING
    }

    /** True for a step that needs nothing more from the user. */
    fun isDone(status: StepStatus): Boolean =
        status == StepStatus.CHECKED_OK ||
                status == StepStatus.PROVEN ||
                status == StepStatus.CONFIRMED

    fun summary(context: Context): SetupSummary {
        var done = 0
        var skipped = 0
        var pending = 0
        for (step in steps(context)) {
            val status = statusOf(context, step)
            when {
                isDone(status) -> done++
                status == StepStatus.SKIPPED -> skipped++
                else -> pending++
            }
        }
        return SetupSummary(done, skipped, pending)
    }

    /**
     * The steps that let DozeOff start again after a restart. If there are
     * none on this phone, the battery step while it isn't done, because
     * Android holds back the restart signal from an app set to Restricted.
     * Otherwise nothing: there is no setting left to point at.
     */
    fun restartStepIds(context: Context): List<String> {
        val all = steps(context)
        val starts = all.filter { it.provenByRestart }.map { it.id }
        if (starts.isNotEmpty()) return starts
        val battery = all.firstOrNull { it.id == STEP_BATTERY } ?: return emptyList()
        return if (statusOf(context, battery) == StepStatus.CHECKED_OK) {
            emptyList()
        } else {
            listOf(STEP_BATTERY)
        }
    }

    /** The steps a recorded stop points back at. Most stops are answered by the message alone. */
    fun stepIdsFor(context: Context, kind: OutcomeChecker.StopKind): List<String> {
        val present = steps(context).map { it.id }.toSet()
        val wanted = when (kind) {
            OutcomeChecker.StopKind.OPPO_MANAGER -> listOf("oppo_background")
            else -> emptyList()
        }
        return wanted.filter { present.contains(it) }
    }

    /**
     * How to lock DozeOff in recent apps on this brand, or null where the
     * brand isn't known to clear apps that way. Only offered in a warning,
     * after DozeOff has actually been cleared.
     */
    fun lockHowTo(family: Family): String? = when (family) {
        Family.XIAOMI ->
            "Open your recent apps, press and hold DozeOff's card, and tap the padlock."
        Family.VIVO ->
            "Open your recent apps, tap the arrow or icon above DozeOff's card (or press " +
                    "and hold the card), and tap Lock."
        Family.OPPO ->
            "Open your recent apps, tap the menu on DozeOff's card, and tap Lock. The lock " +
                    "is lost when the phone restarts, so lock it again afterwards."
        Family.HONOR ->
            "Open your recent apps, press and hold DozeOff's card, and swipe down until a " +
                    "lock appears."
        Family.HUAWEI ->
            "Open your recent apps and swipe down on DozeOff's card until a lock appears."
        Family.TRANSSION ->
            "Open your recent apps, tap the down arrow on DozeOff's card, and tap the lock."
        else -> null
    }

    // -----------------------------------------------------------------------
    // Header and help link
    // -----------------------------------------------------------------------

    fun header(context: Context): SetupHeader {
        val device = DeviceInfo.get(context)
        val title = if (device.brandName.isEmpty()) {
            "Set up your phone"
        } else {
            "Set up your ${device.brandName} phone"
        }

        val warning = when (device.family) {
            Family.XIAOMI, Family.VIVO, Family.OPPO, Family.HUAWEI, Family.TRANSSION -> WARNING_CAN_STILL_STOP
            else -> if (device.hasDuraSpeed) WARNING_CAN_STILL_STOP else null
        }

        val notes = mutableListOf<String>()
        if (device.family == Family.HUAWEI) {
            if (device.isHarmonyNext) {
                notes.add("DozeOff isn't supported on HarmonyOS 5 and later.")
            }
            notes.add(
                "Most Huawei phones sold since 2019 have no Google services, so there are " +
                        "no Google push messages for DozeOff to help along. DozeOff can only " +
                        "help apps that keep their own connection, such as email apps."
            )
        }
        if (device.wordingMayDiffer) notes.add("Menu names may differ on your phone.")

        return SetupHeader(title, warning, notes)
    }

    /** This brand's page on dontkillmyapp.com, or the site's front page. */
    fun helpPage(context: Context): Uri {
        val device = DeviceInfo.get(context)
        val maker = (Build.MANUFACTURER ?: "").lowercase().trim()
        val brand = (Build.BRAND ?: "").lowercase().trim()
        val slug = when (device.family) {
            Family.SAMSUNG -> "samsung"
            Family.XIAOMI -> "xiaomi"
            Family.OPPO -> when (device.brandName) {
                "OnePlus" -> "oneplus"
                "realme" -> "realme"
                else -> "oppo"
            }
            Family.VIVO -> "vivo"
            Family.HUAWEI -> "huawei"
            Family.MOTOROLA -> "motorola"
            Family.PIXEL -> "google"
            Family.SONY -> "sony"
            Family.ASUS -> "asus"
            Family.NOKIA -> if (brand.contains("nokia")) "nokia" else "hmd-global"
            Family.LENOVO -> "lenovo"
            Family.TRANSSION -> if (device.brandName == "Tecno") "tecno" else ""
            Family.MEIZU -> "meizu"
            Family.ULEFONE -> "ulefone"
            Family.BLACKVIEW -> "blackview"
            Family.OTHER -> listOf("htc", "wiko", "unihertz")
                .firstOrNull { maker.contains(it) || brand.contains(it) } ?: ""
            else -> ""
        }
        return Uri.parse("https://dontkillmyapp.com/$slug")
    }

    // -----------------------------------------------------------------------
    // The steps
    // -----------------------------------------------------------------------

    /**
     * Android's own steps first, then the brand's. Most brands have none.
     */
    fun steps(context: Context): List<SetupStep> {
        val device = DeviceInfo.get(context)
        val list = mutableListOf<SetupStep>()

        list.add(notificationStep())
        alarmStep()?.let { list.add(it) }
        list.add(batteryStep(context))
        unusedStep()?.let { list.add(it) }

        when (device.family) {
            Family.XIAOMI -> {
                list.add(xiaomiAutostartStep())
                list.add(xiaomiBatteryStep(device))
            }
            Family.VIVO -> list.add(vivoAutostartStep())
            Family.OPPO -> list.add(oppoBackgroundStep())
            Family.HONOR -> list.add(honorAppLaunchStep())
            Family.HUAWEI -> list.add(huaweiAppLaunchStep())
            Family.ASUS -> list.add(asusAutostartStep())
            Family.TRANSSION -> list.add(transsionAutostartStep())
            Family.ZTE -> list.add(zteAppManagementStep())
            Family.MEIZU -> list.add(meizuBackgroundStep())
            else -> {}
        }

        // MediaTek's DuraSpeed can be on any brand's budget phones.
        if (device.hasDuraSpeed) list.add(duraSpeedStep(device.family))

        return list
    }

    // --- Android's own --------------------------------------------------------

    private fun notificationStep() = SetupStep(
        id = STEP_NOTIFICATIONS,
        title = "Notifications",
        reason = "Android needs a small status notification to keep DozeOff running.",
        text = "Allow notifications for DozeOff.",
        links = listOf(Link.NotificationSettings, Link.AppInfo, Link.PlainSettings),
        check = { HealthChecker.isNotificationPermissionGranted(it) }
    )

    private fun alarmStep(): SetupStep? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return SetupStep(
            id = STEP_ALARMS,
            title = "Alarms & reminders",
            reason = "DozeOff works by scheduling silent alarms.",
            text = "Turn on Alarms & reminders for DozeOff.",
            links = listOf(Link.AlarmAccess, Link.AppInfo, Link.PlainSettings),
            check = { HealthChecker.canScheduleExactAlarms(it) }
        )
    }

    private fun batteryStep(context: Context): SetupStep {
        val restricted = HealthChecker.isBackgroundRestricted(context)
        return SetupStep(
            id = STEP_BATTERY,
            title = "Battery: Unrestricted",
            reason = "Stops Android's battery optimizer from shutting DozeOff down.",
            // Android's prompt only appears while DozeOff isn't exempt, and
            // can't lift Restricted, so Restricted goes straight to App info.
            // Once the step is done the screen shows no button at all.
            text = if (restricted) {
                "Battery is set to Restricted, so Android blocks DozeOff from working in " +
                        "the background. In App info, tap Battery (or App battery usage) " +
                        "and choose Unrestricted."
            } else {
                "Tap Allow when Android asks. If App info opens instead, tap Battery (or " +
                        "App battery usage) and choose Unrestricted."
            },
            links = if (restricted) APP_INFO else EXEMPTION,
            check = {
                HealthChecker.isBatteryOptimizationExempt(it) &&
                        !HealthChecker.isBackgroundRestricted(it)
            }
        )
    }

    /** Android 12 and later only. */
    private fun unusedStep(): SetupStep? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        // Android 12 gave this switch a different name.
        val android12 = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        return SetupStep(
            id = STEP_UNUSED,
            title = if (android12) {
                "Remove permissions and free up space: off"
            } else {
                "Pause app activity if unused: off"
            },
            reason = "Android pauses apps that haven't been opened for a few months, and a " +
                    "paused app loses its alarms.",
            text = if (android12) {
                "In App info, turn off Remove permissions and free up space."
            } else {
                "In App info, turn off Pause app activity if unused. On some phones it " +
                        "says Manage app if unused."
            },
            links = APP_INFO,
            check = { HealthChecker.isUnusedPauseOff(it) }
        )
    }

    // --- Xiaomi, Redmi, POCO --------------------------------------------------

    /**
     * Xiaomi's Autostart switch, read through a call that isn't part of
     * Android's public interface: true for on, false for off, null when the
     * phone gives no clear answer. Null makes the step fall back to "I've
     * done this", so nothing breaks if the call ever stops working.
     */
    fun xiaomiAutostart(context: Context): Boolean? {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) ?: return null
            val method = appOps.javaClass.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            when (method.invoke(appOps, 10008, android.os.Process.myUid(), context.packageName)) {
                0 -> true
                1 -> false
                else -> null
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun xiaomiAutostartStep() = SetupStep(
        id = "xiaomi_autostart",
        title = "Autostart",
        reason = "Xiaomi phones don't let new apps start by themselves, so without this " +
                "DozeOff can't come back after a restart.",
        text = "Find DozeOff and turn on Autostart. If DozeOff's App info opens instead, " +
                "tap Autostart (on some phones: App permissions, then Background autostart) " +
                "and turn it on.",
        links = listOf(
            Link.Named(
                action = "miui.intent.action.OP_AUTO_START",
                packageName = DeviceInfo.PKG_XIAOMI_SECURITY,
                extras = mapOf("extra_pkgname" to SettingsLinks.OWN_PACKAGE)
            ),
            Link.Screen(
                DeviceInfo.PKG_XIAOMI_SECURITY,
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            ),
            Link.AppInfo,
            Link.PlainSettings
        ),
        brand = true,
        provenByRestart = true,
        check = { xiaomiAutostart(it) }
    )

    private fun xiaomiBatteryStep(device: DeviceInfo): SetupStep {
        // Xiaomi renamed this entry twice.
        val entry = when (device.xiaomiOsVersion) {
            0, 1 -> "Battery saver"
            2 -> "Battery saver (on some phones: Battery)"
            else -> "Power (on some phones: Battery)"
        }
        return SetupStep(
            id = "xiaomi_battery",
            title = "Battery: No restrictions",
            reason = "Xiaomi has its own battery limit for each app, separate from Android's, " +
                    "and it limits background apps by default.",
            text = "Choose No restrictions. If DozeOff's App info opens instead, tap $entry " +
                    "and choose No restrictions.",
            links = listOf(
                Link.Screen(
                    DeviceInfo.PKG_XIAOMI_POWER,
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                    mapOf(
                        "package_name" to SettingsLinks.OWN_PACKAGE,
                        "package_label" to SettingsLinks.OWN_LABEL
                    )
                ),
                Link.AppInfo,
                Link.PlainSettings
            ),
            brand = true
        )
    }

    // --- vivo, iQOO -------------------------------------------------------------

    /**
     * vivo's own Autostart record for DozeOff: true for allowed, false for
     * blocked, null when vivo won't let an ordinary app read it, which is
     * what current reports say.
     */
    fun vivoAutostart(context: Context): Boolean? {
        return try {
            val uri = Uri.parse(
                "content://com.vivo.permissionmanager.provider.permission/bg_start_up_apps"
            )
            context.contentResolver.query(
                uri, arrayOf("currentstate"), "pkgname = ?", arrayOf(context.packageName), null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                when (cursor.getInt(0)) {
                    0 -> true
                    1 -> false
                    else -> null
                }
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun vivoAutostartStep() = SetupStep(
        id = "vivo_autostart",
        title = "Autostart",
        reason = "vivo phones don't let new apps start by themselves, so without this " +
                "DozeOff can't come back after a restart.",
        text = "Turn on Autostart for DozeOff, and Associated startup if your phone shows " +
                "it. If Settings opens instead, search for Autostart.",
        links = listOf(
            Link.Named(
                action = "permission.intent.action.softPermissionDetail",
                extras = mapOf("packagename" to SettingsLinks.OWN_PACKAGE)
            ),
            Link.Named(action = "com.iqoo.secure.BGSTARTUPMANAGER"),
            Link.PlainSettings
        ),
        brand = true,
        provenByRestart = true,
        check = { vivoAutostart(it) }
    )

    // --- OPPO, realme, OnePlus ------------------------------------------------

    private fun oppoBackgroundStep() = SetupStep(
        id = "oppo_background",
        title = "Background activity",
        reason = "On these phones the default, Smart mode, can stop DozeOff even with the " +
                "battery step done.",
        text = "In App info, tap Battery usage. If you see three choices, pick Allow " +
                "background activity, not Smart mode. If you see switches instead, turn on " +
                "Allow background activity, Allow foreground activity and Allow auto launch.",
        links = APP_INFO,
        brand = true
    )

    // --- Honor and Huawei -------------------------------------------------------

    private fun honorAppLaunchStep() = SetupStep(
        id = "honor_app_launch",
        title = "App launch",
        reason = "Left on automatic, Honor phones may not let DozeOff start again after a " +
                "restart.",
        text = "Find DozeOff and turn off its switch, then turn on every switch in the box " +
                "that appears. If Settings opens instead, search for App launch.",
        links = listOf(
            Link.Screen(
                DeviceInfo.PKG_HONOR_MANAGER,
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            Link.PlainSettings
        ),
        brand = true,
        provenByRestart = true
    )

    private fun huaweiAppLaunchStep() = SetupStep(
        id = "huawei_app_launch",
        title = "App launch",
        reason = "Huawei says an app that isn't allowed to run in the background can't " +
                "schedule alarms.",
        text = "Search Settings for App launch (on some phones: App launch management). " +
                "Find DozeOff and turn off its switch. In the box that appears, turn on " +
                "Auto-launch, Secondary launch and Run in background.",
        links = SETTINGS,
        brand = true,
        provenByRestart = true
    )

    // --- Others with one documented setting --------------------------------------

    private fun asusAutostartStep() = SetupStep(
        id = "asus_autostart",
        title = "Auto-start Manager",
        reason = "ASUS says denying auto-start can delay an app's notifications.",
        text = "Allow DozeOff. If Settings opens instead, go to Battery > Auto-start Manager.",
        links = listOf(
            Link.Screen(
                DeviceInfo.PKG_ASUS_MANAGER,
                "com.asus.mobilemanager.autostart.AutoStartActivity"
            ),
            Link.PlainSettings
        ),
        brand = true,
        provenByRestart = true
    )

    private fun transsionAutostartStep() = SetupStep(
        id = "transsion_autostart",
        title = "Auto-start",
        reason = "These phones stop apps from starting by themselves unless you allow it.",
        text = "Turn on DozeOff. If Phone Master opens instead, go to Toolbox > Auto-start " +
                "management. On some Infinix phones it's under Settings > App management > " +
                "Auto-start management.",
        links = listOf(
            Link.Screen(
                DeviceInfo.PKG_TRANSSION_MASTER,
                "com.cyin.himgr.autostart.AutoStartActivity"
            ),
            Link.App(DeviceInfo.PKG_TRANSSION_MASTER),
            Link.PlainSettings
        ),
        brand = true,
        provenByRestart = true
    )

    private fun zteAppManagementStep() = SetupStep(
        id = "zte_app_management",
        title = "App Management",
        reason = "Left on AI Control, your phone decides which apps may work in the background.",
        text = "Go to Battery > App Management, turn off AI Control, choose Manual " +
                "Management, and set DozeOff's Background Work to Allow. On RedMagic: Apps " +
                "AI-control > Allowed.",
        links = SETTINGS,
        brand = true
    )

    private fun meizuBackgroundStep() = SetupStep(
        id = "meizu_background",
        title = "Run in background",
        reason = "Meizu's Security app decides which apps may run in the background.",
        text = "Allow DozeOff to run in the background. If Settings opens instead, open the " +
                "Security app and go to Run in background.",
        links = listOf(
            Link.Named(
                action = "com.meizu.safe.security.SHOW_APPSEC",
                extras = mapOf("packageName" to SettingsLinks.OWN_PACKAGE)
            ),
            Link.PlainSettings
        ),
        brand = true
    )

    private fun duraSpeedStep(family: Family) = SetupStep(
        id = "duraspeed",
        title = if (family == Family.MOTOROLA) "Background APP management" else "DuraSpeed",
        reason = "It slows or stops background apps to speed up the one on screen.",
        text = if (family == Family.MOTOROLA) {
            "Go to System > Performance > Background APP management, and turn DozeOff on."
        } else {
            "Search Settings for DuraSpeed and turn it off, or allow DozeOff in it."
        },
        links = SETTINGS,
        brand = true,
        // Off is a clear answer. On could still be fine, if DozeOff is allowed
        // inside it, and that can't be read, so on falls back to "I've done this".
        check = { if (DeviceInfo.readDuraSpeedSwitch(it) == false) true else null }
    )

    /** Samsung's "Sleeping apps" list (Samsung's documented link), for the sleep warning. */
    fun samsungSleepLinks(): List<Link> = listOf(
        Link.Named(
            action = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY",
            packageName = DeviceInfo.PKG_SAMSUNG_CARE,
            intExtras = mapOf("activity_type" to 0)
        ),
        Link.PlainSettings
    )
}
