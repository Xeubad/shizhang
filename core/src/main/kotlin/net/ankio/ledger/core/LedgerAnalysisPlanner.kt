package net.ankio.ledger.core

import java.math.BigDecimal
import java.math.RoundingMode

/** Decisions based on comparable ledger evidence, independent of storage and presentation. */
object LedgerAnalysisPlanner {
    data class CashFlow(val income: Long, val expense: Long) {
        val balance get() = Math.subtractExact(income, expense)
        val balanceRate: BigDecimal? get() = if (income > 0) {
            BigDecimal.valueOf(balance).movePointRight(2)
                .divide(BigDecimal.valueOf(income), 2, RoundingMode.HALF_UP).stripTrailingZeros()
        } else null
    }

    enum class SavingsCheck { INCOME_SOURCES, EXPENSE_ATTRIBUTION }

    data class Savings(val current: CashFlow, val base: CashFlow?) {
        val incomeChange get() = base?.let { Math.subtractExact(current.income, it.income) }
        val expenseChange get() = base?.let { Math.subtractExact(current.expense, it.expense) }
        val balanceChange get() = base?.let { Math.subtractExact(current.balance, it.balance) }

        val checks: List<SavingsCheck> get() = buildList {
            if ((balanceChange ?: 0) < 0) {
                if (requireNotNull(incomeChange) < 0) add(SavingsCheck.INCOME_SOURCES)
                if (requireNotNull(expenseChange) > 0) add(SavingsCheck.EXPENSE_ATTRIBUTION)
            }
        }
    }

    fun savings(current: CashFlow, comparableBases: List<CashFlow>): Savings {
        val base = comparableBases.takeIf { it.isNotEmpty() }?.let { periods ->
            // Round each component before subtracting so the displayed balance reconciles to the cent.
            fun average(amount: (CashFlow) -> Long) = periods.fold(BigDecimal.ZERO) { sum, period ->
                sum + BigDecimal.valueOf(amount(period))
            }.divide(BigDecimal.valueOf(periods.size.toLong()), 0, RoundingMode.HALF_UP).longValueExact()
            CashFlow(average(CashFlow::income), average(CashFlow::expense))
        }
        return Savings(current, base)
    }

    data class Frequency(val countChange: Int?, val averageChange: Int?)

    fun frequency(current: GroupTotal, bases: GroupTotal, basePeriods: Int, equalDurations: Boolean): Frequency {
        require(basePeriods > 0)
        val count = if (equalDurations) {
            BigDecimal.valueOf(current.count).multiply(BigDecimal.valueOf(basePeriods.toLong()))
                .compareTo(BigDecimal.valueOf(bases.count))
        } else null
        val average = if (current.count > 0 && bases.count > 0) {
            BigDecimal.valueOf(current.cents).multiply(BigDecimal.valueOf(bases.count))
                .compareTo(BigDecimal.valueOf(bases.cents).multiply(BigDecimal.valueOf(current.count)))
        } else null
        return Frequency(count, average)
    }
}
