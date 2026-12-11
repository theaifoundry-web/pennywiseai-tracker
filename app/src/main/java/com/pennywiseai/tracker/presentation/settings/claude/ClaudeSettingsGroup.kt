package com.pennywiseai.tracker.presentation.settings.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.presentation.settings.SettingsGroup
import com.pennywiseai.tracker.presentation.settings.SettingsNavItem
import com.pennywiseai.tracker.presentation.settings.SettingsSwitchRow
import com.pennywiseai.tracker.ui.components.cards.GroupedColumn
import com.pennywiseai.tracker.ui.components.cards.IconTile
import com.pennywiseai.tracker.ui.components.cards.ListItemPosition
import com.pennywiseai.tracker.ui.components.cards.RowLabels
import com.pennywiseai.tracker.ui.theme.Spacing

/** Settings → AI: paste your own Claude key, then turn categorisation on. */
@Composable
internal fun ClaudeSettingsGroup(viewModel: ClaudeSettingsViewModel = hiltViewModel()) {
    val hasKey by viewModel.hasKey.collectAsStateWithLifecycle()
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val auto by viewModel.autoCategorize.collectAsStateWithLifecycle()
    val hint by viewModel.keyHint.collectAsStateWithLifecycle()
    val runState by viewModel.runState.collectAsStateWithLifecycle()
    val lastRun by viewModel.lastRun.collectAsStateWithLifecycle()
    val filed by viewModel.filed.collectAsStateWithLifecycle()
    var draft by remember { mutableStateOf("") }

    SettingsGroup {
        GroupedColumn(
            position = ListItemPosition.Top,
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconTile(
                    icon = Icons.Default.Key,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                RowLabels(
                    title = stringResource(R.string.claude_title),
                    subtitle = if (hasKey) stringResource(R.string.claude_status_key_saved, hint ?: "") else stringResource(R.string.claude_status_no_key),
                    titleMaxLines = 2,
                    subtitleMaxLines = Int.MAX_VALUE
                )
            }
            if (hasKey) {
                OutlinedButton(onClick = { viewModel.removeKey() }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.claude_remove_key))
                }
            } else {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(stringResource(R.string.claude_key_label)) },
                    placeholder = { Text(stringResource(R.string.claude_key_placeholder)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { viewModel.saveKey(draft); draft = "" },
                    enabled = draft.isNotBlank(),
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.claude_save_key))
                }
            }
        }
        SettingsSwitchRow(
            icon = Icons.Default.AutoAwesome,
            title = stringResource(R.string.claude_enable_title),
            subtitle = if (hasKey) stringResource(R.string.claude_enable_subtitle) else stringResource(R.string.claude_enable_needs_key),
            checked = enabled,
            onCheckedChange = { viewModel.setEnabled(it) },
            position = ListItemPosition.Middle,
            enabled = hasKey,
            disabledIsProblem = false
        )
        SettingsSwitchRow(
            icon = Icons.Default.Sync,
            title = stringResource(R.string.claude_auto_title),
            subtitle = stringResource(R.string.claude_auto_subtitle),
            checked = auto && enabled,
            onCheckedChange = { viewModel.setAutoCategorize(it) },
            position = ListItemPosition.Middle,
            enabled = enabled,
            disabledIsProblem = false
        )
        val running = runState == ClaudeSettingsViewModel.RunState.Running
        SettingsNavItem(
            icon = Icons.Default.Category,
            title = stringResource(R.string.claude_run_title),
            subtitle = stringResource(R.string.claude_run_subtitle),
            onClick = { viewModel.categorizeNow(recheckAll = false) },
            position = ListItemPosition.Middle,
            trailingIcon = Icons.Default.PlayArrow,
            enabled = enabled && !running,
        )
        SettingsNavItem(
            icon = Icons.Default.AutoAwesome,
            title = stringResource(R.string.claude_recheck_title),
            subtitle = stringResource(R.string.claude_recheck_subtitle),
            onClick = { viewModel.categorizeNow(recheckAll = true) },
            position = ListItemPosition.Middle,
            trailingIcon = Icons.Default.PlayArrow,
            enabled = enabled && !running,
        )
        SettingsNavItem(
            icon = Icons.Default.Key,
            title = stringResource(R.string.claude_test_title),
            subtitle = when (val st = runState) {
                ClaudeSettingsViewModel.RunState.Running -> stringResource(R.string.claude_running)
                ClaudeSettingsViewModel.RunState.KeyOk -> stringResource(R.string.claude_test_ok)
                is ClaudeSettingsViewModel.RunState.Failed -> st.message
                is ClaudeSettingsViewModel.RunState.Done ->
                    if (st.outcome.merchantsSent == 0) stringResource(R.string.claude_nothing_to_do)
                    else stringResource(R.string.claude_result, st.outcome.merchantsSent, st.outcome.merchantsFiled, st.outcome.transactionsMoved)
                ClaudeSettingsViewModel.RunState.Idle -> lastRun?.let { r ->
                    val time = android.text.format.DateUtils.getRelativeTimeSpanString(r.at).toString()
                    if (r.error != null) stringResource(R.string.claude_last_run_error, time, r.error)
                    else stringResource(R.string.claude_last_run, time, r.sent, r.filed, r.moved)
                } ?: stringResource(R.string.claude_last_run_never)
            },
            onClick = { viewModel.testKey() },
            position = if (filed.isEmpty()) ListItemPosition.Bottom else ListItemPosition.Middle,
            trailingIcon = Icons.Default.PlayArrow,
            enabled = hasKey && !running,
            problem = runState is ClaudeSettingsViewModel.RunState.Failed ||
                (runState == ClaudeSettingsViewModel.RunState.Idle && lastRun?.error != null),
        )
        if (filed.isNotEmpty()) {
            GroupedColumn(
                position = ListItemPosition.Bottom,
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.claude_filed_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                filed.take(20).forEach { f ->
                    Text(
                        text = stringResource(R.string.claude_filed_row, f.merchant, f.to, f.moved),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
