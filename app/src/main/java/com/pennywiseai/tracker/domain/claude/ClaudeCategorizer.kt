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
import kotlinx.coroutines.CancellationException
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Files merchants into categories with Claude, using the user's own key.
 *
 * Per merchant Claude gets only a masked merchant name ([TransactionMasker]), whether money went
 * in or out, how many transactions there are, a typical amount with its currency and the latest
 * date, plus the category names. It never gets SMS text, account or card numbers, balances,
 * notes or references.
 *
 * Each answer is applied the way "remember this category" works in the app: the merchant is
 * mapped to the category for future SMS, and its past rows move with it. Merchants the user
 * filed themselves (a merchant mapping) are never touched.
 */
@Singleton
class ClaudeCategorizer @Inject constructor(
    private val settings: ClaudeSettingsStore,
    private val claude: ClaudeClient,
    private val transactions: TransactionRepository,
    private val categories: CategoryRepository,
    private val mappings: MerchantMappingRepository,
    private val database: PennyWiseDatabase,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
) {
    data class Outcome(val merchantsSent: Int, val merchantsFiled: Int, val transactionsMoved: Int)

    enum class Scope {
        /** New merchants in Others that haven't been sent yet (the automatic run). */
        NEW_IN_OTHERS,

        /** Every merchant the user hasn't filed themselves, whatever the app's guess was. */
        RECHECK_ALL,
    }

    private val lock = Mutex()

    /** @throws ClaudeClient.ClaudeException when Claude refuses or can't be reached (also recorded for Settings). */
    suspend fun run(scope: Scope): Outcome = lock.withLock {
        if (!settings.enabled.value) return Outcome(0, 0, 0)
        val apiKey = settings.apiKey() ?: return Outcome(0, 0, 0)
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            val outcome = runLocked(apiKey, scope)
            com.pennywiseai.tracker.data.diagnostics.Diagnostics.record(
                context,
                "claude run scope=$scope sent=${outcome.merchantsSent} filed=${outcome.merchantsFiled} moved=${outcome.transactionsMoved} ms=${android.os.SystemClock.elapsedRealtime() - started}"
            )
            if (outcome.merchantsSent > 0 || scope == Scope.RECHECK_ALL) {
                settings.recordRun(
                    ClaudeSettingsStore.RunReport(System.currentTimeMillis(), outcome.merchantsSent, outcome.merchantsFiled, outcome.transactionsMoved, null)
                )
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.pennywiseai.tracker.data.diagnostics.Diagnostics.record(context, "claude run scope=$scope failed ${e.javaClass.simpleName}")
            settings.recordRun(ClaudeSettingsStore.RunReport(System.currentTimeMillis(), 0, 0, 0, e.message ?: "Claude couldn't be reached."))
            throw e
        }
    }

    private suspend fun runLocked(apiKey: String, scope: Scope): Outcome {
        val others = BuiltinCategoryNames.current("Others")
        val userFiled = mappings.getAllMappingsAsMap().keys
        val claudeFiled = settings.filedMerchants()
        val asked = settings.alreadyAsked()

        val byMerchant = transactions.getAllTransactionsList()
            .asSequence()
            .filter { !it.isDeleted && it.transactionType in SORTABLE_TYPES }
            .filter { it.loanId == null && it.lentSharesTotal == null && it.transferPairId == null }
            .filter { it.merchantName.isNotBlank() && !LearnCategoryUseCase.isPlaceholderMerchant(it.merchantName) }
            .filter { it.merchantName !in userFiled || it.merchantName in claudeFiled }
            .filter {
                when (scope) {
                    Scope.NEW_IN_OTHERS -> it.category == others && it.merchantName !in asked
                    Scope.RECHECK_ALL -> it.merchantName !in claudeFiled
                }
            }
            .groupBy { it.merchantName }
        val pending = byMerchant.entries
            .sortedByDescending { (_, rows) -> rows.maxOf { it.dateTime } }
            .take(if (scope == Scope.RECHECK_ALL) MAX_MERCHANTS_RECHECK else MAX_MERCHANTS_PER_BATCH)
        if (pending.isEmpty()) return Outcome(0, 0, 0)

        val allCategories = categories.getAllCategories().first()
        val expenseNames = allCategories.filter { !it.isIncome && it.name != others }.map { it.name }
        val incomeNames = allCategories.filter { it.isIncome && it.name != others }.map { it.name }

        var filed = 0
        var moved = 0
        val log = mutableListOf<ClaudeSettingsStore.Filed>()
        for (batch in pending.chunked(MAX_MERCHANTS_PER_BATCH)) {
            val items = buildJsonArray {
                batch.forEachIndexed { i, (merchant, rows) -> add(describe(i + 1, merchant, rows)) }
            }
            val prompt = buildString {
                appendLine("Expense categories: ${expenseNames.joinToString(", ")}")
                appendLine("Income categories: ${incomeNames.joinToString(", ")}")
                appendLine()
                appendLine("Merchants to file (names masked; amounts in the stated currency):")
                appendLine(items.toString())
            }
            val reply = claude.complete(apiKey, SYSTEM_PROMPT, prompt, maxTokens = 4096, model = ClaudeClient.SMART_MODEL)
            val answers = claude.extractJsonObject(reply) ?: JsonObject(emptyMap())

            class Move(val merchant: String, val category: String, val from: List<String>, val kinds: List<TransactionType>)
            val moves = batch.mapIndexedNotNull { i, (merchant, rows) ->
                val answer = answers[(i + 1).toString()]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapIndexedNotNull null
                val isIncome = rows.first().transactionType == TransactionType.INCOME
                val allowed = if (isIncome) incomeNames else expenseNames
                val category = allowed.firstOrNull { it.equals(answer, ignoreCase = true) } ?: return@mapIndexedNotNull null
                val kinds = if (isIncome) listOf(TransactionType.INCOME) else listOf(TransactionType.EXPENSE, TransactionType.CREDIT)
                val fromCategories = rows.filter { it.transactionType in kinds }.map { it.category }.distinct().filter { it != category }
                Move(merchant, category, fromCategories, kinds)
            }
            // The whole batch in one write: open screens reload once, not once per merchant.
            val counts = database.withTransaction {
                moves.map { m ->
                    mappings.setMapping(m.merchant, m.category)
                    m.from.sumOf { from ->
                        transactions.moveCategory(transactions.getMovableMerchantRowIds(m.merchant, from, m.kinds), from, m.category)
                    }
                }
            }
            moves.zip(counts).forEach { (m, count) ->
                filed++
                moved += count
                log += ClaudeSettingsStore.Filed(m.merchant, m.from.joinToString(", ").ifEmpty { m.category }, m.category, count, System.currentTimeMillis())
            }
            settings.markAsked(batch.map { it.key })
        }
        settings.recordFiled(log)
        return Outcome(pending.size, filed, moved)
    }

    private fun describe(number: Int, merchant: String, rows: List<TransactionEntity>) = buildJsonObject {
        val latest = rows.maxBy { it.dateTime }
        val sameCurrency = rows.filter { it.currency == latest.currency }.map { it.amount }.sorted()
        val typical = sameCurrency[sameCurrency.size / 2].setScale(2, RoundingMode.HALF_UP)
        put("n", number)
        put("merchant", TransactionMasker.maskMerchant(merchant))
        put("kind", if (latest.transactionType == TransactionType.INCOME) "money in" else "money out")
        put("transactions", rows.size)
        put("typical_amount", typical.stripTrailingZeros().toPlainString())
        put("currency", latest.currency)
        put("latest_date", latest.dateTime.format(DateTimeFormatter.ISO_LOCAL_DATE))
        put("current_category", latest.category)
        if (rows.size >= 3 && sameCurrency.first().compareTo(sameCurrency.last()) == 0 && typical > BigDecimal.ZERO) put("note", "same amount every time")
    }

    private companion object {
        const val MAX_MERCHANTS_PER_BATCH = 60
        const val MAX_MERCHANTS_RECHECK = 300
        val SORTABLE_TYPES = setOf(TransactionType.EXPENSE, TransactionType.CREDIT, TransactionType.INCOME)

        val SYSTEM_PROMPT = """
            You file personal bank transactions into budget categories for someone living in Dubai, UAE.
            Merchant names come from UAE bank SMS alerts and are often truncated to about 20 characters,
            in capitals, with a branch or store number, and sometimes a payment processor prefix:
            "QLUB*", "NOMOD-", "NI*", "SQ *", "PAYBY", "CAREEM", "TABBY", "TAMARA", "STRIPE".
            Look past the prefix to the actual business.

            UAE context that helps:
            - Fuel: ADNOC, ENOC, EPPCO, EMARAT.
            - Groceries: Carrefour, Lulu, Spinneys, Waitrose, Choithrams, Union Coop, Al Maya, Viva, Grandiose, Grand Mart, West Zone, Nesto, Kibsons.
            - Food delivery: Talabat, Deliveroo, Noon Food, Keeta, Careem Food; quick commerce: Noon Minutes, Careem Quik, InstaShop.
            - Transport: Careem, Uber, Dubai Taxi, Aman Taxi, Tawasul, Arabia Taxi, RTA, Nol, Salik (tolls), Mawaqif and Parkin (parking), airport parking.
            - Utilities and bills: DEWA, SEWA, ADDC, Empower, Etisalat/e&, du, Virgin Mobile.
            - Government and fees: DubaiNow, Amer, Tasheel, ICP, GDRFA, Dubai Police fines, Emirates ID.
            - Entertainment and leisure: Vox, Reel, Novo cinemas, Global Village, Louvre Abu Dhabi, Yas Island parks, Ethara (Yas Marina events), Dubai Parks.
            - Shopping: Noon, Amazon.ae, Namshi, Sharaf DG, Ace, IKEA, Centrepoint, Max, Home Centre.
            - Liquor stores (Bottle Store, MMI, African + Eastern) are drinks, not groceries.
            For money in, salary, refunds, cashback and transfers from people are the usual cases.

            Pick exactly one category name from the list for each merchant's kind: money out uses an
            expense category, money in uses an income category. Copy the name exactly as listed.
            current_category is the app's own guess and may be wrong; change it when you're confident.
            If you genuinely can't tell what the business is, leave that number out.
            Reply with only a JSON object mapping each number (as a string) to a category name,
            for example {"1": "Food & Dining", "3": "Transportation"}. No other text.
        """.trimIndent()
    }
}
