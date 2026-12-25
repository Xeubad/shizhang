package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** A catalogue belongs to one model request. Private labels exist only in local renderings. */
internal class AssistantFacts private constructor(private val facts: Map<String, Fact>) {
    val anonymous = JSONArray(facts.map { (ref, fact) ->
        JSONObject(fact.values.toString()).put("ref", ref).put("render", fact.format).apply {
            fact.parent?.let { put("parent", it) } ?: put("required", true)
            if (fact.review != null) put("action", "review_group")
        }
    })

    fun render(ref: String, format: String, cited: Set<String>): String? {
        val fact = facts[ref] ?: return null
        if (fact.format != format || !matchesCurrentSource(fact, cited)) return null
        return fact.statement
    }

    fun reviewGroup(ref: String, cited: Set<String>): String? = facts[ref]
        ?.takeIf { matchesCurrentSource(it, cited) }?.review

    fun covers(cited: Set<String>): Boolean = facts.all { (ref, fact) -> fact.parent != null || ref in cited }

    private fun matchesCurrentSource(fact: Fact, cited: Set<String>): Boolean =
        fact.parent == null || fact.parent == cited.lastOrNull { facts[it]?.parent == null }

    companion object {
        fun from(cards: List<JSONObject>): AssistantFacts? {
            if (cards.size !in 1..2) return null
            val request = UUID.randomUUID().toString()
            val result = linkedMapOf<String, Fact>()
            for (card in cards) {
                val source = createFacts(card) ?: return null
                val primaryRef = "f${result.size + 1}-$request"
                result[primaryRef] = source.first()
                for (detail in source.drop(1)) {
                    result["f${result.size + 1}-$request"] = detail.copy(parent = primaryRef)
                }
            }
            return AssistantFacts(result)
        }
    }
}

private data class Fact(
    val format: String,
    val values: JSONObject,
    val statement: String,
    val parent: String? = null,
    val review: String? = null,
)

private data class Period(val from: String, val through: String) {
    val label = if (from == through) from else "$from 至 $through"
    fun json() = JSONObject().put("from", from).put("through", through)
}

private enum class Direction(val label: String, val key: String) {
    EXPENSE("支出", "expense"), INCOME("收入", "income"), BOTH("收支合计", "");
}

private enum class Metric(val key: String, val unit: String) {
    AMOUNT("amount", "cents"), COUNT("count", "count");

    fun display(value: Long, absolute: Boolean = false): String {
        val number = BigDecimal.valueOf(value).let { if (absolute) it.abs() else it }
        return when (this) {
            AMOUNT -> "${number.movePointLeft(2).stripTrailingZeros().toPlainString()} 元"
            COUNT -> "${number.toPlainString()} 笔"
        }
    }
}

private data class Scope(val period: Period, val direction: Direction, val filters: List<String>) {
    val display = (listOf(period.label) + filters).joinToString("，")
}

private fun createFacts(card: JSONObject): List<Fact>? {
    val kind = card.opt("kind") as? String ?: return null
    if (!card.isNull("reason")) return null
    val tool = when (kind) {
        "summary" -> "ledger_summary"
        "compare", "report" -> "ledger_compare"
        "breakdown" -> "ledger_breakdown"
        "insight" -> "ledger_insight"
        else -> return null
    }
    val projected = AssistantOutbound.toolPayload(tool, "ok", card)["summary"] as? Map<*, *> ?: return null
    val envelope = JSONObject(projected)
    val data = if (kind == "insight") {
        if (envelope.opt("insightKind") != "attribution") return null
        envelope.optJSONObject("summary") ?: return null
    } else envelope
    val scope = scope(card, kind == "compare") ?: return null
    if (period(data) != scope.period) return null
    val projectedDirection = data.opt("direction")
    if (projectedDirection != null && projectedDirection != scope.direction.name) return null
    return when (kind) {
        "summary" -> summary(data, scope)?.let(::listOf)
        "breakdown" -> breakdown(card, data, scope)?.let(::listOf)
        else -> comparison(card, data, scope, kind)
    }
}

