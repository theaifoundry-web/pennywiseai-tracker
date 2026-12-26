package com.pennywiseai.tracker.data.diagnostics

import android.content.Context
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * A short on-phone log of technical events for the Diagnostics report: launches, how the database
 * opened, how long each tab took to show its data, SMS reads and Claude runs, and crashes.
 *
 * Privacy rule for every caller: events are fixed words, numbers and exception class names only.
 * Never pass SMS text, merchants, amounts, account details, names, keys or an exception's message,
 * which can quote any of those. Nothing here is sent anywhere; the user copies or shares the report.
 */
object Diagnostics {
    private const val PREFS = "diagnostics"
    private const val KEY_EVENTS = "events"
    private const val MAX_EVENTS = 300
    private const val SEPARATOR = "\n"
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    @Synchronized
    fun record(context: Context, event: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val line = "${LocalDateTime.now().format(STAMP)} ${event.replace(SEPARATOR, " ")}"
        val kept = prefs.getString(KEY_EVENTS, null).orEmpty().split(SEPARATOR).filter { it.isNotBlank() }
        prefs.edit().putString(KEY_EVENTS, (kept + line).takeLast(MAX_EVENTS).joinToString(SEPARATOR)).apply()
    }

    fun events(context: Context): List<String> =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EVENTS, null).orEmpty().split(SEPARATOR).filter { it.isNotBlank() }

    @Synchronized
    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_EVENTS).apply()
    }

    /** "Class.method:line" of the first frame in this app, or the top frame: no message text. */
    fun where(e: Throwable): String {
        val frame = e.stackTrace.firstOrNull { it.className.startsWith("com.pennywiseai") } ?: e.stackTrace.firstOrNull()
        return frame?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } ?: "?"
    }

    /** Records uncaught crashes (class and place only), then lets the usual handler run. */
    fun installCrashRecorder(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val root = generateSequence(e) { it.cause }.last()
                // commit, not apply: the process is about to end.
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val line = "${LocalDateTime.now().format(STAMP)} crash thread=${thread.name} ${e.javaClass.simpleName} at ${where(e)} root=${root.javaClass.simpleName} at ${where(root)}"
                val kept = prefs.getString(KEY_EVENTS, null).orEmpty().split(SEPARATOR).filter { it.isNotBlank() }
                prefs.edit().putString(KEY_EVENTS, (kept + line).takeLast(MAX_EVENTS).joinToString(SEPARATOR)).commit()
            }
            previous?.uncaughtException(thread, e)
        }
    }
}
