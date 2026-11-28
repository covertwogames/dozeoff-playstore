package com.covertwogames.dozeoff.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TEST BUILD ONLY. A plain text log the tester can copy out of Settings.
 * Everything that writes to it goes through [log], so stripping it for
 * release means deleting this file, the calls to it, and the Test Log block
 * in Settings.
 */
object TestLog {

    const val ENABLED = true

    private const val FILE_NAME = "test_log.txt"
    private const val MAX_BYTES = 220_000L
    private const val KEEP_CHARS = 150_000

    private val lock = Any()
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun log(context: Context, line: String) {
        if (!ENABLED) return
        try {
            synchronized(lock) {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                if (file.exists() && file.length() > MAX_BYTES) {
                    val text = file.readText()
                    val cut = text.indexOf('\n', text.length - KEEP_CHARS)
                    file.writeText(if (cut >= 0) text.substring(cut + 1) else "")
                }
                file.appendText("${stamp.format(Date())} $line\n")
            }
        } catch (e: Exception) {
            // The log must never affect the app.
        }
    }

    fun read(context: Context): String {
        return try {
            synchronized(lock) {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                if (file.exists()) file.readText() else ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    fun clear(context: Context) {
        try {
            synchronized(lock) {
                File(context.applicationContext.filesDir, FILE_NAME).delete()
            }
        } catch (e: Exception) {
            // Nothing to do.
        }
    }
}
