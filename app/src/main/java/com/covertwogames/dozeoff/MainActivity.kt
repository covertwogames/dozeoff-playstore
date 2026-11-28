package com.covertwogames.dozeoff

import android.app.AlarmManager
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.covertwogames.dozeoff.databinding.ActivityMainBinding
import com.covertwogames.dozeoff.receiver.HeartbeatReceiver
import com.covertwogames.dozeoff.service.DozeOffService
import com.covertwogames.dozeoff.util.*
import com.google.android.play.core.review.ReviewManagerFactory

class MainActivity : AppCompatActivity() {

    companion object {
        // How late a pulse can be and still count as proof the alarm chain is
        // running.
        private const val PULSE_FRESH_GRACE_MINUTES = 5

        private const val KEY_WAITING_FOR_ALARM_PERMISSION = "waitingForAlarmPermission"
        private const val KEY_PENDING_LEVEL = "pendingLevel"
        private const val KEY_WAITING_FOR_ALARM_FIX = "waitingForAlarmFix"
        private const val KEY_INTRO_PAGE = "introPage"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefsManager: PrefsManager
    private var billingManager: BillingManager? = null
    private var isUpdatingToggle = false
    private var waitingForAlarmPermission = false
    private var pendingLevel = PrefsManager.LEVEL_MAX

    // True while protection is on but Android won't let DozeOff schedule exact
    // alarms. Refreshed by refreshDashboard and read by the status ? button.
    private var alarmsBlocked = false

    // Set when the user taps Fix on the alarms-blocked dialog, so onResume knows
    // to re-arm the chain on return. Kept separate from waitingForAlarmPermission,
    // which belongs to mode switching and would change the level or revert the
    // toggle on return.
    private var waitingForAlarmFix = false

    // The first-run explainer, while it is on screen.
    private var introDialog: Dialog? = null

    // The warning currently shown at the top of the dashboard, if any.
    private var currentAlert: OutcomeChecker.Alert? = null

    // What Android has just said about the charger, until the next regular
    // refresh. The battery status the dashboard would otherwise read can lag a
    // moment behind the plugged-in and unplugged broadcasts.
    private var chargerOverride: Boolean? = null

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            chargerOverride = null
            refreshDashboard()
            refreshHandler.postDelayed(this, 15000)
        }
    }

    // Charger plugged in or pulled out while the dashboard is on screen.
    private val chargerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            chargerOverride = when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED -> true
                Intent.ACTION_POWER_DISCONNECTED -> false
                else -> return
            }
            refreshDashboard()
        }
    }
    private var chargerReceiverRegistered = false

    private val notificationAccess = NotificationAccess(this) { refreshDashboard() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefsManager = PrefsManager(this)

        // A switch of mode that was waiting on the Alarms & reminders screen
        // when the screen was rotated.
        savedInstanceState?.let {
            waitingForAlarmPermission = it.getBoolean(KEY_WAITING_FOR_ALARM_PERMISSION, false)
            pendingLevel = it.getInt(KEY_PENDING_LEVEL, PrefsManager.LEVEL_MAX)
            waitingForAlarmFix = it.getBoolean(KEY_WAITING_FOR_ALARM_FIX, false)
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToggle()
        setupHealthChecks()
        setupTipButtons()
        setupSettings()

        billingManager = BillingManager(
            activity = this,
            onPurchaseComplete = { label ->
                runOnUiThread {
                    Toast.makeText(this, "Thank you for the $label! ❤️", Toast.LENGTH_LONG).show()
                }
            },
            onError = { message ->
                runOnUiThread {
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            }
        )
        billingManager?.initialize()

        refreshDashboard()

        // Track dashboard opens and request review at appropriate intervals
        val openCount = prefsManager.dashboardOpenCount + 1
        prefsManager.dashboardOpenCount = openCount
        val lastRequest = prefsManager.lastReviewRequestOpen
        if (openCount >= 20 && (lastRequest == 0 || openCount - lastRequest >= 50)) {
            prefsManager.lastReviewRequestOpen = openCount
            requestInAppReview()
        }

        // First run after onboarding: show the mode explainer once. Onboarding
        // activates Max directly, so the user never taps the button and would
        // otherwise never learn the modes exist. It is only marked as shown
        // when the user finishes it, so a rotation part-way through brings it
        // back on the same page.
        if (prefsManager.protectionLevel == PrefsManager.LEVEL_MAX &&
            !prefsManager.isIntroShown) {
            introDialog = IntroDialog.show(
                this,
                savedInstanceState?.getInt(KEY_INTRO_PAGE, 0) ?: 0
            ) {
                prefsManager.isIntroShown = true
                introDialog = null
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_WAITING_FOR_ALARM_PERMISSION, waitingForAlarmPermission)
        outState.putInt(KEY_PENDING_LEVEL, pendingLevel)
        outState.putBoolean(KEY_WAITING_FOR_ALARM_FIX, waitingForAlarmFix)
        if (introDialog != null) outState.putInt(KEY_INTRO_PAGE, IntroDialog.currentPage)
    }

    override fun onResume() {
        super.onResume()

        // See how the phone has treated DozeOff since it was last open. This
        // runs before anything below restarts protection, so it sees the
        // state the phone left things in.
        try {
            OutcomeChecker.onAppOpened(this)
        } catch (e: Exception) {
            // The checks must never get in the way of the dashboard.
        }

        // Check if returning from alarm permission settings
        if (waitingForAlarmPermission) {
            waitingForAlarmPermission = false
            if (canScheduleExactAlarms()) {
                setProtectionLevel(pendingLevel)
            } else {
                // Permission denied — revert to previous level
                Toast.makeText(
                    this,
                    "Alarm permission is required for DozeOff to work",
                    Toast.LENGTH_SHORT
                ).show()
                revertToggle()
            }
        }

        // Returning from the alarms-blocked Fix. If the permission is now
        // there, restore protection straight away rather than waiting for the
        // safety alarm. Turning the permission off stops the whole app, so the
        // service may be gone too: restart it if so, otherwise just re-arm the
        // chain.
        if (waitingForAlarmFix) {
            waitingForAlarmFix = false
            if (prefsManager.protectionLevel != PrefsManager.LEVEL_OFF &&
                canScheduleExactAlarms()
            ) {
                if (HealthChecker.isServiceRunning(this)) {
                    HeartbeatReceiver.scheduleNextPulse(this)
                } else {
                    startDozeOffService()
                }
            }
        }

        if (!chargerReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(chargerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(chargerReceiver, filter)
            }
            chargerReceiverRegistered = true
        }

        chargerOverride = null
        refreshDashboard()
        refreshSetupRow()
        refreshHandler.postDelayed(refreshRunnable, 15000)
    }

    override fun onPause() {
        super.onPause()
        refreshHandler.removeCallbacks(refreshRunnable)
        if (chargerReceiverRegistered) {
            try { unregisterReceiver(chargerReceiver) } catch (e: Exception) { /* already gone */ }
            chargerReceiverRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        billingManager?.destroy()
        refreshHandler.removeCallbacks(refreshRunnable)
        // The explainer belongs to this screen. Take it down with it, so a
        // rotation doesn't leave a dialog attached to a screen that is gone.
        introDialog?.dismiss()
        introDialog = null
    }

    // -----------------------------------------------------------------------
    // Alarm permission helper
    // -----------------------------------------------------------------------
    private fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
            alarmManager.canScheduleExactAlarms()
        } else {
            // Pre-Android 12, no permission needed
            true
        }
    }

    private fun requestAlarmPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            waitingForAlarmPermission = true
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (e: Exception) {
                // This phone has no Alarms & reminders screen to open. Put
                // the toggle back and tell the user where to look.
                waitingForAlarmPermission = false
                revertToggle()
                com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle("Alarms are blocked")
                    .setMessage(
                        "DozeOff needs permission to schedule alarms, and your phone " +
                        "didn't open the screen for it.\n\n" +
                        "Open Settings, find DozeOff under Apps, and allow Alarms & " +
                        "reminders. Then come back and choose a mode again."
                    )
                    .setPositiveButton("OK", null)
                    .create()
                    .show()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Three-state toggle: Off / On / Max
    // -----------------------------------------------------------------------
    private fun setupToggle() {
        binding.toggleProtection.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            if (isUpdatingToggle) return@addOnButtonCheckedListener

            // Switching is silent. The first-run explainer covers both modes.
            when (checkedId) {
                R.id.btnOff -> setProtectionLevel(PrefsManager.LEVEL_OFF)
                R.id.btnOn -> activateIfPermitted(PrefsManager.LEVEL_BALANCED)
                R.id.btnMax -> activateIfPermitted(PrefsManager.LEVEL_MAX)
            }
        }

        binding.btnDndInfo.setOnClickListener {
            if (alarmsBlocked) showAlarmsBlockedDialog() else showDndInfoDialog()
        }
    }

    /**
     * Both modes need exact alarms now: Max uses an alarm clock, Balanced uses
     * an exact allow-while-idle wake-up. So the permission gate applies to
     * either, not just Max.
     */
    private fun activateIfPermitted(level: Int) {
        if (canScheduleExactAlarms()) {
            setProtectionLevel(level)
        } else {
            pendingLevel = level
            requestAlarmPermission()
        }
    }

    private fun setProtectionLevel(level: Int) {
        val previousLevel = prefsManager.protectionLevel
        prefsManager.protectionLevel = level
        prefsManager.isEnabled = level != PrefsManager.LEVEL_OFF

        when (level) {
            PrefsManager.LEVEL_OFF -> {
                // Cancel here as well as in the service's cleanup. If the
                // service has already died, stopping it runs no cleanup, and
                // the alarms would otherwise go on firing.
                HeartbeatReceiver.cancelPulses(this)
                stopDozeOffService()
            }
            PrefsManager.LEVEL_BALANCED, PrefsManager.LEVEL_MAX -> {
                if (previousLevel == PrefsManager.LEVEL_OFF) {
                    startDozeOffService()
                } else {
                    // Sets the new mode's alarm, then clears the old mode's.
                    HeartbeatReceiver.scheduleNextPulse(this)
                }
            }
        }

        refreshDashboard()
    }

    private fun revertToggle() {
        isUpdatingToggle = true
        when (prefsManager.protectionLevel) {
            PrefsManager.LEVEL_OFF -> binding.toggleProtection.check(R.id.btnOff)
            PrefsManager.LEVEL_BALANCED -> binding.toggleProtection.check(R.id.btnOn)
            PrefsManager.LEVEL_MAX -> binding.toggleProtection.check(R.id.btnMax)
        }
        isUpdatingToggle = false
    }


    // -----------------------------------------------------------------------
    // Health checks
    // -----------------------------------------------------------------------
    private fun setupHealthChecks() {
        binding.btnFixBattery.setOnClickListener {
            if (HealthChecker.isBackgroundRestricted(this)) {
                showBatteryRestrictedDialog()
            } else if (prefsManager.isBatteryStepCompleted &&
                !HealthChecker.isBatteryOptimizationExempt(this)) {
                showBatteryInfoDialog()
            } else {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                    prefsManager.isBatteryStepCompleted = true
                } catch (e: Exception) {
                    Toast.makeText(
                        this,
                        "Please open Settings > Apps > DozeOff > Battery and select Unrestricted",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        // Android's prompt first. Once Android has stopped showing it, this
        // opens DozeOff's notification settings instead.
        binding.btnFixNotification.setOnClickListener {
            notificationAccess.request()
        }

        val openSetup = View.OnClickListener {
            startActivity(Intent(this, PhoneSetupActivity::class.java))
        }
        binding.btnSetup.setOnClickListener(openSetup)
        binding.healthSetup.setOnClickListener(openSetup)

        binding.btnFixService.setOnClickListener {
            // Restart the service without changing the selected mode. Forcing a
            // level here would silently demote a Max user to Balanced.
            if (prefsManager.protectionLevel == PrefsManager.LEVEL_OFF) {
                prefsManager.protectionLevel = PrefsManager.LEVEL_MAX
            }
            prefsManager.isEnabled = true
            startDozeOffService()
            refreshDashboard()
        }

        binding.btnLateHelp.setOnClickListener {
            startActivity(Intent(this, LateHelpActivity::class.java))
        }

        binding.btnAlertAction.setOnClickListener {
            val alert = currentAlert ?: return@setOnClickListener
            when (alert.kind) {
                OutcomeChecker.Alert.Kind.SAMSUNG_SLEEP -> {
                    SettingsLinks.open(this, "samsung_sleep", SetupGuide.samsungSleepLinks())
                }
                else -> {
                    startActivity(
                        Intent(this, PhoneSetupActivity::class.java).apply {
                            putStringArrayListExtra(
                                PhoneSetupActivity.EXTRA_FOCUS_STEPS,
                                ArrayList(alert.focusSteps)
                            )
                        }
                    )
                }
            }
        }

        binding.btnAlertDismiss.setOnClickListener {
            val alert = currentAlert ?: return@setOnClickListener
            OutcomeChecker.dismiss(this, alert.kind)
            refreshDashboard()
        }
    }

    private fun setupTipButtons() {
        binding.btnTipCoffee.setOnClickListener {
            billingManager?.launchPurchase(BillingManager.PRODUCT_COFFEE)
        }
        binding.btnTipLunch.setOnClickListener {
            billingManager?.launchPurchase(BillingManager.PRODUCT_LUNCH)
        }
        binding.btnTipHighFive.setOnClickListener {
            billingManager?.launchPurchase(BillingManager.PRODUCT_HIGH_FIVE)
        }
    }

    private fun setupSettings() {
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    // -----------------------------------------------------------------------
    // Dashboard refresh
    // -----------------------------------------------------------------------
    private fun refreshDashboard() {
        val health = HealthChecker.check(this)
        val level = prefsManager.protectionLevel

        isUpdatingToggle = true
        when (level) {
            PrefsManager.LEVEL_OFF -> binding.toggleProtection.check(R.id.btnOff)
            PrefsManager.LEVEL_BALANCED -> binding.toggleProtection.check(R.id.btnOn)
            PrefsManager.LEVEL_MAX -> binding.toggleProtection.check(R.id.btnMax)
        }
        isUpdatingToggle = false

        // Blocked takes precedence. If Android won't allow exact alarms,
        // nothing is scheduled in either mode, so protection is not working
        // whatever else the dashboard would otherwise say.
        alarmsBlocked = level != PrefsManager.LEVEL_OFF && !canScheduleExactAlarms()

        val pluggedIn = level != PrefsManager.LEVEL_OFF &&
                (chargerOverride ?: HeartbeatReceiver.isPluggedIn(this))

        // The alarm chain lives in Android, not in the service, so it can go
        // on protecting after the service has died. A recent pulse proves it
        // is still running. This can only ever upgrade the status, never
        // downgrade it: a pulse can arrive late on phones that delay alarms
        // while protection is still in place. While paused or charging the
        // chain ticks every 30 minutes, and the window follows that.
        val lastPulse = prefsManager.lastPulseTime
        val sinceLastPulse = System.currentTimeMillis() - lastPulse
        val pulseFreshWindowMs = HeartbeatReceiver.currentPeriodMs(this, chargerOverride) +
                PULSE_FRESH_GRACE_MINUTES * 60 * 1000L
        val pulseFresh = lastPulse > 0 && sinceLastPulse in 0..pulseFreshWindowMs
        val protecting = health.serviceRunning || pulseFresh
        var showChargingLine = false

        if (alarmsBlocked) {
            binding.statusIcon.setColorFilter(getColor(R.color.warning))
            binding.statusText.text = "Protection Not Working"
            binding.statusText.setTextColor(getColor(R.color.warning))
            binding.btnDndInfo.visibility = View.VISIBLE
        } else if (level != PrefsManager.LEVEL_OFF && protecting) {
            val pausedForDnd = HeartbeatReceiver.isPausedForDnd(this)
            if (pausedForDnd || pluggedIn) {
                binding.statusIcon.setColorFilter(getColor(R.color.success))
                binding.statusText.text = "Protection Paused"
                binding.statusText.setTextColor(getColor(R.color.warning))
                // The ? explains the Do Not Disturb pause. The charging pause
                // is explained by the line under the status.
                binding.btnDndInfo.visibility = if (pausedForDnd) View.VISIBLE else View.GONE
                showChargingLine = pluggedIn
            } else {
                binding.statusIcon.setColorFilter(getColor(R.color.success))
                binding.statusText.text = if (level == PrefsManager.LEVEL_MAX) {
                    "Max Protection Active"
                } else {
                    "Balanced Protection Active"
                }
                binding.statusText.setTextColor(getColor(R.color.success))
                binding.btnDndInfo.visibility = View.GONE
            }
        } else {
            binding.statusIcon.setColorFilter(getColor(R.color.error))
            binding.statusText.text = "Protection Inactive"
            binding.statusText.setTextColor(getColor(R.color.error))
            binding.btnDndInfo.visibility = View.GONE
        }
        binding.chargingText.visibility = if (showChargingLine) View.VISIBLE else View.GONE

        if (lastPulse > 0) {
            val elapsed = System.currentTimeMillis() - lastPulse
            val minutesAgo = elapsed / 60000
            val pulseTimeText = when {
                minutesAgo < 1 -> "just now"
                minutesAgo == 1L -> "1 minute ago"
                minutesAgo < 60 -> "$minutesAgo minutes ago"
                else -> "${minutesAgo / 60} hours ago"
            }
            binding.lastPulseText.text = "Last pulse: $pulseTimeText"
        } else {
            binding.lastPulseText.text = if (level != PrefsManager.LEVEL_OFF) "Starting up..." else "Disabled"
        }

        // The warning card.
        val alert = try {
            OutcomeChecker.currentAlert(this)
        } catch (e: Exception) {
            null
        }
        currentAlert = alert
        if (alert != null) {
            binding.alertCard.visibility = View.VISIBLE
            binding.alertText.text = alert.text
            binding.btnAlertAction.text = alert.actionLabel ?: ""
            binding.btnAlertAction.visibility =
                if (alert.actionLabel != null) View.VISIBLE else View.GONE
            binding.btnAlertDismiss.visibility = if (alert.canDismiss) View.VISIBLE else View.GONE
        } else {
            binding.alertCard.visibility = View.GONE
        }

        if (health.backgroundRestricted) {
            // The harshest of Android's three battery settings.
            binding.iconBattery.setImageResource(R.drawable.ic_warning)
            binding.iconBattery.setColorFilter(getColor(R.color.error))
            binding.textBattery.text = "Battery: Restricted"
            binding.btnFixBattery.text = "Fix"
            binding.btnFixBattery.visibility = View.VISIBLE
        } else if (health.batteryOptimizationExempt) {
            binding.iconBattery.setImageResource(R.drawable.ic_check_circle)
            binding.iconBattery.setColorFilter(getColor(R.color.success))
            binding.textBattery.text = "Battery: Unrestricted"
            binding.btnFixBattery.visibility = View.GONE
        } else if (prefsManager.isBatteryStepCompleted) {
            binding.iconBattery.setImageResource(R.drawable.ic_check_circle)
            binding.iconBattery.setColorFilter(getColor(R.color.warning))
            binding.textBattery.text = "Battery: Limited"
            binding.btnFixBattery.text = "Info"
            binding.btnFixBattery.visibility = View.VISIBLE
        } else {
            binding.iconBattery.setImageResource(R.drawable.ic_warning)
            binding.iconBattery.setColorFilter(getColor(R.color.warning))
            binding.textBattery.text = "Battery: Not configured"
            binding.btnFixBattery.text = "Fix"
            binding.btnFixBattery.visibility = View.VISIBLE
        }

        updateHealthItem(
            health.notificationPermissionGranted,
            binding.iconNotification,
            binding.textNotification,
            binding.btnFixNotification,
            "Notifications: Allowed",
            "Notifications: Not allowed"
        )

        updateHealthItem(
            health.serviceRunning,
            binding.iconService,
            binding.textService,
            binding.btnFixService,
            "Background service: Running",
            "Background service: Stopped"
        )

        billingManager?.getFormattedPrice(BillingManager.PRODUCT_COFFEE)?.let {
            binding.btnTipCoffee.text = "☕ $it"
        }
        billingManager?.getFormattedPrice(BillingManager.PRODUCT_LUNCH)?.let {
            binding.btnTipLunch.text = "🍕 $it"
        }
        billingManager?.getFormattedPrice(BillingManager.PRODUCT_HIGH_FIVE)?.let {
            binding.btnTipHighFive.text = "🙌 $it"
        }
    }

    /**
     * The Phone setup row. Refreshed when the dashboard comes back on screen
     * rather than on the 15-second tick, because working it out asks the
     * phone several questions and none of the answers change while the user
     * is just looking at the dashboard.
     */
    private fun refreshSetupRow() {
        val summary = try {
            SetupGuide.summary(this)
        } catch (e: Exception) {
            return
        }
        binding.textSetup.text = summary.rowText
        if (summary.allGood) {
            binding.iconSetup.setImageResource(R.drawable.ic_check_circle)
            binding.iconSetup.setColorFilter(getColor(R.color.success))
            binding.btnSetup.text = "View"
        } else {
            binding.iconSetup.setImageResource(R.drawable.ic_warning)
            binding.iconSetup.setColorFilter(getColor(R.color.warning))
            binding.btnSetup.text = "Open"
        }
    }

    private fun updateHealthItem(
        isGood: Boolean,
        icon: android.widget.ImageView,
        text: android.widget.TextView,
        fixButton: android.widget.TextView,
        goodText: String,
        badText: String
    ) {
        if (isGood) {
            icon.setImageResource(R.drawable.ic_check_circle)
            icon.setColorFilter(getColor(R.color.success))
            text.text = goodText
            fixButton.visibility = View.GONE
        } else {
            icon.setImageResource(R.drawable.ic_warning)
            icon.setColorFilter(getColor(R.color.warning))
            text.text = badText
            fixButton.visibility = View.VISIBLE
        }
    }

    private fun startDozeOffService() {
        val intent = Intent(this, DozeOffService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopDozeOffService() {
        stopService(Intent(this, DozeOffService::class.java))
    }

    private fun requestInAppReview() {
        try {
            val reviewManager = ReviewManagerFactory.create(this)
            val request = reviewManager.requestReviewFlow()
            request.addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    reviewManager.launchReviewFlow(this, task.result)
                }
            }
        } catch (e: Exception) {
            // Play Services unavailable — silently skip
        }
    }

    private fun showBatteryRestrictedDialog() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Battery is set to Restricted")
            .setMessage(
                "With this setting Android blocks DozeOff from working in the " +
                "background, so it can't keep your phone out of Doze. Open App " +
                "Info, tap Battery, and choose Unrestricted."
            )
            .setPositiveButton("Open App Info") { _, _ ->
                if (!SettingsLinks.openAppInfo(this, "battery_restricted")) {
                    Toast.makeText(
                        this,
                        "Please open Settings > Apps > DozeOff > Battery and select Unrestricted",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Dismiss", null)
            .create()
            .show()
    }

    private fun showBatteryInfoDialog() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Battery Access is Limited")
            .setMessage(
                "DozeOff has background access to your phone, but it's set to " +
                "\"Optimized\" mode which may limit functionality in some cases.\n\n" +
                "For best results, open the App Info page below, find the battery " +
                "settings, and set DozeOff to \"Unrestricted.\""
            )
            .setPositiveButton("Open App Info") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    Toast.makeText(
                        this,
                        "Please open Settings > Apps > DozeOff > Battery and select Unrestricted",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Dismiss", null)
            .create()
            .show()
    }

    private fun showAlarmsBlockedDialog() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Alarms are blocked")
            .setMessage(
                "DozeOff needs permission to schedule alarms to keep your " +
                "notifications on time, and Android isn't currently allowing " +
                "it. Some phones reset this setting on their own.\n\n" +
                "Tap Fix and turn on Alarms & reminders, then come back to DozeOff."
            )
            .setPositiveButton("Fix") { _, _ -> openAlarmSettingsForFix() }
            .setNegativeButton("Not now", null)
            .create()
            .show()
    }

    private fun openAlarmSettingsForFix() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            waitingForAlarmFix = true
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (e: Exception) {
                waitingForAlarmFix = false
                Toast.makeText(
                    this,
                    "Open Settings, find DozeOff, and allow Alarms & reminders",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showDndInfoDialog() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Protection Paused")
            .setMessage(
                "DozeOff pauses while your phone is in Do Not Disturb or " +
                "Bedtime Mode, so it doesn't interfere with those settings.\n\n" +
                "Whichever mode you've selected resumes automatically when " +
                "they end."
            )
            .setPositiveButton("OK", null)
            .create()
            .show()
    }
}
