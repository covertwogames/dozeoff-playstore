package com.covertwogames.dozeoff

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.covertwogames.dozeoff.util.DeviceInfo
import com.covertwogames.dozeoff.util.NotificationAccess
import com.covertwogames.dozeoff.util.OutcomeChecker
import com.covertwogames.dozeoff.util.PrefsManager
import com.covertwogames.dozeoff.util.SettingsLinks
import com.covertwogames.dozeoff.util.SetupGuide
import com.covertwogames.dozeoff.util.SetupStep
import com.covertwogames.dozeoff.util.StepStatus
import com.covertwogames.dozeoff.util.TestLog
import com.google.android.material.appbar.MaterialToolbar

/**
 * The Phone setup checklist: the settings this phone needs so it doesn't stop
 * DozeOff, built for its brand.
 *
 * Every step says how it was confirmed. A green tick means DozeOff asked
 * Android and the setting is right. Grey means the user said it's done,
 * because no app can read that setting. Nothing here turns green just because
 * a screen was opened.
 */
class PhoneSetupActivity : AppCompatActivity() {

    companion object {
        /** Ids of steps to open up and scroll to. */
        const val EXTRA_FOCUS_STEPS = "focus_steps"

        private const val KEY_EXPANDED = "expanded"
    }

    private lateinit var prefsManager: PrefsManager
    private lateinit var scroll: ScrollView
    private lateinit var stepContainer: LinearLayout
    private lateinit var provenContainer: LinearLayout

    // Steps the user has opened up, or closed, by tapping them. Anything not
    // in here follows the default: open while there is something to do.
    private val toggled = HashSet<String>()
    private var focusSteps: List<String> = emptyList()
    private var focusPending = false

    private val notificationAccess = NotificationAccess(this) { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_phone_setup)

