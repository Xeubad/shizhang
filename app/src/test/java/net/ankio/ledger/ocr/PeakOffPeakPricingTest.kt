package net.ankio.ledger.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PeakOffPeakPricingTest {
    @Test
    fun `weekday UTC peak windows match official schedule`() {
        // 2026-12-21 is Monday
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T00:59:59Z")))
        assertTrue(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T01:00:00Z")))
        assertTrue(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T03:59:59Z")))
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T04:00:00Z")))
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T05:59:59Z")))
        assertTrue(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T06:00:00Z")))
        assertTrue(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T09:59:59Z")))
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(Instant.parse("2026-12-21T10:00:00Z")))
    }

    @Test
    fun `weekends are always off-peak and multiplier applies only to deepseek when enabled`() {
        // 2026-12-19 is Saturday, 2026-12-20 is Sunday
        val satPeakHour = Instant.parse("2026-12-19T02:00:00Z")
        val sunPeakHour = Instant.parse("2026-12-20T07:00:00Z")
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(satPeakHour))
        assertFalse(PeakOffPeakPricing.isDeepSeekPeak(sunPeakHour))

        assertEquals(0.5, PeakOffPeakPricing.multiplier("deepseek-chat", true, satPeakHour), 0.0001)
        assertEquals(1.0, PeakOffPeakPricing.multiplier("deepseek-chat", false, satPeakHour), 0.0001)
        assertEquals(1.0, PeakOffPeakPricing.multiplier("gpt-4o", true, satPeakHour), 0.0001)
        assertEquals(1.0, PeakOffPeakPricing.multiplier("deepseek-chat", true, Instant.parse("2026-12-21T02:00:00Z")), 0.0001)
    }
}