private fun scope(card: JSONObject, defaultExpense: Boolean): Scope? {
    val dates = period(card) ?: return null
    val detail = card.optJSONObject("detail")
    if (detail?.opt("state") == "review") return null
    if (detail != null && (detail.has("from") || detail.has("through")) && period(detail) != dates) return null
    val cardDirection = card.opt("direction") as? String
    val detailDirection = detail?.opt("direction") as? String
    if (cardDirection != null && detailDirection != null && cardDirection != detailDirection) return null
    val direction = when (cardDirection ?: detailDirection) {
        "INCOME" -> Direction.INCOME
        "EXPENSE" -> Direction.EXPENSE
        "", null -> if (defaultExpense) Direction.EXPENSE else Direction.BOTH
        else -> return null
    }
    val filters = card.optJSONArray("filters").objects().mapNotNull { row ->
        val label = row.opt("label") as? String ?: return@mapNotNull null
        val value = row.opt("value") as? String ?: return@mapNotNull null
        if (label in setOf("日期", "方向") || value.isBlank()) null else "${label}「$value」"
    }
    return Scope(dates, direction, filters)
}

private fun summary(data: JSONObject, scope: Scope): Fact? {
    val metric = data.opt("metric") as? String ?: return null
    val totals = data.optJSONObject("totals") ?: return null
    val directions = if (scope.direction == Direction.BOTH) listOf(Direction.EXPENSE, Direction.INCOME) else listOf(scope.direction)
    val values = JSONObject()
    val sentences = mutableListOf<String>()
    for (direction in directions) {
        val parts = mutableListOf<String>()
        if (metric == "amount" || metric == "both") {
            val amount = totals.integer(direction.key) ?: return null
            values.put(direction.key, amount)
            parts += Metric.AMOUNT.display(amount)
        }
        if (metric == "count" || metric == "both") {
            val count = totals.integer(direction.key + "Count")?.takeIf { it >= 0 } ?: return null
            values.put(direction.key + "Count", count)
            parts += Metric.COUNT.display(count)
        }
        if (parts.isEmpty()) return null
        sentences += direction.label + " " + parts.joinToString("，共 ")
    }
    if (scope.direction == Direction.BOTH && metric != "count") {
        val balance = totals.integer("balance") ?: return null
        values.put("balance", balance)
        sentences += "账面结余 ${Metric.AMOUNT.display(balance)}"
    }
    return Fact("summary", scope.period.json().put("metric", metric).put("totals", values),
        "${scope.display}，${sentences.joinToString("，")}。")
}

private fun breakdown(card: JSONObject, data: JSONObject, scope: Scope): Fact? {
    val group = when (data.opt("groupBy")) {
        "category" -> "分类"
        "merchant" -> "商户"
        else -> return null
    }
    val rows = data.optJSONArray("rows").objects()
    val first = rows.firstOrNull() ?: return null
    val amount = first.integer("amount") ?: return null
    if (rows.any { (it.integer("amount") ?: return null) > amount }) return null
    val count = first.integer("count")?.takeIf { it > 0 } ?: return null
    val localRow = card.optJSONArray("rows")?.optJSONObject(0) ?: return null
    val name = localRow.name("name") ?: return null
    if (!sameValues(first, localRow, "amount", "count")) return null
    val values = scope.period.json().put("amount", amount).put("count", count).put("groupBy", data.get("groupBy"))
    return Fact("top_group", values,
        "${scope.display}，按${group}看，${scope.direction.label}最高的是「$name」，合计 ${Metric.AMOUNT.display(amount)}，共 ${Metric.COUNT.display(count)}。")
}

