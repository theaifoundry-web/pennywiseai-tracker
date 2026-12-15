package com.pennywiseai.tracker.worker

import android.util.Log
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import com.pennywiseai.tracker.data.mapper.BuiltinCategoryNames
import com.pennywiseai.tracker.data.repository.TransactionRepository
import com.pennywiseai.tracker.domain.claude.ClaudeCategorizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * While Claude categorisation and its automatic mode are both on, sends new merchants that land in
 * Others to [ClaudeCategorizer] a short while after they arrive. Merchants already sent once are
 * skipped, so this can't loop or resend.
 */
@Singleton
class ClaudeAutoCategorizer @Inject constructor(
    private val settings: ClaudeSettingsStore,
    private val transactions: TransactionRepository,
    private val categorizer: ClaudeCategorizer,
) {
    @OptIn(FlowPreview::class)
    suspend fun watch() {
        // Out of the way of the first screens after a cold start.
        delay(STARTUP_DELAY_MILLIS)
        // A count, not the rows: this re-runs on every write to the table.
        val othersCount = transactions.observeCategoryCount(BuiltinCategoryNames.current("Others"))
            .distinctUntilChanged()
        combine(settings.enabled, settings.autoCategorize, othersCount) { on, auto, count -> on && auto && count > 0 }
            .debounce(SETTLE_MILLIS)
            .collectLatest { shouldRun ->
                if (!shouldRun) return@collectLatest
                try {
                    val outcome = withContext(Dispatchers.IO) { categorizer.run(ClaudeCategorizer.Scope.NEW_IN_OTHERS) }
                    if (outcome.merchantsSent > 0) Log.i(TAG, "Claude filed ${outcome.merchantsFiled} of ${outcome.merchantsSent} merchants")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Claude categorisation skipped: ${e.message}")
                }
            }
    }

    private companion object {
        const val TAG = "ClaudeAutoCategorizer"
        // Lets an SMS burst (a scan, a backlog after reboot) settle into one request.
        const val SETTLE_MILLIS = 20_000L
        const val STARTUP_DELAY_MILLIS = 15_000L
    }
}
