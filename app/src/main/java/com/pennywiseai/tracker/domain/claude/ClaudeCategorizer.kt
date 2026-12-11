package com.pennywiseai.tracker.domain.claude

import com.pennywiseai.tracker.data.claude.ClaudeClient
import com.pennywiseai.tracker.data.claude.ClaudeSettingsStore
import com.pennywiseai.tracker.data.claude.TransactionMasker
import com.pennywiseai.tracker.data.database.PennyWiseDatabase
import com.pennywiseai.tracker.data.database.entity.TransactionEntity
import com.pennywiseai.tracker.data.database.entity.TransactionType
import com.pennywiseai.tracker.data.database.withTransaction
import com.pennywiseai.tracker.data.mapper.BuiltinCategoryNames
import com.pennywiseai.tracker.data.repository.CategoryRepository
import com.pennywiseai.tracker.data.repository.MerchantMappingRepository
import com.pennywiseai.tracker.data.repository.TransactionRepository
import com.pennywiseai.tracker.domain.usecase.LearnCategoryUseCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Files merchants that are still in Others using Claude, with the user's own key.
 *
 * Per merchant Claude gets only a masked merchant name ([TransactionMasker]), one recent amount
 * with its currency, the date and whether it was money in or out, plus the list of category
 * names. It never gets SMS text, account or card numbers, balances, notes or references.
 *
 * Each answer is applied the way "remember this category" works in the app: the merchant is
 * mapped to the category for future SMS, and its past rows still in Others move with it.
 */
@Singleton
class ClaudeCategorizer @Inject constructor(
    private val settings: ClaudeSettingsStore,
    private val claude: ClaudeClient,
    private val transactions: TransactionRepository,
    private val categories: CategoryRepository,
    private val mappings: MerchantMappingRepository,
    private val database: PennyWiseDatabase,
) {
    data class Outcome(val merchantsSent: Int, val merchantsFiled: Int, val transactionsMoved: Int)

    private val lock = Mutex()

    /**
     * @param retryAsked also send merchants sent before that Claude left in Others.
     * @throws ClaudeClient.ClaudeException when Claude refuses the request.
     */
    suspend fun categorizeOthers(retryAsked: Boolean = false): Outcome = lock.withLock {
        if (!settings.enabled.value) return Outcome(0, 0, 0)
        val apiKey = settings.apiKey() ?: return Outcome(0, 0, 0)
        if (retryAsked) settings.clearAsked()

        val others = BuiltinCategoryNames.current("Others")
        val asked = settings.alreadyAsked()
        val pending = transactions.getAllTransactionsList()
            .asSequence()
            .filter { !it.isDeleted && it.category == others && it.transactionType in SORTABLE_TYPES }
            .filter { it.merchantName.isNotBlank() && !LearnCategoryUseCase.isPlaceholderMerchant(it.merchantName) }
            .filter { it.merchantName !in asked }
            .groupBy { it.merchantName }
            .map { (_, rows) -> rows.maxBy { it.dateTime } }
            .sortedByDescending { it.dateTime }
            .take(MAX_MERCHANTS_PER_RUN)
            .toList()
        if (pending.isEmpty()) return Outcome(0, 0, 0)

        val allCategories = categories.getAllCategories().first()
        val expenseNames = allCategories.filter { !it.isIncome && it.name != others }.map { it.name }
        val incomeNames = allCategories.filter { it.isIncome && it.name != others }.map { it.name }

        // Numbered items: Claude answers by number, so the real merchant name never has to come back.
        val items = buildJsonArray {
            pending.forEachIndexed { i, t -> add(describe(i + 1, t)) }
        }
        val prompt = buildString {
            appendLine("Expense categories: ${expenseNames.joinToString(", ")}")
            appendLine("Income categories: ${incomeNames.joinToString(", ")}")
            appendLine()
            appendLine("Transactions (merchant names are masked; amounts are in the stated currency):")
            appendLine(items.toString())
        }
        val reply = claude.complete(apiKey, SYSTEM_PROMPT, prompt)
        val answers = claude.extractJsonObject(reply) ?: JsonObject(emptyMap())

        var filed = 0
        var moved = 0
        pending.forEachIndexed { i, t ->
            val answer = answers[(i + 1).toString()]?.jsonPrimitive?.contentOrNull?.trim() ?: return@forEachIndexed
            val isIncome = t.transactionType == TransactionType.INCOME
            val allowed = if (isIncome) incomeNames else expenseNames
            val category = allowed.firstOrNull { it.equals(answer, ignoreCase = true) } ?: return@forEachIndexed
            val kinds = if (isIncome) listOf(TransactionType.INCOME) else listOf(TransactionType.EXPENSE, TransactionType.CREDIT)
            moved += database.withTransaction {
                mappings.setMapping(t.merchantName, category)
                transactions.moveCategory(transactions.getMovableMerchantRowIds(t.merchantName, others, kinds), others, category)
            }
            filed++
        }
        settings.markAsked(pending.map { it.merchantName })
        Outcome(pending.size, filed, moved)
    }

    private fun describe(number: Int, t: TransactionEntity) = buildJsonObject {
        put("n", number)
        put("merchant", TransactionMasker.maskMerchant(t.merchantName))
        put("kind", if (t.transactionType == TransactionType.INCOME) "money in" else "money out")
        put("amount", t.amount.stripTrailingZeros().toPlainString())
        put("currency", t.currency)
        put("date", t.dateTime.format(DateTimeFormatter.ISO_LOCAL_DATE))
    }

    private companion object {
        const val MAX_MERCHANTS_PER_RUN = 60
        val SORTABLE_TYPES = setOf(TransactionType.EXPENSE, TransactionType.CREDIT, TransactionType.INCOME)

        val SYSTEM_PROMPT = """
            You sort personal bank transactions into budget categories. The user lives in the UAE,
            so expect UAE merchants, AED amounts and local brands, as well as international ones.
            For each transaction pick exactly one category name from the list for its kind: money
            out uses an expense category, money in uses an income category. Copy the name exactly.
            If you can't tell with reasonable confidence, leave that number out.
            Reply with only a JSON object mapping each number (as a string) to a category name,
            for example {"1": "Food & Dining", "3": "Transportation"}. No other text.
        """.trimIndent()
    }
}
