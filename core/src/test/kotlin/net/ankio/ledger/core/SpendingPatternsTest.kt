package net.ankio.ledger.core

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpendingPatternsTest {
    @Test fun anomalyChecksBothThresholdsAndExactMedian() {
        assertNull(SpendingPatterns.reference(List(7) { 200L } + listOf(0L, -10L)))
        val low = requireNotNull(SpendingPatterns.reference(List(8) { 200L }))
        assertFalse(low.unusual(10199))
        assertTrue(low.unusual(10200))
        val high = requireNotNull(SpendingPatterns.reference(List(4) { 6000L } + List(4) { 6001L }))
        assertFalse(high.unusual(18001))
        assertTrue(high.unusual(18002))
        assertEquals(6001L, high.medianCents)
    }

    private fun series(vararg dates: String) = dates.mapIndexed { i, day ->
        SpendingPatterns.Payment(i.toLong(), LocalDate.parse(day), "合成音乐商店", 1599L)
    }

    @Test fun recurringAlignsShortMonthsAndAcceptsThreeDayShift() {
        val dates = series("2023-12-31", "2024-01-31", "2024-02-29", "2024-03-28")
        assertEquals(dates, SpendingPatterns.recurring(dates.reversed()).single())
        assertEquals(3, SpendingPatterns.recurring(series("2026-01-11", "2026-02-08", "2026-03-14")).single().size)
    }

    @Test fun skipsGapsDriftAmbiguousAndGenericMerchants() {
        val dates = series("2024-01-10", "2024-02-10", "2024-03-10")
        for (sample in listOf(
            dates.drop(1), dates + dates[1].copy(id = 42), dates.map { it.copy(merchant = "支付宝支出") },
            dates.take(2) + dates.last().copy(cents = 1600),
            series("2024-01-10", "2024-03-10", "2024-04-10"),
            series("2024-01-10", "2024-02-13", "2024-03-16"),
        )) assertTrue(SpendingPatterns.recurring(sample).isEmpty())
    }
}
