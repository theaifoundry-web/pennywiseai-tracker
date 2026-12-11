package com.pennywiseai.tracker.presentation.settings.claude

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import com.pennywiseai.tracker.domain.claude.ClaudeCategorizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ClaudeSettingsViewModel @Inject constructor(
    private val store: ClaudeSettingsStore,
    private val categorizer: ClaudeCategorizer,
    private val claude: com.pennywiseai.tracker.data.claude.ClaudeClient,
) : ViewModel() {
    val hasKey: StateFlow<Boolean> = store.hasKey
    val enabled: StateFlow<Boolean> = store.enabled
    val autoCategorize: StateFlow<Boolean> = store.autoCategorize
    val lastRun: StateFlow<ClaudeSettingsStore.RunReport?> = store.lastRun
    val filed: StateFlow<List<ClaudeSettingsStore.Filed>> = store.filed

    private val _keyHint = MutableStateFlow<String?>(null)
    val keyHint: StateFlow<String?> = _keyHint.asStateFlow()

    sealed interface RunState {
        data object Idle : RunState
        data object Running : RunState
        data class Done(val outcome: ClaudeCategorizer.Outcome) : RunState
        data class Failed(val message: String) : RunState
        data object KeyOk : RunState
    }

    private val _runState = MutableStateFlow<RunState>(RunState.Idle)
    val runState: StateFlow<RunState> = _runState.asStateFlow()

    init {
        refreshHint()
    }

    private fun refreshHint() {
        viewModelScope.launch { _keyHint.value = withContext(Dispatchers.IO) { store.keyHint() } }
    }

    fun saveKey(key: String) {
        if (key.isBlank()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.saveKey(key) }
            refreshHint()
        }
    }

    fun removeKey() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.removeKey() }
            _keyHint.value = null
            _runState.value = RunState.Idle
        }
    }

    fun setEnabled(on: Boolean) = store.setEnabled(on)

    fun setAutoCategorize(on: Boolean) = store.setAutoCategorize(on)

    /** [recheckAll]: every merchant you haven't filed yourself; otherwise everything still in Others. */
    fun categorizeNow(recheckAll: Boolean) {
        if (_runState.value == RunState.Running) return
        _runState.value = RunState.Running
        viewModelScope.launch {
            _runState.value = try {
                val outcome = withContext(Dispatchers.IO) {
                    if (recheckAll) {
                        categorizer.run(ClaudeCategorizer.Scope.RECHECK_ALL)
                    } else {
                        store.clearAsked()
                        categorizer.run(ClaudeCategorizer.Scope.NEW_IN_OTHERS)
                    }
                }
                RunState.Done(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RunState.Failed(e.message ?: "Claude couldn't be reached. Check your connection.")
            }
        }
    }

    /** A tiny request, so a wrong key or no network shows up straight away. */
    fun testKey() {
        if (_runState.value == RunState.Running) return
        val key = store.apiKey() ?: return
        _runState.value = RunState.Running
        viewModelScope.launch {
            _runState.value = try {
                withContext(Dispatchers.IO) { claude.complete(key, "Reply with the single word OK.", "Test", maxTokens = 5) }
                RunState.KeyOk
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RunState.Failed(e.message ?: "Claude couldn't be reached. Check your connection.")
            }
        }
    }
}
