package com.covertwogames.dozeoff

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.covertwogames.dozeoff.util.OutcomeChecker
import com.covertwogames.dozeoff.util.PrefsManager

/**
 * The entry point from the launcher. Shows nothing of its own: Android's own
 * launch splash covers the moment it takes to pick the first screen.
 */
@SuppressLint("CustomSplashScreen")
class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        OutcomeChecker.noteProcessStart(this)

        val destination = if (PrefsManager(this).isOnboardingComplete) {
            Intent(this, MainActivity::class.java)
        } else {
            Intent(this, OnboardingActivity::class.java)
        }

        startActivity(destination)
        finish()
    }
}
