package com.pennywiseai.tracker.presentation.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import com.pennywiseai.tracker.data.diagnostics.Diagnostics
import com.pennywiseai.tracker.data.diagnostics.SpeedReport
import com.pennywiseai.tracker.data.repository.AccountBalanceRepository
import com.pennywiseai.tracker.data.repository.PlanningRepository
import com.pennywiseai.tracker.data.repository.TransactionRepository
import com.pennywiseai.tracker.domain.insights.InsightsLoader
import com.pennywiseai.tracker.ui.components.cards.ListItemPosition
import com.pennywiseai.tracker.worker.SmsScanManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import javax.inject.Inject

/**
 * Settings › Speed check: times, on this phone and its own data, the reads behind Home, Insights
 * and Plan, next to what this launch recorded. Read-only, nothing leaves the phone; the text can
 * be copied to send to whoever is looking into a slow screen. No amounts are in it, only counts
 * and milliseconds.
 */
@HiltViewModel
class SpeedCheckViewModel @Inject constructor(
    private val transactions: TransactionRepository,
    private val balances: AccountBalanceRepository,
    private val planning: PlanningRepository,
    private val insights: InsightsLoader,
    private val scans: SmsScanManager,
    private val claude: ClaudeSettingsStore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
) : ViewModel() {
    sealed interface State {
        data object Running : State
        data class Done(val report: String) : State
    }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    fun run() {
        if (_state.value == State.Running) return
        _state.value = State.Running
        viewModelScope.launch {
            _state.value = State.Done(withContext(Dispatchers.IO) { measure() })
        }
    }

    fun dismiss() {
        _state.value = null
    }

    private suspend fun measure(): String = buildString {
        appendLine("PennyWise diagnostics report (no SMS text, merchants, amounts, accounts or keys)")
        appendLine("App ${com.pennywiseai.tracker.BuildConfig.VERSION_NAME}, Android ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        val memory = android.app.ActivityManager.MemoryInfo().also {
            context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(it)
        }
        appendLine("RAM ${memory.totalMem / (1024 * 1024)} MB, low memory now: ${memory.lowMemory}")
        appendLine()
        appendLine("Database: ${SpeedReport.databaseMode}")
        appendLine("Database prepare on launch: ${SpeedReport.databasePrepareMillis?.let { "$it ms" } ?: "n/a"}")
        appendLine("App start to Home data: ${SpeedReport.homeFirstDataMillis?.let { "$it ms" } ?: "not yet recorded"}")
        appendLine("SMS read running now: ${scans.isScanRunning().first()}")
        appendLine("Claude on: ${claude.enabled.value}, automatic: ${claude.autoCategorize.value}")
        appendLine()
        val now = LocalDateTime.now()
        timed("Transactions (count)") { "${transactions.observeActiveTransactionCount().first()}" }
        timed("This month's rows (Home)") { "${transactions.getTransactionsBetweenDatesList(now.toLocalDate().withDayOfMonth(1).atStartOfDay(), now).size} rows" }
        timed("All rows") { "${transactions.getAllTransactions().first().size} rows" }
        timed("Account balances (Home)") { "${balances.getAllLatestBalancesOnce().size} accounts" }
        timed("Insights") { insights.observe(LocalDate.now()).first().let { "done" } }
        timed("Budgets (Plan)") { "${planning.budgets().size} budgets" }
        timed("Bills (Plan)") { planning.billsDue().let { "done" } }
        appendLine()
        val events = Diagnostics.events(context)
        appendLine("Recent events (${events.size}, oldest first):")
        events.forEach { appendLine(it) }
    }

    private suspend fun StringBuilder.timed(label: String, block: suspend () -> String) {
        val started = SystemClock.elapsedRealtime()
        val result = try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "failed: ${e.javaClass.simpleName}"
        }
        appendLine("$label: ${SystemClock.elapsedRealtime() - started} ms, $result")
    }
}

@Composable
internal fun SpeedCheckRow(viewModel: SpeedCheckViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    SettingsGroup {
        SettingsNavItem(
            icon = Icons.Default.Speed,
            title = stringResource(R.string.speed_check_title),
            subtitle = stringResource(R.string.speed_check_subtitle),
            onClick = viewModel::run,
            position = ListItemPosition.Single
        )
    }
    state?.let { current ->
        AlertDialog(
            onDismissRequest = { if (current is SpeedCheckViewModel.State.Done) viewModel.dismiss() },
            title = { Text(stringResource(R.string.speed_check_title)) },
            text = {
                Text(
                    when (current) {
                        SpeedCheckViewModel.State.Running -> stringResource(R.string.speed_check_running)
                        is SpeedCheckViewModel.State.Done -> current.report
                    },
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                if (current is SpeedCheckViewModel.State.Done) {
                    Row {
                        TextButton(onClick = { copy(context, current.report) }) { Text(stringResource(R.string.speed_check_copy)) }
                        TextButton(onClick = { share(context, current.report) }) { Text(stringResource(R.string.speed_check_share)) }
                    }
                }
            },
            dismissButton = {
                if (current is SpeedCheckViewModel.State.Done) {
                    TextButton(onClick = viewModel::dismiss) { Text(stringResource(android.R.string.ok)) }
                }
            }
        )
    }
}

private fun share(context: Context, text: String) {
    val send = android.content.Intent(android.content.Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(android.content.Intent.EXTRA_SUBJECT, context.getString(R.string.speed_check_title))
        .putExtra(android.content.Intent.EXTRA_TEXT, text)
    context.startActivity(
        android.content.Intent.createChooser(send, context.getString(R.string.speed_check_title))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.speed_check_title), text))
}
