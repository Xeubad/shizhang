package net.ankio.ledger.core

import net.ankio.ledger.core.LedgerAnalysisPlanner.CashFlow
import net.ankio.ledger.core.LedgerAnalysisPlanner.SavingsCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LedgerAnalysisPlannerTest {
    @Test fun lowerIncomeAndHigherExpensesExplainTheDeclineExactlyOnce() {
        val analysis = LedgerAnalysisPlanner.savings(CashFlow(450_000, 330_000), listOf(CashFlow(500_000, 300_000)))
        assertEquals(120_000L, analysis.current.balance)
        assertEquals(200_000L, analysis.base?.balance)
        assertEquals(-50_000L, analysis.incomeChange)
        assertEquals(30_000L, analysis.expenseChange)
        assertEquals(-80_000L, analysis.balanceChange)
        assertEquals(listOf(SavingsCheck.INCOME_SOURCES, SavingsCheck.EXPENSE_ATTRIBUTION), analysis.checks)
    }

    @Test fun picksOnlyAdverseComponentsAndStopsWhenBalanceDidNotFall() {
        val base = listOf(CashFlow(10_000, 5_000))
        assertEquals(listOf(SavingsCheck.INCOME_SOURCES), LedgerAnalysisPlanner.savings(CashFlow(6_000, 4_000), base).checks)
        assertEquals(listOf(SavingsCheck.EXPENSE_ATTRIBUTION), LedgerAnalysisPlanner.savings(CashFlow(11_000, 7_000), base).checks)
        assertEquals(emptyList<SavingsCheck>(), LedgerAnalysisPlanner.savings(CashFlow(11_000, 6_000), base).checks)
    }

    @Test fun missingHistoryAndZeroIncomeSkipUndefinedComparisons() {
        val analysis = LedgerAnalysisPlanner.savings(CashFlow(0, 12_300), emptyList())
        assertEquals(-12_300L, analysis.current.balance)
        assertNull(analysis.current.balanceRate)
        assertNull(analysis.balanceChange)
        assertEquals(emptyList<SavingsCheck>(), analysis.checks)
        assertEquals("-50", CashFlow(100, 150).balanceRate?.toPlainString())
    }

    @Test fun roundedBaselineComponentsReconcileWithDisplayedBalance() {
        val analysis = LedgerAnalysisPlanner.savings(CashFlow(4, 1), listOf(CashFlow(1, 0), CashFlow(1, 1), CashFlow(0, 0)))
        assertEquals(1L, analysis.base?.balance)
        assertEquals(2L, analysis.balanceChange)
        assertEquals(analysis.balanceChange, requireNotNull(analysis.incomeChange) - requireNotNull(analysis.expenseChange))
    }

    @Test fun frequencyAndAveragePriceUseExactComparisonAndComparableDurations() {
        val moreSmallPurchases = LedgerAnalysisPlanner.frequency(GroupTotal(301, 3), GroupTotal(200, 2), 1, true)
        assertEquals(1, moreSmallPurchases.countChange)
        assertEquals(1, moreSmallPurchases.averageChange)
        val unequalPeriods = LedgerAnalysisPlanner.frequency(GroupTotal(303, 3), GroupTotal(200, 2), 1, false)
        assertNull(unequalPeriods.countChange)
        assertEquals(1, unequalPeriods.averageChange)
        val zeroBaseline = LedgerAnalysisPlanner.frequency(GroupTotal(5_000, 1), GroupTotal(), 1, true)
        assertEquals(1, zeroBaseline.countChange)
        assertNull(zeroBaseline.averageChange)
    }
}
