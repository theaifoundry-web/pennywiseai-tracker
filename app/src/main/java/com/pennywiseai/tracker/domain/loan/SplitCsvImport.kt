package com.pennywiseai.tracker.domain.loan

import com.pennywiseai.tracker.data.database.entity.TransactionEntity
import com.pennywiseai.tracker.data.repository.LoanRepository
import com.pennywiseai.tracker.data.repository.TransactionRepository
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads a shared-expenses sheet exported as CSV and splits the matching transactions with the
 * people in it, through the same "Split with" path as the transaction screen.
 *
 * The sheet needs a header row with a date column, an amount column and one or more share
 * columns named after a person ("Swapnil Share", "Swapnil's share"), each holding what that
 * person owes for the row. A merchant/payee column and a currency column help matching but are
 * optional; other columns are ignored, as are rows above the header (titles, totals).
 */
object SplitCsvParser {
    data class Row(
        val line: Int,
        val date: LocalDate,
        val amount: BigDecimal,
        val currency: String?,
        val merchant: String?,
        val shares: Map<String, BigDecimal>,
    )

    data class Parsed(val rows: List<Row>, val people: List<String>, val skipped: List<String>)

    private val SHARE_HEADER = Regex("""^\s*(.+?)(?:'s|’s)?\s+share\s*$""", RegexOption.IGNORE_CASE)
    private val DATE_FORMATS = listOf("dd MMM yyyy", "d MMM yyyy", "yyyy-MM-dd", "dd/MM/yyyy", "d/M/yyyy", "dd-MM-yyyy", "dd MMM yy", "d-MMM-yyyy")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    fun parse(csv: String): Parsed {
        val lines = csvRows(csv)
        val headerIndex = lines.indexOfFirst { row ->
            val lower = row.map { it.trim().lowercase() }
            lower.any { it == "date" } && lower.any { it.contains("amount") } && row.any { SHARE_HEADER.matches(it) }
        }
        require(headerIndex >= 0) { "No header row with Date, Amount and a \"<Name> Share\" column" }
        val header = lines[headerIndex].map { it.trim() }
        val dateCol = header.indexOfFirst { it.equals("date", ignoreCase = true) }
        val amountCol = header.indexOfFirst { it.lowercase().contains("amount") && !SHARE_HEADER.matches(it) }
        val currencyCol = header.indexOfFirst { it.equals("currency", ignoreCase = true) }
        val merchantCol = header.indexOfFirst { h -> listOf("merchant", "payee", "description").any { h.lowercase().contains(it) } }
        val shareCols = header.mapIndexedNotNull { i, h -> SHARE_HEADER.matchEntire(h)?.let { i to it.groupValues[1].trim() } }

        val rows = mutableListOf<Row>()
        val skipped = mutableListOf<String>()
        for (i in headerIndex + 1 until lines.size) {
            val cells = lines[i]
            fun cell(c: Int) = cells.getOrNull(c)?.trim().orEmpty()
            if (cells.all { it.isBlank() }) continue
            val date = parseDate(cell(dateCol))
            val amount = parseAmount(cell(amountCol))
            if (date == null || amount == null || amount.signum() <= 0) {
                skipped += "Line ${i + 1}: no readable date or amount"
                continue
            }
            val shares = shareCols.mapNotNull { (c, name) -> parseAmount(cell(c))?.takeIf { it.signum() > 0 }?.let { name to it } }.toMap()
            if (shares.isEmpty()) continue
            rows += Row(
                line = i + 1,
                date = date,
                amount = amount,
                currency = cell(currencyCol).uppercase().takeIf { it.length == 3 },
                merchant = cell(merchantCol).ifBlank { null },
                shares = shares,
            )
        }
        return Parsed(rows, shareCols.map { it.second }, skipped)
    }

    fun parseDate(raw: String): LocalDate? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        for (f in DATE_FORMATS) {
            try {
                return LocalDate.parse(s, f)
            } catch (_: DateTimeParseException) {
            }
        }
        return null
    }

    fun parseAmount(raw: String): BigDecimal? =
        raw.replace(Regex("""[^0-9.\-]"""), "").takeIf { it.isNotEmpty() && it != "." && it != "-" }?.toBigDecimalOrNull()

    /** RFC 4180-ish: quoted cells, doubled quotes, commas and newlines inside quotes. */
    fun csvRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        val s = text.removePrefix("﻿")
        while (i < s.length) {
            val c = s[i]
            when {
                quoted && c == '"' && s.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { row.add(cell.toString()); cell.clear() }
                !quoted && (c == '\n' || c == '\r') -> {
                    if (c == '\r' && s.getOrNull(i + 1) == '\n') i++
                    row.add(cell.toString()); cell.clear()
                    rows.add(row); row = mutableListOf()
                }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }
}

@Singleton
class SplitCsvImporter @Inject constructor(
    private val transactions: TransactionRepository,
    private val loans: LoanRepository,
) {
    data class Result(
        val split: Int,
        val alreadySplit: Int,
        val unmatched: List<String>,
        val owedByPerson: Map<String, Map<String, BigDecimal>>, // person -> currency -> amount
    )

    suspend fun import(csv: String): Result {
        val parsed = SplitCsvParser.parse(csv)
        val all = transactions.getAllTransactionsList().filter { !it.isDeleted && SplitRules.isBill(it.transactionType) }
        val used = HashSet<Long>()
        var split = 0
        var already = 0
        val unmatched = mutableListOf<String>()
        val owed = mutableMapOf<String, MutableMap<String, BigDecimal>>()

        for (row in parsed.rows) {
            val match = bestMatch(row, all, used)
            if (match == null) {
                unmatched += "${row.date} ${row.merchant.orEmpty()} ${row.amount}".trim()
                continue
            }
            used += match.id
            val existing = loans.observeSplitOnce(match.id)
            val wanted = existing.toMutableMap()
            var changed = false
            for ((person, amount) in row.shares) {
                if (wanted[person]?.compareTo(amount) != 0) {
                    wanted[person] = amount
                    changed = true
                }
            }
            if (!changed) {
                already++
            } else {
                loans.saveSplit(match.id, wanted.map { (p, a) -> SplitShare(p, a) })
                split++
            }
            row.shares.forEach { (person, amount) ->
                val byCurrency = owed.getOrPut(person) { mutableMapOf() }
                byCurrency[match.currency] = (byCurrency[match.currency] ?: BigDecimal.ZERO) + amount
            }
        }
        return Result(split, already, unmatched + parsed.skipped, owed)
    }

    /** Same amount and currency, within a day of the sheet's date; the closest merchant name wins ties. */
    private fun bestMatch(row: SplitCsvParser.Row, all: List<TransactionEntity>, used: Set<Long>): TransactionEntity? {
        val candidates = all.filter { t ->
            t.id !in used &&
                t.amount.compareTo(row.amount) == 0 &&
                (row.currency == null || t.currency.equals(row.currency, ignoreCase = true)) &&
                kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(row.date, t.dateTime.toLocalDate())) <= 1
        }
        if (candidates.size <= 1) return candidates.firstOrNull()
        val words = row.merchant.orEmpty().lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        return candidates.maxWith(
            compareBy<TransactionEntity> { t -> words.count { t.merchantName.lowercase().contains(it) } }
                .thenBy { t -> -kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(row.date, t.dateTime.toLocalDate())) }
        )
    }
}
