package com.mokuro.reader.util

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BugLogger {

    private const val LOG_FILE  = "crash_log.txt"
    private const val MAX_BYTES = 100_000L          // rotate at ~100 KB
    private const val AUTHORITY = "com.mokuro.reader.fileprovider"

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * Install as the process-wide uncaught exception handler.
     * Call once from [Application.onCreate].
     */
    fun install(context: Context) {
        val appCtx = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                append(appCtx, buildEntry("CRASH on ${thread.name}", throwable))
            } catch (_: Exception) { /* best effort */ }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Log a caught exception manually (e.g. from a try-catch in critical paths).
     */
    fun log(tag: String, throwable: Throwable, context: Context) {
        try {
            append(context.applicationContext, buildEntry(tag, throwable))
        } catch (_: Exception) { /* best effort */ }
    }

    fun hasLog(context: Context): Boolean = logFile(context).let { it.exists() && it.length() > 0 }

    fun clear(context: Context) { logFile(context).delete() }

    /**
     * Returns a content:// URI that can be attached to a share Intent.
     * The FileProvider must be declared in AndroidManifest.xml with authority [AUTHORITY].
     */
    fun getShareUri(context: Context): Uri =
        FileProvider.getUriForFile(context.applicationContext, AUTHORITY, logFile(context))

    // ── Private ───────────────────────────────────────────────────────────────

    private fun logFile(context: Context) = File(context.filesDir, LOG_FILE)

    private fun buildEntry(tag: String, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = dateFormat.format(Date())
        return buildString {
            append("────────────────────────────────────────\n")
            append("[$ts] $tag\n")
            append(sw.toString())
            append("\n")
        }
    }

    private fun append(context: Context, text: String) {
        val file = logFile(context)
        // Rotate: if the file is too large, keep only the last half
        if (file.exists() && file.length() > MAX_BYTES) {
            val content = file.readText()
            val half = content.substring(content.length / 2)
            file.writeText("…(older entries trimmed)\n$half")
        }
        file.appendText(text)
    }
}