private fun comparison(card: JSONObject, data: JSONObject, scope: Scope, kind: String): List<Fact>? {
    if (scope.direction == Direction.BOTH) return null
    val current = data.integer("current") ?: return null
    val base = data.integer("base") ?: return null
    val delta = data.integer("delta") ?: return null
    val metric = if (kind != "compare") Metric.AMOUNT else Metric.entries.firstOrNull { it.key == data.opt("metric") } ?: return null
    if (metric == Metric.COUNT && (current < 0 || base < 0)) return null
    val periods = if (kind == "compare") {
        listOf(period(data, "baseFrom", "baseThrough") ?: return null)
    } else {
        val raw = data.optJSONArray("basePeriods").objects()
        raw.map { period(it) ?: return null }.takeIf { it.size in setOf(1, 3) && it.distinct().size == it.size } ?: return null
    }
    val roundedDifference = runCatching { Math.subtractExact(current, base) }.getOrNull() ?: return null
    val roundingOffset = runCatching { Math.subtractExact(delta, roundedDifference) }.getOrNull() ?: return null
    if (roundingOffset != 0L && (periods.size != 3 || roundingOffset !in -1L..1L)) return null
    val baseline = if (periods.size == 3) "前三个月同期月均" else "基期"
    val baselineDates = periods.joinToString("、") { it.label }
    val metricLabel = scope.direction.label + if (metric == Metric.COUNT) "笔数" else ""
    val change = difference(metric, delta).ifEmpty {
        val partialAmount = metric == Metric.AMOUNT && ((data.opt("ratio") as? Number)?.toDouble()?.let { it != 0.0 } == true ||
            data.opt("trend") in setOf("higher", "lower"))
        if (partialAmount) {
            "差额不足 1 分"
        } else "持平"
    }
    val values = scope.period.json().put("basePeriods", JSONArray(periods.map(Period::json)))
        .put("unit", metric.unit).put("current", current).put("base", base).put("delta", delta)
    val anchor = Fact(scope.direction.key + if (metric == Metric.COUNT) "_count_change" else "_change", values,
        "${scope.display}，${metricLabel} ${metric.display(current)}，与${baseline}（$baselineDates，${metric.display(base)}）相比，$change。")
    if (kind != "report" && kind != "insight") return listOf(anchor)

    val localRows = if (kind == "report") card.optJSONArray("rows").objects() else attributionRows(card)
    val grouped = data.optJSONArray("rows").objects().mapIndexedNotNull { index, row ->
        val local = localRows.getOrNull(index) ?: return@mapIndexedNotNull null
        val groupDelta = row.integer("delta")?.takeIf { it != 0L } ?: return@mapIndexedNotNull null
        val name = if (kind == "report") {
            if (!sameValues(row, local, "amount", "count", "delta")) return@mapIndexedNotNull null
            local.name("name")
        } else {
            val details = local.optJSONArray("periods").objects()
            val expected = listOf(scope.period) + periods
            if (details.map(::periodOnly) != expected || local.integer("delta") != groupDelta) return@mapIndexedNotNull null
            if (!sameValues(row, details.first(), "amount", "count")) return@mapIndexedNotNull null
            val category = local.name("category") ?: return@mapIndexedNotNull null
            if (details.any { detail ->
                    detail.opt("category") != category || detail.optJSONObject("detail")?.opt("direction") != scope.direction.name
                }) return@mapIndexedNotNull null
            category
        } ?: return@mapIndexedNotNull null
        val advice = if (scope.direction == Direction.EXPENSE && delta > 0 && groupDelta > 0) {
            "想看看「${name}」增加的${scope.direction.label}集中在哪几天吗？"
        } else null
        Fact("category_change", JSONObject().put("unit", Metric.AMOUNT.unit).put("delta", groupDelta),
            "同一口径下，分类「$name」的${scope.direction.label}${difference(Metric.AMOUNT, groupDelta)}。", review = advice)
    }
    // Only send the leading local group. A narrative does not need the full list of group totals.
    val leadGroup = grouped.firstOrNull()
    return if (leadGroup == null) listOf(anchor) else listOf(anchor, leadGroup)
}

private fun attributionRows(card: JSONObject): List<JSONObject> = card.optJSONArray("sections").objects()
    .flatMap { it.optJSONArray("rows").objects() }.filter { it.has("category") && it.has("periods") }

private fun difference(metric: Metric, value: Long): String = when {
    value > 0 -> "增加 ${metric.display(value)}"
    value < 0 -> "减少 ${metric.display(value, absolute = true)}"
    else -> ""
}

private fun JSONObject.name(key: String): String? = (opt(key) as? String)?.takeIf(String::isNotBlank)
private fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> null
}

private fun sameValues(projected: JSONObject, local: JSONObject, vararg keys: String): Boolean =
    keys.all { key -> projected.integer(key)?.let { it == local.integer(key) } == true }

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).mapNotNull(::optJSONObject)

private fun periodOnly(source: JSONObject): Period? = period(source) ?: source.optJSONObject("detail")?.let { period(it) }

private fun period(source: JSONObject, fromKey: String = "from", throughKey: String = "through"): Period? {
    val from = source.opt(fromKey) as? String ?: return null
    val through = source.opt(throughKey) as? String ?: return null
    if (from.length != 10 || through.length != 10) return null
    return try {
        if (LocalDate.parse(from) <= LocalDate.parse(through)) Period(from, through) else null
    } catch (_: DateTimeParseException) {
        null
    }
}
