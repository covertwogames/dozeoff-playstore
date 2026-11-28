package com.covertwogames.dozeoff

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.covertwogames.dozeoff.databinding.ActivityPermissionStepBinding
import com.covertwogames.dozeoff.service.DozeOffService
import com.covertwogames.dozeoff.util.HealthChecker
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.SettingsLinks
import com.covertwogames.dozeoff.util.SetupGuide
import com.covertwogames.dozeoff.util.SetupStep
import com.covertwogames.dozeoff.util.TestLog

/**
 * First-run setup, one screen per step: Android's three permissions, then
 * whatever this phone's manufacturer needs on top. Most phones need nothing
 * on top.
 */
class PermissionFlowActivity : AppCompatActivity() {

    companion object {
        private const val KEY_CURRENT_ORDER = "currentStepOrder"
        private const val KEY_BRAND_OPENED = "brandOpened"
        private const val ORDER_DONE = Int.MAX_VALUE

        // Where each kind of step sits in the overall order. Manufacturer
        // steps follow, numbered from ORDER_BRAND_FIRST in the order the Phone
        // setup checklist lists them.
        private const val ORDER_NOTIFICATION = 0
        private const val ORDER_ALARM = 1
        private const val ORDER_BATTERY = 2
        private const val ORDER_BRAND_FIRST = 3
    }

    private lateinit var binding: ActivityPermissionStepBinding
    private lateinit var prefsManager: PrefsManager
    private val handler = Handler(Looper.getMainLooper())

    private enum class StepType { NOTIFICATION, ALARM, BATTERY, BRAND }

    private data class Step(
        val type: StepType,
        /** Position in the overall order, used to resume after recreation. */
        val order: Int,
        val title: String,
        val description: String,
        val buttonText: String,
        val iconRes: Int,
        /** The manufacturer step behind this screen, for BRAND only. */
        val setupStep: SetupStep? = null
    )

    /** What a manufacturer step's screen is showing. */
    private enum class BrandUi {
        /** Not opened yet: one button, which opens the setting. */
        INITIAL,
        /** Back from the setting: "I've done this", "Open again", "Skip for now". */
        RETURNED,
        /** Back, and DozeOff can see the setting is still off: "Try again", "Skip for now". */
        STILL_OFF
    }

