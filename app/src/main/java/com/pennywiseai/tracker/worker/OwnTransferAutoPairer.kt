package com.pennywiseai.tracker.worker

import android.util.Log
import com.pennywiseai.tracker.data.database.entity.TransactionEntity
import com.pennywiseai.tracker.data.database.entity.TransactionType
import com.pennywiseai.tracker.data.repository.AccountBalanceRepository
import com.pennywiseai.tracker.data.repository.TransactionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.Duration
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns money moved between the user's own accounts into a transfer instead of an expense plus
 * income. When one of your accounts is debited and another of your accounts is credited with the
 * same amount and currency within an hour, both SMS are the same money moving, so the pair is
 * linked as a transfer, exactly like "Between my accounts" on the transaction screen.
 *
 * Deliberately strict: both sides must name an account the app tracks as yours, at different
 * account numbers, and neither row may already be a split, a loan, a refund or a transfer.
 */
@Singleton
class OwnTransferAutoPairer @Inject constructor(
    private val transactions: TransactionRepository,
    private val balances: AccountBalanceRepository,
) {
    @OptIn(FlowPreview::class)
    suspend fun watch() {
        // Out of the way of the first screens after a cold start.
        delay(STARTUP_DELAY_MILLIS)
        // A count, not the rows: this re-runs on every write to the table.
        transactions.observeUnpairedIncomeCount()
            .distinctUntilChanged()
            .debounce(SETTLE_MILLIS)
            .collect {
                try {
                    val paired = pairRecent()
                    if (paired > 0) Log.i(TAG, "Linked $paired transfers between own accounts")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Own-transfer check skipped: ${e.message}")
                }
            }
    }

    suspend fun pairRecent(): Int {
        val own = balances.getAllLatestBalancesOnce()
            .filter { it.accountLast4.isNotBlank() }
            .mapTo(HashSet()) { key(it.bankName, it.accountLast4) }
        if (own.size < 2) return 0
        val now = LocalDateTime.now()
        val rows = transactions.getTransactionsBetweenDatesList(now.minusDays(LOOKBACK_DAYS), now.plusDays(1))
            .filter { it.isFree() && accountKey(it) in own }
        val expenses = rows.filter { it.transactionType == TransactionType.EXPENSE }
        val incomes = rows.filter { it.transactionType == TransactionType.INCOME }.toMutableList()
        var paired = 0
        for (expense in expenses.sortedBy { it.dateTime }) {
            val partner = incomes
                .filter { it.currency == expense.currency && it.amount.compareTo(expense.amount) == 0 }
                .filter { accountKey(it) != accountKey(expense) }
                .map { it to Duration.between(expense.dateTime, it.dateTime).abs() }
                .filter { (_, gap) -> gap <= WINDOW }
                .minByOrNull { (_, gap) -> gap }
                ?.first ?: continue
            if (transactions.markAsTransferPair(expense, partner)) {
                incomes.remove(partner)
                paired++
            }
        }
        return paired
    }

    private fun TransactionEntity.isFree() =
        !isDeleted && transferPairId == null && loanId == null && lentSharesTotal == null &&
            budgetImpactType == null && refundedTotal == null && refundLinkedTotal == null &&
            !accountNumber.isNullOrBlank() && !bankName.isNullOrBlank()

    private fun accountKey(t: TransactionEntity) = key(t.bankName.orEmpty(), t.accountNumber.orEmpty().takeLast(4))

    private fun key(bank: String, last4: String) = bank.trim().lowercase() + "|" + last4.trim().takeLast(4)

    private companion object {
        const val TAG = "OwnTransferAutoPairer"
        const val SETTLE_MILLIS = 5_000L
        const val STARTUP_DELAY_MILLIS = 15_000L
        const val LOOKBACK_DAYS = 120L
        val WINDOW: Duration = Duration.ofMinutes(60)
    }
}
