package net.ankio.ledger.core

import java.math.BigDecimal
import java.math.RoundingMode

/** 金额单位为分。合并多个月时先合计再除，客单价按实际笔数加权。 */
data class GroupTotal(val cents: Long = 0, val count: Long = 0) {
    val averageCents: Long? get() = if (count > 0) rounded(cents, count) else null
    operator fun plus(other: GroupTotal) = GroupTotal(
        Math.addExact(cents, other.cents), Math.addExact(count, other.count),
    )
}

private fun rounded(value: Long, divisor: Long): Long =
    BigDecimal.valueOf(value).divide(BigDecimal.valueOf(divisor), 0, RoundingMode.HALF_UP).longValueExact()

object LedgerInsights {
    data class GroupChange(val key: String, val current: GroupTotal, val baseTotal: GroupTotal, val delta: Long)
    data class Comparison(
        val current: GroupTotal, val baseTotal: GroupTotal, val baseCents: Long, val trend: String,
        val groups: List<GroupChange>,
    ) {
        val delta = current.cents - baseCents
        // 只对展示出来的分组做减法，连同不足一分的月均舍入差一起对平。
        val otherDelta = delta - groups.sumOf { it.delta }
    }

    fun changes(current: Map<String, GroupTotal>, bases: List<Map<String, GroupTotal>>): Comparison {
        require(bases.size == 1 || bases.size == 3)
        val divisor = bases.size.toLong()
        val allKeys = bases.flatMapTo(current.keys.toMutableSet()) { it.keys }
        val changes = allKeys.map { key ->
            val now = current[key] ?: GroupTotal()
            val base = bases.fold(GroupTotal()) { sum, month -> sum + (month[key] ?: GroupTotal()) }
            GroupChange(key, now, base, now.cents - rounded(base.cents, divisor))
        }
        val now = changes.fold(GroupTotal()) { total, group -> total + group.current }
        val base = changes.fold(GroupTotal()) { total, group -> total + group.baseTotal }
        val relation = BigDecimal.valueOf(now.cents).multiply(BigDecimal.valueOf(divisor)).compareTo(BigDecimal.valueOf(base.cents))
        val trend = when { relation > 0 -> "higher"; relation < 0 -> "lower"; else -> "flat" }
        val rising = changes.filter { it.delta > 0 }.sortedWith(compareByDescending<GroupChange> { it.delta }.thenBy { it.key })
        val falling = changes.filter { it.delta < 0 }.sortedWith(compareBy<GroupChange> { it.delta }.thenBy { it.key })
        return Comparison(now, base, rounded(base.cents, divisor), trend, rising.take(3) + falling.take(3))
    }

    data class Budget(val remaining: Long, val alert: Boolean)

    fun budget(limit: Long, spent: Long, threshold: Int): Budget? {
        if (limit <= 0) return null
        require(threshold in 50..100)
        val alert = BigDecimal.valueOf(spent).movePointRight(2) >=
            BigDecimal.valueOf(limit).multiply(BigDecimal.valueOf(threshold.toLong()))
        return Budget(limit - spent, alert)
    }

    fun forecastCents(spent: Long, elapsedDays: Int, monthDays: Int): Long? {
        require(monthDays in 28..31 && elapsedDays in 0..monthDays)
        if (elapsedDays < 7 || spent <= 0) return null
        return BigDecimal.valueOf(spent).multiply(BigDecimal.valueOf(monthDays.toLong()))
            .divide(BigDecimal.valueOf(elapsedDays.toLong()), 0, RoundingMode.HALF_UP).longValueExact()
    }
}
