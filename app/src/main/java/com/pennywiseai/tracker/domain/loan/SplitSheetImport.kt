package com.pennywiseai.tracker.domain.loan

import com.pennywiseai.tracker.data.claude.ClaudeClient
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Imports a split sheet in any layout. A sheet already in the "Date, Amount, <Name> Share" layout
 * is read on the phone. Any other layout (split percentages only, one column per person, other
 * date formats) is rewritten into that layout by Claude first, when the user has turned Claude on;
 * the rows are then matched and split on the phone exactly as before.
 */
@Singleton
class SplitSheetImport @Inject constructor(
    private val importer: SplitCsvImporter,
    private val claude: ClaudeClient,
    private val settings: ClaudeSettingsStore,
) {
    data class Outcome(val result: SplitCsvImporter.Result, val readByClaude: Boolean)

    enum class Problem { NOT_A_SPLIT_SHEET, NEEDS_CLAUDE, CLAUDE_COULD_NOT_READ }

    class ImportProblem(val problem: Problem, cause: Throwable? = null) : Exception(problem.name, cause)

    suspend fun import(csv: String): Outcome {
        if (readable(csv)) return Outcome(importer.import(csv), readByClaude = false)
        val key = settings.apiKey()?.takeIf { settings.enabled.value } ?: throw ImportProblem(Problem.NEEDS_CLAUDE)
        val rewritten = try {
            stripFences(claude.complete(key, SYSTEM_PROMPT, prompt(csv), maxTokens = 8192, model = ClaudeClient.SMART_MODEL))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ImportProblem(Problem.CLAUDE_COULD_NOT_READ, e)
        }
        if (rewritten.trim() == NO_SPLITS) throw ImportProblem(Problem.NOT_A_SPLIT_SHEET)
        if (!readable(rewritten)) throw ImportProblem(Problem.CLAUDE_COULD_NOT_READ)
        return Outcome(importer.import(rewritten), readByClaude = true)
    }

    private fun readable(csv: String): Boolean = try {
        SplitCsvParser.parse(csv).rows.isNotEmpty()
    } catch (e: IllegalArgumentException) {
        false
    }

    private fun prompt(csv: String): String {
        val lines = csv.lineSequence().take(MAX_LINES).joinToString("\n")
        return lines.take(MAX_CHARS)
    }

    private fun stripFences(reply: String): String =
        reply.trim().removePrefix("```csv").removePrefix("```").removeSuffix("```").trim()

    private companion object {
        const val MAX_LINES = 400
        const val MAX_CHARS = 60_000
        const val NO_SPLITS = "NO_SPLITS"

        val SYSTEM_PROMPT = """
            You convert a shared-expenses sheet, given as CSV, into a fixed CSV layout. The phone's
            owner paid every row; other people owe the owner their share of it.

            Output only CSV, no commentary and no code fences, with this header:
            Date,Amount,Currency,Merchant,<Name> Share[,<Name> Share...]
            - One "<Name> Share" column per person other than the owner. Leave out any column for
              the owner, such as "Me", "My share", "You" or "Self".
            - Date as yyyy-MM-dd. Amount is what the owner paid, a plain number with no symbols or
              thousands separators. Currency is the 3-letter code; use the sheet's currency, or
              leave it empty if the sheet never says.
            - A share is what that person owes for the row, as a plain number. If the sheet gives a
              percentage or a fraction instead, compute amount × percentage, rounded to 2 decimals.
              If a row is split equally among N named people including the owner, each other
              person's share is amount / N.
            - Leave a share empty when that person owes nothing for the row. Skip totals, headers,
              notes and blank rows. Keep every expense row, in the sheet's order.
            - If the sheet has no expenses shared with anyone, output exactly: NO_SPLITS
        """.trimIndent()
    }
}
