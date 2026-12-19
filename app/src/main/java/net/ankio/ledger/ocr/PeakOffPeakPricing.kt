package net.ankio.ledger.ocr

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset

/**
 * DeepSeek API 官方峰谷时段判定（UTC）：
 * - 高峰（1.0× 基准价）：周一至周五 01:00–04:00 UTC 与 06:00–10:00 UTC（北京时间 09:00–12:00、14:00–18:00）。
 * - 低谷（0.5× 五折）：其余全部时段及周末全天。
 */
object PeakOffPeakPricing {
    const val PEAK_MULTIPLIER = 1.0
    const val OFF_PEAK_MULTIPLIER = 0.5

    fun isDeepSeekModel(model: String, provider: String = ""): Boolean {
        val cleanModel = model.trim().lowercase()
        val cleanProvider = provider.trim().lowercase()
        return cleanProvider == "deepseek" ||
            cleanModel.startsWith("deepseek") ||
            cleanModel.contains("/deepseek")
    }

    fun isDeepSeekPeak(instant: Instant): Boolean {
        val utc = instant.atZone(ZoneOffset.UTC)
        val day = utc.dayOfWeek
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return false
        val hour = utc.hour
        return hour in 1..3 || hour in 6..9
    }

    fun multiplier(model: String, enabled: Boolean, at: Instant, provider: String = ""): Double {
        if (!enabled || !isDeepSeekModel(model, provider)) return PEAK_MULTIPLIER
        return if (isDeepSeekPeak(at)) PEAK_MULTIPLIER else OFF_PEAK_MULTIPLIER
    }
}