    private val steps = mutableListOf<Step>()
    private var currentStepIndex = 0
    private var isAdvancing = false
    private var hasLeftForPermission = false
    private var isBatteryPolling = false
    private var batteryPollAttempts = 0
    private var brandUi = BrandUi.INITIAL

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showSuccessThenAdvance()
        } else {
            binding.btnSkip.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPermissionStepBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsManager = PrefsManager(this)

        buildStepList()

        currentStepIndex = restoreStepIndex(savedInstanceState)

        if (steps.isEmpty()) {
            activateAndFinish()
            return
        }

        binding.btnAction.setOnClickListener { onActionButtonTapped() }
        binding.btnSkip.setOnClickListener { goToNextStep() }
        binding.btnReopen.setOnClickListener { openBrandSetting() }
        binding.btnRetry.setOnClickListener { onRetryTapped() }
        binding.btnSkipFailed.setOnClickListener {
            // The only screen that shows this button is the battery step's
            // "couldn't detect" screen. Skipping records that the step was
            // seen, so the dashboard shows "Battery: Limited" with its Info
            // button rather than asking from scratch.
            prefsManager.isBatteryStepCompleted = true
            goToNextStep()
        }

        displayStep()

        // Recreated while the user was in a manufacturer's settings screen:
        // carry on as if they had just come back from it.
        if (savedInstanceState?.getBoolean(KEY_BRAND_OPENED, false) == true &&
            currentStepIndex < steps.size &&
            steps[currentStepIndex].type == StepType.BRAND
        ) {
            onBackFromBrandSetting()
        }
    }

    override fun onResume() {
        super.onResume()

        if (isAdvancing) return
        if (currentStepIndex >= steps.size) return
        if (!hasLeftForPermission) return

        val step = steps[currentStepIndex]
        if (step.type == StepType.NOTIFICATION) return

        when (step.type) {
            StepType.ALARM -> {
                hasLeftForPermission = false
                if (canScheduleExactAlarms()) {
                    showSuccessThenAdvance()
                } else {
                    // Not granted. Let them retry or move on. The battery step
                    // that follows also grants exact alarms through Android's
                    // power allowlist exemption, so skipping is not fatal.
                    binding.btnSkip.visibility = View.VISIBLE
                }
            }
            StepType.BATTERY -> {
                showCheckingScreen()
                startBatteryPoll()
            }
            StepType.BRAND -> {
                hasLeftForPermission = false
                onBackFromBrandSetting()
            }
            else -> {}
        }
    }

    override fun onPause() {
        super.onPause()
        stopBatteryPoll()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Save where the step sits in the overall order, not its position in
        // this list. The list is rebuilt from current state on recreation, so
        // steps finished while the user was away drop out and positions shift.
        val order = if (currentStepIndex < steps.size) {
            steps[currentStepIndex].order
        } else {
            ORDER_DONE
        }
        outState.putInt(KEY_CURRENT_ORDER, order)
        val onBrand = currentStepIndex < steps.size &&
                steps[currentStepIndex].type == StepType.BRAND
        outState.putBoolean(
            KEY_BRAND_OPENED,
            onBrand && (hasLeftForPermission || brandUi != BrandUi.INITIAL)
        )
    }

    // -----------------------------------------------------------------------
    // UI states
    // -----------------------------------------------------------------------
    private fun showStepScreen() {
        binding.stepContent.visibility = View.VISIBLE
        binding.checkingContent.visibility = View.GONE
        binding.failedContent.visibility = View.GONE
    }

    private fun showCheckingScreen() {
        binding.stepContent.visibility = View.GONE
        binding.checkingContent.visibility = View.VISIBLE
        binding.failedContent.visibility = View.GONE
    }

    private fun showFailedScreen() {
        binding.stepContent.visibility = View.GONE
        binding.checkingContent.visibility = View.GONE
        binding.failedContent.visibility = View.VISIBLE
    }

    // -----------------------------------------------------------------------
    // Battery poll: checks whether the exemption was actually granted
    // -----------------------------------------------------------------------
    private val batteryPollRunnable = object : Runnable {
        override fun run() {
            if (isAdvancing || currentStepIndex >= steps.size) {
                isBatteryPolling = false
                return
            }

            if (HealthChecker.isBatteryOptimizationExempt(this@PermissionFlowActivity)) {
                // Granted.
                isBatteryPolling = false
                hasLeftForPermission = false
                prefsManager.isBatteryStepCompleted = true
                showSuccessThenAdvance()
                return
            }

            batteryPollAttempts++
            if (batteryPollAttempts < 6) {
                handler.postDelayed(this, 500)
            } else {
                // Not granted: the user tapped Deny, or this phone is slow to
                // report it. Say so plainly and offer another go, rather than
                // claiming success.
                isBatteryPolling = false
                hasLeftForPermission = false
                showFailedScreen()
            }
        }
    }

    private fun startBatteryPoll() {
        if (isBatteryPolling) return
        isBatteryPolling = true
        batteryPollAttempts = 0
        batteryPollRunnable.run()
    }

    private fun stopBatteryPoll() {
        isBatteryPolling = false
        handler.removeCallbacks(batteryPollRunnable)
    }

    // -----------------------------------------------------------------------
    // Build step list
    // -----------------------------------------------------------------------
    private fun buildStepList() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !HealthChecker.isNotificationPermissionGranted(this)
        ) {
            steps.add(
                Step(
                    type = StepType.NOTIFICATION,
                    order = ORDER_NOTIFICATION,
                    title = "Notification Access",
                    description = "DozeOff runs quietly in the background to protect " +
                            "your notifications. Android requires a small status " +
                            "notification to keep the service active.\n\n" +
                            "This notification simply confirms DozeOff is working. " +
                            "No alerts, no sounds.\n\n" +
                            "Note: On Android 14 or later, the notification can be " +
                            "swiped away and the app will continue to function normally.",
                    buttonText = "Allow Notifications",
                    iconRes = R.drawable.ic_notification
                )
            )
        }

        // Must come before the battery step. canScheduleExactAlarms() also
        // returns true for battery-exempt apps, so once the battery step has
        // run this check can no longer tell whether the real permission was
        // granted, and the step would skip itself. Asking first means DozeOff
        // ends up with two independent grants, not one.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !canScheduleExactAlarms()) {
            steps.add(
                Step(
                    type = StepType.ALARM,
                    order = ORDER_ALARM,
                    title = "Alarms & Reminders",
                    description = "DozeOff works by scheduling silent alarms that keep " +
                            "your notifications arriving on time. Android needs your " +
                            "permission for that.\n\n" +
                            "Tap the button below, turn on Alarms & reminders for " +
                            "DozeOff, then come back.",
                    buttonText = "Allow Alarms",
                    iconRes = R.drawable.ic_alarm
                )
            )
        }

        if (!HealthChecker.isBatteryOptimizationExempt(this) &&
            !prefsManager.isBatteryStepCompleted
        ) {
            steps.add(
                Step(
                    type = StepType.BATTERY,
                    order = ORDER_BATTERY,
                    title = "Battery Exemption",
                    description = "Android's battery optimizer can stop DozeOff from " +
                            "running in the background. To keep your notification " +
                            "protection active, DozeOff needs to be exempt from " +
                            "battery optimization.\n\n" +
                            "Tap the button below, then select \"Allow\" when prompted.",
                    buttonText = "Allow Background Running",
                    iconRes = R.drawable.ic_shield
                )
            )
        }

        // This phone's manufacturer steps, if it has any, skipping any that
        // are already done.
        val brandSteps = try {
            SetupGuide.steps(this).filter { it.brand }
        } catch (e: Exception) {
            emptyList()
        }
        brandSteps.forEachIndexed { index, brandStep ->
            if (SetupGuide.isDone(SetupGuide.statusOf(this, brandStep))) return@forEachIndexed
            val label = SettingsLinks.buttonLabel(this, brandStep.links)
            steps.add(
                Step(
                    type = StepType.BRAND,
                    order = ORDER_BRAND_FIRST + index,
                    title = brandStep.title,
                    description = brandStep.reason + "\n\n" + brandStep.text,
                    buttonText = if (label == null || label == "Open") "Open settings" else label,
                    iconRes = R.drawable.ic_settings,
                    setupStep = brandStep
                )
            )
        }
    }

    // -----------------------------------------------------------------------
    // Display step
    // -----------------------------------------------------------------------
    private fun displayStep() {
        if (currentStepIndex >= steps.size) {
            activateAndFinish()
            return
        }

        // Auto-skip steps that were completed while away (e.g. activity recreation)
        val step = steps[currentStepIndex]
        val alreadyCompleted = when (step.type) {
            StepType.NOTIFICATION -> HealthChecker.isNotificationPermissionGranted(this)
            StepType.ALARM -> canScheduleExactAlarms()
            StepType.BATTERY -> HealthChecker.isBatteryOptimizationExempt(this) || prefsManager.isBatteryStepCompleted
            StepType.BRAND -> step.setupStep?.let {
                SetupGuide.isDone(SetupGuide.statusOf(this, it))
            } ?: true
        }
        if (alreadyCompleted) {
            currentStepIndex++
            displayStep()
            return
        }

        binding.textStepIndicator.text = "Step ${currentStepIndex + 1} of ${steps.size}"
        binding.iconStep.setImageResource(step.iconRes)
        binding.iconStep.setColorFilter(getColor(R.color.primary))
        binding.textTitle.text = step.title
        binding.textDescription.text = step.description
        binding.btnAction.text = step.buttonText
        binding.btnAction.isEnabled = true
        binding.btnSkip.visibility = View.GONE
        binding.btnReopen.visibility = View.GONE
        binding.textSuccess.visibility = View.GONE
        hasLeftForPermission = false
        isAdvancing = false
        brandUi = BrandUi.INITIAL
        stopBatteryPoll()
        showStepScreen()
    }

    // -----------------------------------------------------------------------
    // User tapped the action button
    // -----------------------------------------------------------------------
    private fun onActionButtonTapped() {
        if (currentStepIndex >= steps.size) return

        when (steps[currentStepIndex].type) {
            StepType.NOTIFICATION -> {
                // Remembered so the dashboard's Fix button knows Android's
                // prompt has been used.
                prefsManager.notificationPromptAsked = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            StepType.ALARM -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    hasLeftForPermission = true
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        // No settings screen for it on this device. Move on;
                        // the battery step still grants exact alarms.
                        hasLeftForPermission = false
                        goToNextStep()
                    }
                } else {
                    goToNextStep()
                }
            }

            StepType.BATTERY -> {
                hasLeftForPermission = true
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    hasLeftForPermission = false
                    prefsManager.isBatteryStepCompleted = true
                    goToNextStep()
                }
            }

            StepType.BRAND -> when (brandUi) {
                BrandUi.INITIAL, BrandUi.STILL_OFF -> openBrandSetting()
                BrandUi.RETURNED -> {
                    val setupStep = steps[currentStepIndex].setupStep ?: return
                    prefsManager.setStepState(setupStep.id, System.currentTimeMillis())
                    TestLog.log(this, "ONBOARDING ${setupStep.id} confirmed by user")
                    showSuccessThenAdvance("Done")
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Manufacturer steps
    // -----------------------------------------------------------------------

    /** Opens the manufacturer setting, falling back as far as plain Settings. */
    private fun openBrandSetting() {
        if (currentStepIndex >= steps.size) return
        val setupStep = steps[currentStepIndex].setupStep ?: return
        if (SettingsLinks.open(this, setupStep.id, setupStep.links)) {
            hasLeftForPermission = true
        } else {
            Toast.makeText(
                this,
                "Couldn't open that screen. Open your phone's Settings and follow the steps.",
                Toast.LENGTH_LONG
            ).show()
            onBackFromBrandSetting()
        }
    }

    /**
     * Back from a manufacturer setting. If DozeOff can read the setting and
     * it's on, the step is done. Otherwise the user says whether they did it,
     * or skips it. Nothing is marked done just because a screen was opened.
     */
    private fun onBackFromBrandSetting() {
        if (currentStepIndex >= steps.size) return
        val setupStep = steps[currentStepIndex].setupStep ?: return

        when (setupStep.check?.invoke(this)) {
            true -> {
                TestLog.log(this, "ONBOARDING ${setupStep.id} checked on")
                showSuccessThenAdvance("Done")
            }
            false -> {
                brandUi = BrandUi.STILL_OFF
                binding.btnAction.text = "Try again"
                binding.btnReopen.visibility = View.GONE
                binding.btnSkip.visibility = View.VISIBLE
            }
            null -> {
                brandUi = BrandUi.RETURNED
                binding.btnAction.text = "I've done this"
                binding.btnReopen.visibility = View.VISIBLE
                binding.btnSkip.visibility = View.VISIBLE
            }
        }
    }

    // -----------------------------------------------------------------------
    // Retry
    // -----------------------------------------------------------------------
    private fun onRetryTapped() {
        showStepScreen()
        onActionButtonTapped()
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------
    private fun showSuccessThenAdvance(message: String = "Permission granted!") {
        if (isAdvancing) return
        isAdvancing = true
        stopBatteryPoll()

        showStepScreen()
        binding.textSuccess.text = message
        binding.textSuccess.visibility = View.VISIBLE
        binding.btnAction.isEnabled = false
        binding.btnSkip.visibility = View.GONE
        binding.btnReopen.visibility = View.GONE

        handler.postDelayed({ goToNextStep() }, 800)
    }

    private fun goToNextStep() {
        currentStepIndex++
        displayStep()
    }

    /**
     * Find where to resume after the activity is recreated, typically because
     * Android killed the app while the user was in a Settings screen. Returns
     * the saved step if it is still pending, otherwise the next pending step
     * after it. Steps are only ever resumed forwards.
     */
    private fun restoreStepIndex(state: Bundle?): Int {
        if (state == null || !state.containsKey(KEY_CURRENT_ORDER)) return 0
        val saved = state.getInt(KEY_CURRENT_ORDER)
        if (saved == ORDER_DONE) return steps.size
        val index = steps.indexOfFirst { it.order >= saved }
        return if (index == -1) steps.size else index
    }

    private fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        } else {
            // Pre-Android 12, exact alarms need no permission
            true
        }
    }

    private fun activateAndFinish() {
        prefsManager.protectionLevel = PrefsManager.LEVEL_MAX
        prefsManager.isEnabled = true
        prefsManager.isOnboardingComplete = true

        val serviceIntent = Intent(this, DozeOffService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
        )
        finish()
    }
}
