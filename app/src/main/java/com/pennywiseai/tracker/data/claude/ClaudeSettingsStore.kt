package com.pennywiseai.tracker.data.claude

import android.content.Context
import com.pennywiseai.tracker.core.DeviceSecretBox
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user's own Claude API key and the switches that let the app use it.
 *
 * The key is sealed with an AES-GCM key held in the Android Keystore ([DeviceSecretBox]) and the
 * sealed text lives in `noBackupFilesDir`, so it is never copied off the phone by Android backup or
 * device transfer, and is never in the app's own backup file. Nothing is sent to Claude unless a
 * key is saved AND [enabled] is on; both start off.
 */
@Singleton
class ClaudeSettingsStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val keyFile get() = File(context.noBackupFilesDir, KEY_FILE)

    private val _hasKey = MutableStateFlow(keyFile.exists())
    val hasKey: StateFlow<Boolean> = _hasKey.asStateFlow()

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false) && keyFile.exists())
    /** Claude categorisation is on. Always false without a saved key. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _autoCategorize = MutableStateFlow(prefs.getBoolean(KEY_AUTO, true))
    /** New transactions left in Others are sent for a category without a tap (only while [enabled]). */
    val autoCategorize: StateFlow<Boolean> = _autoCategorize.asStateFlow()

    /** The last 4 characters of the saved key, for "Key saved (…abcd)". Never the whole key. */
    fun keyHint(): String? = apiKey()?.takeLast(4)

    /** The key, opened for one request. Null when none is saved or it can't be opened. */
    fun apiKey(): String? {
        val file = keyFile
        if (!file.exists()) return null
        return runCatching { DeviceSecretBox.open(file.readText(), KEY_ALIAS) }.getOrNull()
    }

    @Synchronized
    fun saveKey(key: String) {
        val trimmed = key.trim()
        require(trimmed.isNotEmpty()) { "Empty key" }
        val tmp = File(context.noBackupFilesDir, "$KEY_FILE.tmp")
        tmp.writeText(DeviceSecretBox.seal(trimmed, KEY_ALIAS))
        if (!tmp.renameTo(keyFile)) throw IllegalStateException("Could not store the key")
        _hasKey.value = true
    }

    /** Forgets the key: deletes the sealed file and the Keystore key that sealed it, and turns AI off. */
    @Synchronized
    fun removeKey() {
        keyFile.delete()
        runCatching { DeviceSecretBox.delete(KEY_ALIAS) }
        _hasKey.value = false
        setEnabled(false)
    }

    fun setEnabled(on: Boolean) {
        val value = on && keyFile.exists()
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        _enabled.value = value
    }

    fun setAutoCategorize(on: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, on).apply()
        _autoCategorize.value = on
    }

    /** What the last categorising run did, for Settings: "when · filed N" or the error it hit. */
    data class RunReport(val at: Long, val sent: Int, val filed: Int, val moved: Int, val error: String?)

    private val _lastRun = MutableStateFlow(readLastRun())
    val lastRun: StateFlow<RunReport?> = _lastRun.asStateFlow()

    private fun readLastRun(): RunReport? {
        val at = prefs.getLong(KEY_RUN_AT, 0L).takeIf { it > 0 } ?: return null
        return RunReport(
            at = at,
            sent = prefs.getInt(KEY_RUN_SENT, 0),
            filed = prefs.getInt(KEY_RUN_FILED, 0),
            moved = prefs.getInt(KEY_RUN_MOVED, 0),
            error = prefs.getString(KEY_RUN_ERROR, null),
        )
    }

    fun recordRun(report: RunReport) {
        prefs.edit()
            .putLong(KEY_RUN_AT, report.at)
            .putInt(KEY_RUN_SENT, report.sent)
            .putInt(KEY_RUN_FILED, report.filed)
            .putInt(KEY_RUN_MOVED, report.moved)
            .putString(KEY_RUN_ERROR, report.error)
            .apply()
        _lastRun.value = report
    }

    /** One merchant Claude filed: shown in Settings so it's clear what Claude changed. */
    data class Filed(val merchant: String, val from: String, val to: String, val moved: Int, val at: Long)

    private val _filed = MutableStateFlow(readFiled())
    val filed: StateFlow<List<Filed>> = _filed.asStateFlow()

    private fun readFiled(): List<Filed> = prefs.getString(KEY_FILED, null).orEmpty()
        .split(RECORD_SEP).filter { it.isNotBlank() }
        .mapNotNull { line ->
            val f = line.split(FIELD_SEP)
            if (f.size != 5) null else Filed(f[0], f[1], f[2], f[3].toIntOrNull() ?: 0, f[4].toLongOrNull() ?: 0L)
        }

    fun recordFiled(items: List<Filed>) {
        if (items.isEmpty()) return
        val all = (items + _filed.value).take(MAX_FILED)
        prefs.edit().putString(
            KEY_FILED,
            all.joinToString(RECORD_SEP) { listOf(it.merchant, it.from, it.to, it.moved, it.at).joinToString(FIELD_SEP) }
        ).apply()
        _filed.value = all
    }

    /** Merchants Claude has filed, so a recheck doesn't send them again. */
    fun filedMerchants(): Set<String> = _filed.value.mapTo(HashSet()) { it.merchant }

    /** Merchants already sent once, so a merchant Claude left in Others isn't sent again and again. */
    fun alreadyAsked(): Set<String> = prefs.getStringSet(KEY_ASKED, emptySet()).orEmpty()

    fun markAsked(merchants: Collection<String>) {
        if (merchants.isEmpty()) return
        val all = alreadyAsked() + merchants
        prefs.edit().putStringSet(KEY_ASKED, all.toSet()).apply()
    }

    /** Lets "Categorise now" try every merchant in Others again. */
    fun clearAsked() {
        prefs.edit().remove(KEY_ASKED).apply()
    }

    private companion object {
        const val PREFS = "claude_ai"
        const val KEY_FILE = "claude_api_key.sealed"
        const val KEY_ALIAS = "pennywise_claude_api_key"
        const val KEY_ENABLED = "enabled"
        const val KEY_AUTO = "auto_categorize"
        const val KEY_ASKED = "asked_merchants"
        const val KEY_RUN_AT = "last_run_at"
        const val KEY_RUN_SENT = "last_run_sent"
        const val KEY_RUN_FILED = "last_run_filed"
        const val KEY_RUN_MOVED = "last_run_moved"
        const val KEY_RUN_ERROR = "last_run_error"
        const val KEY_FILED = "filed_log"
        const val MAX_FILED = 200
        const val RECORD_SEP = "\u001e"
        const val FIELD_SEP = "\u001f"
    }
}
