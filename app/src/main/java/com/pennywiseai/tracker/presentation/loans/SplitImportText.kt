package com.pennywiseai.tracker.presentation.loans

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.domain.loan.SplitSheetImport
import com.pennywiseai.tracker.utils.CurrencyFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reading a split sheet and describing the result, shared by People & splits and the chat. */
internal object SplitImportText {
    private const val MAX_FILE_BYTES = 2 * 1024 * 1024

    class FileProblem : Exception("file")

    suspend fun readFile(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        // Read at most one byte past the cap, so a huge file is refused without loading it.
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= MAX_FILE_BYTES) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: throw FileProblem()
        if (bytes.size > MAX_FILE_BYTES || bytes.isEmpty()) throw FileProblem()
        bytes.toString(Charsets.UTF_8)
    }

    suspend fun fileName(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    /** Stored in the chat and shown on screen, so amounts are written out even while hidden. */
    fun summary(context: Context, outcome: SplitSheetImport.Outcome): String = buildString {
        val r = outcome.result
        if (outcome.readByClaude) append(context.getString(R.string.split_import_read_by_claude)).append("\n\n")
        append(context.getString(R.string.split_import_done, r.split, r.alreadySplit))
        r.owedByPerson.forEach { (person, byCurrency) ->
            append("\n")
            append(
                context.getString(
                    R.string.split_import_owes,
                    person,
                    // One figure per currency: amounts in different currencies are never added.
                    byCurrency.entries.joinToString(" + ") { (cur, amt) ->
                        CurrencyFormatter.formatCurrency(amt, cur, maskIfHidden = false)
                    }
                )
            )
        }
        if (r.unmatched.isNotEmpty()) {
            append("\n\n")
            append(context.getString(R.string.split_import_unmatched, r.unmatched.size))
            r.unmatched.take(MAX_UNMATCHED_SHOWN).forEach { append("\n• ").append(it) }
        }
        if (r.split + r.alreadySplit > 0) append("\n\n").append(context.getString(R.string.split_import_where))
    }

    fun error(context: Context, e: Throwable): String = context.getString(
        when ((e as? SplitSheetImport.ImportProblem)?.problem) {
            SplitSheetImport.Problem.NOT_A_SPLIT_SHEET -> R.string.split_import_error_no_splits
            SplitSheetImport.Problem.NEEDS_CLAUDE -> R.string.split_import_error_needs_claude
            SplitSheetImport.Problem.CLAUDE_COULD_NOT_READ -> R.string.split_import_error_claude
            null -> if (e is FileProblem) R.string.split_import_error_file else R.string.split_import_error_generic
        }
    )

    private const val MAX_UNMATCHED_SHOWN = 15
}
