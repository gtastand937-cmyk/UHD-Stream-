package com.uhdstream.app

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AlertDialog
import java.io.File

/** After a restart, shows why the app stopped so the report can be copied. */
object CrashReport {
    private var installed = false

    private fun file(c: Context) = File(c.filesDir, "last_crash.txt")

    fun note(c: Context, text: String) {
        try { file(c).writeText(text.take(4000)) } catch (_: Exception) {}
    }

    fun install(activity: Activity) {
        val app = activity.applicationContext
        if (!installed) {
            installed = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                note(app, e.stackTraceToString())
                previous?.uncaughtException(t, e)
            }
        }
        var report = try { file(app).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }
        file(app).delete()
        if (Build.VERSION.SDK_INT >= 30) {
            val last = app.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(app.packageName, 0, 1).firstOrNull()
            val prefs = app.getSharedPreferences("crash", Context.MODE_PRIVATE)
            if (last != null && last.timestamp != prefs.getLong("seen", 0L)) {
                prefs.edit().putLong("seen", last.timestamp).apply()
                val why = when (last.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "App error"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native (video engine) crash"
                    ApplicationExitInfo.REASON_ANR -> "App froze"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "Closed: low memory"
                    ApplicationExitInfo.REASON_SIGNALED -> "Killed by the system"
                    else -> null
                }
                if (why != null) report = "$why\nstatus=${last.status} memory=${last.rss / 1024} MB\n${last.description.orEmpty()}\n$report"
            }
        }
        if (report.isBlank()) return
        AlertDialog.Builder(activity)
            .setTitle("The app stopped last time")
            .setMessage(report.take(1500))
            .setPositiveButton("Copy") { _, _ ->
                activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("crash", report))
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
