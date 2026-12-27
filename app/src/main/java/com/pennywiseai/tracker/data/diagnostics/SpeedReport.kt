package com.pennywiseai.tracker.data.diagnostics

import android.os.Build
import android.os.Process
import android.os.SystemClock

/**
 * What this launch measured on the way to the first screen, for Settings › Speed check. Memory
 * only: nothing is stored or sent, and the check shows it so a slow phone can be measured instead
 * of guessed at.
 */
object SpeedReport {
    /** Which engine opened the database this launch, and whether a conversion ran. */
    @Volatile var databaseMode: String = "not opened yet"

    /** Time spent choosing and preparing the database engine, conversion included. */
    @Volatile var databasePrepareMillis: Long? = null

    /** From the process starting to Home showing its first rows. */
    @Volatile var homeFirstDataMillis: Long? = null
        private set

    fun markHomeData(context: android.content.Context) {
        if (homeFirstDataMillis != null) return
        homeFirstDataMillis = sinceProcessStart()
        Diagnostics.record(context, "home first_data_since_app_start_ms=$homeFirstDataMillis")
    }

    private fun sinceProcessStart(): Long? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() else null
}
