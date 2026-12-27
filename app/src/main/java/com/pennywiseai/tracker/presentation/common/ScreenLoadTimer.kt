package com.pennywiseai.tracker.presentation.common

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.pennywiseai.tracker.data.diagnostics.Diagnostics
import kotlinx.coroutines.delay

/**
 * For the Diagnostics report: how long [screen] took from appearing to showing its data, and a
 * note when it is still loading after [SLOW_MILLIS], which is what a blank tab looks like.
 */
@Composable
fun ScreenLoadTimer(screen: String, ready: Boolean) {
    val context = LocalContext.current
    val shownAt = remember { SystemClock.elapsedRealtime() }
    var recorded by remember { mutableStateOf(false) }
    LaunchedEffect(ready) {
        if (ready && !recorded) {
            recorded = true
            Diagnostics.record(context, "screen $screen data_ms=${SystemClock.elapsedRealtime() - shownAt}")
        }
    }
    LaunchedEffect(Unit) {
        delay(SLOW_MILLIS)
        if (!recorded) Diagnostics.record(context, "screen $screen still_loading_after_ms=$SLOW_MILLIS")
    }
}

private const val SLOW_MILLIS = 10_000L
