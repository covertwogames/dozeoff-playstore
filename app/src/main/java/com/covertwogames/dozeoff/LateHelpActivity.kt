package com.covertwogames.dozeoff

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar

/**
 * "If notifications are still late": the causes DozeOff can't fix, and where
 * to look for each.
 */
class LateHelpActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_late_help)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        findViewById<TextView>(R.id.btnHelpPhoneSetup).setOnClickListener {
            startActivity(Intent(this, PhoneSetupActivity::class.java))
        }
    }
}
