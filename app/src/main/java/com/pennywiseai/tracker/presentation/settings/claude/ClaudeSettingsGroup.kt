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
        SettingsNavItem(
            icon = Icons.Default.Category,
            title = stringResource(R.string.claude_run_title),
            subtitle = when (val s = runState) {
                ClaudeSettingsViewModel.RunState.Idle -> stringResource(R.string.claude_run_subtitle)
                ClaudeSettingsViewModel.RunState.Running -> stringResource(R.string.claude_running)
                is ClaudeSettingsViewModel.RunState.Done ->
                    if (s.outcome.merchantsSent == 0) stringResource(R.string.claude_nothing_to_do)
                    else stringResource(R.string.claude_result, s.outcome.merchantsSent, s.outcome.merchantsFiled, s.outcome.transactionsMoved)
                is ClaudeSettingsViewModel.RunState.Failed -> s.message
            },
            onClick = { viewModel.categorizeNow() },
            position = ListItemPosition.Bottom,
            trailingIcon = Icons.Default.PlayArrow,
            enabled = enabled && runState != ClaudeSettingsViewModel.RunState.Running,
            problem = runState is ClaudeSettingsViewModel.RunState.Failed
        )
    }
}
