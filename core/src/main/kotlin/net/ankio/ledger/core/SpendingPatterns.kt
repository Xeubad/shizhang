package net.ankio.ledger.core

import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.abs

/** 本地筛查线索，不推断消费原因或修改账单。 */
object SpendingPatterns {
    const val MAX_SAMPLES = 5000
    const val MIN_HISTORY = 8

    class Reference internal constructor(private val doubleMedian: Long, val count: Int) {
        val medianCents = (doubleMedian + 1) / 2
        fun unusual(cents: Long): Boolean = cents in 1..Money.MAX_CENTS &&
            2 * cents >= 3 * doubleMedian && 2 * cents - doubleMedian >= 20000
    }

    fun reference(history: List<Long>): Reference? {
        require(history.size <= MAX_SAMPLES)
        val positive = history.filter { it in 1..Money.MAX_CENTS }.sorted()
        if (positive.size < MIN_HISTORY) return null
        // 偶数个样本的中位数可能含半分，判定前保留两倍值。
        return Reference(positive[(positive.size - 1) / 2] + positive[positive.size / 2], positive.size)
    }

    data class Payment(val id: Long, val date: LocalDate, val merchant: String, val cents: Long)

    /** 每个商户只返回最长的一段，同长度取最近的一段。以首笔为锚，防止逐月漂移。 */
    fun recurring(payments: List<Payment>): List<List<Payment>> {
        require(payments.size <= MAX_SAMPLES)
        return payments.filter { it.cents > 0 }.groupBy { it.merchant }.mapNotNull { (merchant, items) ->
            if (!isTrustedMerchant(merchant)) return@mapNotNull null
            val months = items.groupBy { YearMonth.from(it.date) }
            // 同月多笔无法唯一识别，保守排除常去商户。
            if (months.size < 3 || months.values.any { it.size > 1 }) return@mapNotNull null
            val sorted = items.sortedBy { it.date }
            var best = emptyList<Payment>()
            for ((start, anchor) in sorted.withIndex()) {
                val day = if (anchor.date.dayOfMonth == anchor.date.lengthOfMonth()) 31 else anchor.date.dayOfMonth
                var end = start + 1
                while (end < sorted.size) {
                    val next = sorted[end]
                    val month = YearMonth.from(anchor.date).plusMonths((end - start).toLong())
                    if (next.cents != anchor.cents || YearMonth.from(next.date) != month ||
                        abs(next.date.dayOfMonth - minOf(day, month.lengthOfMonth())) > 3) break
                    end++
                }
                if (end - start >= 3 && end - start >= best.size) best = sorted.subList(start, end)
            }
            best.takeIf { it.isNotEmpty() }
        }.sortedWith(compareByDescending<List<Payment>> { it.size }.thenBy { it.first().merchant })
    }
}
