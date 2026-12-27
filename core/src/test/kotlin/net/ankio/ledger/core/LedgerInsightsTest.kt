package net.ankio.ledger.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerInsightsTest {
    @Test fun combinesBothPeriodsAndOrdersTiesByName() {
        val now = mapOf("B" to GroupTotal(18000, 1), "A" to GroupTotal(48000, 16))
        val base = mapOf("A" to GroupTotal(30000, 10), "C" to GroupTotal(5000, 1))
        val change = LedgerInsights.changes(now, listOf(base))
        assertEquals(listOf("A", "B", "C"), change.groups.map { it.key })
        assertEquals(listOf(18000L, 18000L, -5000L), change.groups.map { it.delta })
        assertEquals(31000L, change.delta)
        assertEquals(3000L, change.groups.first().current.averageCents)
        assertEquals(3000L, change.groups.first().baseTotal.averageCents)
        assertNull(change.groups.last().current.averageCents)
        assertEquals(51L, GroupTotal(101, 2).averageCents)
    }

    @Test fun remainderIncludesHiddenChangesAndRounding() {
        val base = mapOf("A" to GroupTotal(1, 1), "B" to GroupTotal(1, 1))
        val change = LedgerInsights.changes(emptyMap(), listOf(base, emptyMap(), emptyMap()))
        assertEquals(-1L, change.delta)
        assertEquals(-1L, change.otherDelta)
        val many = LedgerInsights.changes((1..6).associate { "$it" to GroupTotal(it.toLong(), 1) }, listOf(emptyMap()))
        assertEquals(listOf(6L, 5L, 4L), many.groups.map { it.delta })
        assertEquals(6L, many.otherDelta)
        assertEquals(many.delta, many.groups.sumOf { it.delta } + many.otherDelta)
        val fraction = LedgerInsights.changes(base, listOf(base, base, base + ("C" to GroupTotal(1, 1))))
        assertEquals(0L, fraction.delta)
        assertEquals("lower", fraction.trend)
    }

    @Test fun forecastRequiresAFullWeekOfPositiveSpendingAndRoundsOnlyOnce() {
        assertNull(LedgerInsights.forecastCents(123, 6, 31))
        assertNull(LedgerInsights.forecastCents(0, 8, 31))
        assertEquals(300000L, LedgerInsights.forecastCents(100000, 10, 30))
        assertEquals(293L, LedgerInsights.forecastCents(101, 10, 29))
        assertEquals(123L, LedgerInsights.forecastCents(123, 28, 28))
        assertEquals(Long.MAX_VALUE, LedgerInsights.forecastCents(Long.MAX_VALUE, 31, 31))
    }

    @Test fun budgetChecksActualLimitAndAlertWithoutPercentRounding() {
        assertNull(LedgerInsights.budget(0, 1000, 80))
        val status = requireNotNull(LedgerInsights.budget(200000, 125000, 80))
        assertEquals(75000L, status.remaining)
        assertFalse(status.alert)
        assertTrue(requireNotNull(LedgerInsights.budget(100, 80, 80)).alert)
        assertFalse(requireNotNull(LedgerInsights.budget(101, 80, 80)).alert)
        assertEquals(-1L, requireNotNull(LedgerInsights.budget(100, 101, 100)).remaining)
    }
}