        prefsManager = PrefsManager(this)
        scroll = findViewById(R.id.setupScroll)
        stepContainer = findViewById(R.id.stepContainer)
        provenContainer = findViewById(R.id.provenContainer)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        findViewById<TextView>(R.id.btnMoreHelp).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, SetupGuide.helpPage(this)))
            } catch (e: Exception) {
                Toast.makeText(this, "No browser available to open the link", Toast.LENGTH_SHORT)
                    .show()
            }
        }
        findViewById<TextView>(R.id.btnSetupLateHelp).setOnClickListener {
            startActivity(Intent(this, LateHelpActivity::class.java))
        }

        savedInstanceState?.getStringArrayList(KEY_EXPANDED)?.let { toggled.addAll(it) }

        focusSteps = intent.getStringArrayListExtra(EXTRA_FOCUS_STEPS) ?: emptyList()
        focusPending = savedInstanceState == null && focusSteps.isNotEmpty()

        TestLog.log(this, DeviceInfo.get(this).summary)
    }

    override fun onResume() {
        super.onResume()
        // Coming back from a settings screen: ask Android again.
        render(log = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(KEY_EXPANDED, ArrayList(toggled))
    }

    // -----------------------------------------------------------------------
    // Drawing the list
    // -----------------------------------------------------------------------

    private fun render(log: Boolean = false) {
        val header = SetupGuide.header(this)
        val summary = SetupGuide.summary(this)

        findViewById<TextView>(R.id.textHeading).text = header.title
        findViewById<TextView>(R.id.textProgress).text =
            summary.rowText.removePrefix("Phone setup: ").replaceFirstChar { it.uppercase() }

        val warning = findViewById<TextView>(R.id.textWarning)
        warning.visibility = if (header.warning != null) View.VISIBLE else View.GONE
        warning.text = header.warning ?: ""

        val notes = findViewById<TextView>(R.id.textNotes)
        notes.visibility = if (header.notes.isNotEmpty()) View.VISIBLE else View.GONE
        notes.text = header.notes.joinToString("\n\n")

        val inflater = LayoutInflater.from(this)
        stepContainer.removeAllViews()
        var focusView: View? = null
        val logLine = StringBuilder("SETUP")

        for (step in SetupGuide.steps(this)) {
            val status = SetupGuide.statusOf(this, step)
            logLine.append(' ').append(step.id).append('=').append(status)
            val card = inflater.inflate(R.layout.item_setup_step, stepContainer, false)
            bindStep(card, step, status)
            stepContainer.addView(card)
            if (focusView == null && focusSteps.contains(step.id)) focusView = card
        }
        if (log) TestLog.log(this, logLine.toString())

        provenContainer.removeAllViews()
        addProvenRows(inflater)

        if (focusPending && focusView != null) {
            focusPending = false
            val target = focusView
            // The card's position is measured inside the list of steps, which
            // itself sits below the heading.
            scroll.post { scroll.smoothScrollTo(0, stepContainer.top + target.top) }
        }
    }

    /**
     * Redraws the list once the current tap has finished. The list is rebuilt
     * from scratch, and the card that was tapped must not be thrown away while
     * it is still handling the tap.
     */
    private fun redrawSoon() {
        stepContainer.post { if (!isFinishing && !isDestroyed) render() }
    }

    private fun bindStep(card: View, step: SetupStep, status: StepStatus) {
        val icon = card.findViewById<ImageView>(R.id.stepIcon)
        val title = card.findViewById<TextView>(R.id.stepTitle)
        val statusText = card.findViewById<TextView>(R.id.stepStatus)
        val body = card.findViewById<View>(R.id.stepBody)
        val reason = card.findViewById<TextView>(R.id.stepReason)
        val text = card.findViewById<TextView>(R.id.stepText)
        val buttons = card.findViewById<View>(R.id.stepButtons)
        val btnOpen = card.findViewById<TextView>(R.id.btnStepOpen)
        val btnConfirm = card.findViewById<TextView>(R.id.btnStepConfirm)
        val btnSkip = card.findViewById<TextView>(R.id.btnStepSkip)

        title.text = step.title
        reason.text = step.reason
        text.text = step.text

        // Icon, colour and wording for the status.
        val good = getColor(R.color.success)
        val warn = getColor(R.color.warning)
        val grey = getColor(R.color.text_secondary)
        when (status) {
            StepStatus.CHECKED_OK -> {
                setIcon(icon, R.drawable.ic_check_circle, good)
                setStatus(statusText, "Checked", good)
            }
            StepStatus.CHECKED_BAD -> {
                setIcon(icon, R.drawable.ic_warning, warn)
                setStatus(statusText, "Not done", warn)
            }
            StepStatus.PROVEN -> {
                setIcon(icon, R.drawable.ic_check_circle, good)
                setStatus(statusText, "Proven: DozeOff started by itself after a restart", good)
            }
            StepStatus.FAILED -> {
                setIcon(icon, R.drawable.ic_warning, warn)
                val message = if (SetupGuide.failedByRestart(this, step)) {
                    "DozeOff didn't start after your phone restarted on " +
                            "${OutcomeChecker.formatDate(prefsManager.restartMissAt)}. " +
                            "Check this again."
                } else {
                    "Your phone stopped DozeOff after you set this. Check it again."
                }
                setStatus(statusText, message, warn)
            }
            StepStatus.CONFIRMED -> {
                setIcon(icon, R.drawable.ic_check_circle, grey)
                setStatus(statusText, "Done (you confirmed)", grey)
            }
            StepStatus.SKIPPED -> {
                setIcon(icon, R.drawable.ic_circle_outline, grey)
                setStatus(statusText, "Skipped (you couldn't find it)", grey)
            }
            StepStatus.PENDING -> {
                setIcon(icon, R.drawable.ic_circle_outline, warn)
                setStatus(statusText, "Not done yet", warn)
            }
        }

        // Open while there is something to do, closed once it's done. A tap
        // on the card flips that.
        val needsAttention = status == StepStatus.CHECKED_BAD ||
                status == StepStatus.FAILED ||
                status == StepStatus.PENDING
        val open = needsAttention != toggled.contains(step.id) ||
                (focusPending && focusSteps.contains(step.id))
        body.visibility = if (open) View.VISIBLE else View.GONE
        card.setOnClickListener {
            if (!toggled.add(step.id)) toggled.remove(step.id)
            redrawSoon()
        }

        // Buttons. A setting DozeOff has checked and found right needs no
        // button: there is nothing to do, and Android's own prompts close
        // themselves without showing anything once the permission is there.
        val isNotificationStep = step.id == SetupGuide.STEP_NOTIFICATIONS
        val openLabel = when {
            status == StepStatus.CHECKED_OK -> null
            isNotificationStep -> "Open"
            else -> SettingsLinks.buttonLabel(this, step.links)
        }
        btnOpen.visibility = if (openLabel != null) View.VISIBLE else View.GONE
        btnOpen.text = openLabel ?: ""
        btnOpen.setOnClickListener {
            if (isNotificationStep && !notificationPermissionHeld()) {
                notificationAccess.request()
            } else if (!SettingsLinks.open(this, step.id, step.links)) {
                Toast.makeText(
                    this,
                    "Couldn't open that screen. Open your phone's Settings and follow the steps.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // "I've done this" and "Can't find it" only where DozeOff can't check
        // for itself.
        val userConfirms = status != StepStatus.CHECKED_OK &&
                status != StepStatus.CHECKED_BAD &&
                status != StepStatus.PROVEN
        btnConfirm.visibility =
            if (userConfirms && status != StepStatus.CONFIRMED) View.VISIBLE else View.GONE
        btnConfirm.setOnClickListener {
            prefsManager.setStepState(step.id, System.currentTimeMillis())
            TestLog.log(this, "SETUP ${step.id} confirmed by user")
            toggled.remove(step.id)
            redrawSoon()
        }
        btnSkip.visibility = if (userConfirms &&
            status != StepStatus.CONFIRMED && status != StepStatus.SKIPPED
        ) View.VISIBLE else View.GONE
        btnSkip.setOnClickListener {
            prefsManager.setStepState(step.id, PrefsManager.STEP_SKIPPED)
            TestLog.log(this, "SETUP ${step.id} skipped by user")
            toggled.remove(step.id)
            redrawSoon()
        }

        val anyButton = btnOpen.visibility == View.VISIBLE ||
                btnConfirm.visibility == View.VISIBLE ||
                btnSkip.visibility == View.VISIBLE
        buttons.visibility = if (anyButton) View.VISIBLE else View.GONE
    }

    /**
     * Android 13 and later: whether the notification permission is already
     * granted. When it is, there is nothing to prompt for, and the button
     * opens DozeOff's notification settings instead.
     */
    private fun notificationPermissionHeld(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun addProvenRows(inflater: LayoutInflater) {
        val good = getColor(R.color.success)
        val warn = getColor(R.color.warning)
        val grey = getColor(R.color.text_secondary)

        // 1. Did DozeOff start by itself after the last restart?
        val restart = inflater.inflate(R.layout.item_setup_step, provenContainer, false)
        restart.findViewById<TextView>(R.id.stepTitle).text = "Starts by itself after a restart"
        restart.findViewById<View>(R.id.stepBody).visibility = View.GONE
        val restartIcon = restart.findViewById<ImageView>(R.id.stepIcon)
        val restartStatus = restart.findViewById<TextView>(R.id.stepStatus)
        when {
            OutcomeChecker.restartCurrentlyFailing(prefsManager) -> {
                setIcon(restartIcon, R.drawable.ic_warning, warn)
                setStatus(
                    restartStatus,
                    "Didn't start after the restart on " +
                            "${OutcomeChecker.formatDate(prefsManager.restartMissAt)}.",
                    warn
                )
            }
            OutcomeChecker.restartProven(prefsManager) -> {
                setIcon(restartIcon, R.drawable.ic_check_circle, good)
                setStatus(
                    restartStatus,
                    "Seen working on ${OutcomeChecker.formatDate(prefsManager.bootHandledAt)}.",
                    good
                )
            }
            else -> {
                setIcon(restartIcon, R.drawable.ic_circle_outline, grey)
                setStatus(
                    restartStatus,
                    "Not seen yet. To test it, restart your phone, unlock it, and wait a " +
                            "few minutes before opening DozeOff.",
                    grey
                )
            }
        }
        provenContainer.addView(restart)

        // 2. Did the phone stop DozeOff? Android only keeps this record on
        // Android 11 and later.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val stops = inflater.inflate(R.layout.item_setup_step, provenContainer, false)
        stops.findViewById<TextView>(R.id.stepTitle).text = "Not stopped by your phone"
        stops.findViewById<View>(R.id.stepBody).visibility = View.GONE
        val stopsIcon = stops.findViewById<ImageView>(R.id.stepIcon)
        val stopsStatus = stops.findViewById<TextView>(R.id.stepStatus)
        val stopText = OutcomeChecker.stopMessage(this)
        if (stopText != null) {
            if (prefsManager.stopAlertDismissed) {
                setIcon(stopsIcon, R.drawable.ic_circle_outline, grey)
                setStatus(stopsStatus, "Last time: $stopText", grey)
            } else {
                setIcon(stopsIcon, R.drawable.ic_warning, warn)
                setStatus(stopsStatus, stopText, warn)
            }
        } else {
            setIcon(stopsIcon, R.drawable.ic_check_circle, good)
            setStatus(stopsStatus, "No stops recorded.", good)
        }
        provenContainer.addView(stops)
    }

    private fun setIcon(view: ImageView, drawable: Int, color: Int) {
        view.setImageResource(drawable)
        view.setColorFilter(color)
    }

    private fun setStatus(view: TextView, text: String, color: Int) {
        view.text = text
        view.setTextColor(color)
    }
}
