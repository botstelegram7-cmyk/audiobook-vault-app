package dev.serena.vault.util

import android.content.Context
import java.io.File

/**
 * Reads the crash logs written by [VaultApp.installCrashLogger] so the app
 * can SHOW the last crash to the user (copy & paste it back to us) instead
 * of dying silently.  A crash is only surfaced once per log file.
 */
object CrashReport {

    private const val PREFS = "vault"
    private const val KEY_LAST_SHOWN = "last_shown_crash"

    /**
     * The newest crash log that has not been shown yet, or null.
     * Only logs younger than [maxAgeMs] count - a crash from weeks ago is
     * noise, not a report.
     */
    fun nextUnshown(context: Context, maxAgeMs: Long = 24 * 3600 * 1000): File? {
        val dir = File(context.filesDir, "crashlogs")
        val newest = dir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
        if (newest == null) return null
        if (System.currentTimeMillis() - newest.lastModified() > maxAgeMs) return null
        val lastShown = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SHOWN, null)
        val marker = newest.name + ":" + newest.length()
        if (marker == lastShown) return null
        return newest
    }

    /** Marks [file] as shown (call after displaying it). */
    fun markShown(context: Context, file: File) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SHOWN, file.name + ":" + file.length())
            .apply()
    }

    /** The log content, trimmed to a size that fits a dialog. */
    fun readTrimmed(file: File, maxChars: Int = 2200): String =
        try {
            val text = file.readText()
            if (text.length <= maxChars) text else text.take(maxChars) + "\n…(truncated)"
        } catch (_: Exception) {
            "(unreadable crash log: ${file.name})"
        }
}
