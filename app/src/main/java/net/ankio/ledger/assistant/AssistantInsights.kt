package net.ankio.ledger.assistant

import net.ankio.ledger.assistant.AssistantQueryService.Filters
import net.ankio.ledger.core.GroupTotal
import net.ankio.ledger.core.LedgerAnalysisPlanner
import net.ankio.ledger.core.LedgerAnalysisPlanner.CashFlow
import net.ankio.ledger.core.LedgerInsights
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.SpendingPatterns
import net.ankio.ledger.core.SpendingPatterns.Payment
import net.ankio.ledger.data.LedgerStore
import net.ankio.ledger.data.ReimbursementStore
import net.ankio.ledger.data.TransactionIdentities
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** 本地只读分析。仅归因、频次构造匿名 summary，其余结果只用于手机展示。 */
internal class AssistantInsights(
    private val service: AssistantQueryService,
    private val store: LedgerStore,
    private val zone: ZoneId,
    private val today: () -> LocalDate,
) {
    private val titles = mapOf(
        "attribution" to "支出增减来源", "frequency" to "消费频次与客单价", "budget" to "月度预算",
        "forecast" to "月末支出估算", "anomaly" to "异常支出待核对", "recurring" to "疑似周期支出",
        "duplicate" to "疑似重复待核对",
    )
    private val baseKeys = setOf("baseFrom", "baseThrough", "baseline")
    private val dateKeys = setOf("period", "from", "through", "days", "months")

    fun validate(args: JSONObject, filters: Set<String>) {
        val kind = args.optString("kind")
        require(kind in titles) { "请选择有效的分析类型" }
        val comparison = kind == "attribution" || kind == "frequency"
        val allowed = filters - "state" + setOf("reset", "kind") + if (comparison) baseKeys else emptySet()
        for (key in args.keys()) {
            require(key in allowed) { "该分析不支持此参数" }
            val value = args.get(key)
            require(when (key) {
                "reset" -> value is Boolean
                "days", "months", "amountMin", "amountMax" -> (value is Int || value is Long) &&
                    (value as Number).toLong() in when (key) {
                        "days" -> 1L..366L
                        "months" -> 1L..36L
                        else -> 0L..Money.MAX_CENTS
                    }
                "tags", "exclude" -> value is JSONArray && (0 until value.length()).all { value.opt(it) is String } ||
                    key == "exclude" && value is String
                "reimbursement" -> value == "required" || value == "notRequired"
                "direction" -> value == "expense"
                "baseline" -> value == "recent_three_months" || value == "previous_period"
                else -> value is String && value.isNotBlank()
            }) { "分析参数格式无效" }
        }
        require(args.has("from") == args.has("through") && dateKeys.count(args::has) <= if (args.has("from")) 2 else 1) {
            "日期只能指定一种范围"
        }
        require(args.has("baseFrom") == args.has("baseThrough") && !(args.has("baseline") && args.has("baseFrom"))) {
            "对比日期需成对填写，且不能与基期类型同时指定"
        }
    }

    fun execute(args: JSONObject, filter: Filters, previous: JSONObject?): JSONObject {
        if (filter.reviewOnly || filter.direction == "INCOME") return unsupported("仅支持已入账支出分析")
        val kind = args.getString("kind")
        val now = today()
        var f = filter.copy(direction = "EXPENSE")
        if (kind == "anomaly" || kind == "duplicate") require(f.days <= 90) { "请把查询范围缩短到 90 天以内" }
        if (kind == "recurring") {
            val start = now.withDayOfMonth(1).minusMonths(5)
            if (dateKeys.any(args::has) && (f.from != start || f.through != now)) return unsupported("周期支出仅支持最近 6 个自然月")
            f = f.copy(from = start, through = now)
        }
        if (kind == "budget" && (!service.isBudgetMonth(f) || f.merchant != null || f.keyword != null ||
                f.accountUid != null || f.tags.isNotEmpty() || f.amountMin != null || f.amountMax != null ||
                f.exclude.isNotEmpty() || f.excludedCategory != null)) {
            return unsupported("预算只支持整月或本月至今的全部支出，或指定单个预算分类")
        }
        if (kind == "forecast") {
            val monthEnd = f.from.plusMonths(1).minusDays(1)
            if (f.from.dayOfMonth != 1 || f.through != minOf(monthEnd, now)) return unsupported("请指定本月至今或已结束的完整月份")
            if (f.through == now && now.dayOfMonth > 1) f = f.copy(through = now.minusDays(1))
        }
        val detail = service.detailArgs(f)
        val carry = detail.getJSONObject("carry").put("insightKind", kind)
        val card = JSONObject().put("schemaVersion", 1).put("kind", "insight").put("insightKind", kind)
            .put("title", titles.getValue(kind)).put("from", f.from.toString()).put("through", f.through.toString())
            .put("direction", "EXPENSE").put("detail", detail).put("filters", f.labels()).put("sections", JSONArray())
            .put("calculatedAt", System.currentTimeMillis())
        val explanation = when (kind) {
            "attribution", "frequency" -> {
                val options = comparisonOptions(args, f, previous)
                val bases = comparisonPeriods(f, options, now)
                carry.writeBaseline(bases)
                compare(card, kind, f, bases)
            }
            "budget" -> budget(card, f)
            "forecast" -> forecast(card, f, now)
            else -> patterns(card, kind, f)
        }
        return JSONObject().put("status", "ok").put("card", card.put("explanation", explanation))
            .put("query", JSONObject().put("from", f.from.toString()).put("through", f.through.toString()))
    }

    fun validateSavings(args: JSONObject, filters: Set<String>) {
        val copy = JSONObject(args.toString())
        val direction = copy.remove("direction")
        require(direction == null || direction == "" || direction == "both") { "结余分析同时统计收入和支出" }
        validate(copy.put("kind", "frequency"), filters)
    }

    fun savings(args: JSONObject, f: Filters, previous: JSONObject?, incomeSources: Boolean): JSONObject {
        if (f.reviewOnly || f.direction.isNotEmpty()) return unsupported("只支持已入账的收支结余，请同时查询收入和支出")
        val options = comparisonOptions(args, f, previous)
        if (baseKeys.none(options::has)) options.put("baseline", "previous_period")
        val bases = comparisonPeriods(f, options, today())
        val periods = listOf(f) + bases
        val detail = service.detailArgs(f)
        detail.getJSONObject("carry").put("insightKind", "savings").writeBaseline(bases)
        val card = JSONObject().put("schemaVersion", 1).put("kind", "insight").put("insightKind", "savings")
            .put("title", "账面结余变化").put("from", f.from.toString()).put("through", f.through.toString())
            .put("detail", detail).put("filters", f.labels()).put("sections", JSONArray())
            .put("calculatedAt", System.currentTimeMillis())
        val totals = periods.map { checkActive(); service.totals(it) }
        val available = periods.mapIndexed { index, period ->
            val t = totals[index]
            if (index == 0 || t.incomeCount > 0 || t.expenseCount > 0) true
            else {
                val end = if (bases.size == 3) period.from.plusMonths(1).minusDays(1) else period.through
                val history = service.totals(Filters(period.from, end))
                history.incomeCount > 0 || history.expenseCount > 0
            }
        }
        val cashFlow = totals.map { CashFlow(it.income, it.expense) }
        val hasHistory = available.all { it }
        val evidence = JSONObject()
        if (incomeSources) {
            if (!hasHistory) return JSONObject().put("status", "no_match").put("message", "没有可比较的收入来源")
            addIncomeSources(card, periods, totals)
        } else {
            val current = cashFlow.first()
            val resultNote = if (hasHistory) "两期收支已核对。" else "基期账单历史不足。"
            card.put("explanation", "本期账面结余 ${yuan(current.balance)}，收入 ${yuan(current.income)}，支出 ${yuan(current.expense)}。$resultNote")
            evidence.put("cashFlow", JSONArray(periods.indices.map { i ->
                JSONObject().put("from", periods[i].from.toString()).put("through", periods[i].through.toString())
                    .put("income", totals[i].income).put("expense", totals[i].expense).put("hasHistory", available[i])
            }))
            for ((i, period) in periods.withIndex()) {
                val label = periodLabel(i, period, bases.size == 3)
                val title = "$label · ${period.from} 至 ${period.through}（${period.days} 天）"
                if (!available[i]) {
                    card.section(title, listOf(row("账单历史", "没有可比较的记录")))
                    continue
                }
                val t = totals[i]
                val flow = cashFlow[i]
                val rate = flow.balanceRate?.let { " · 账面结余率 ${it.toPlainString()}%" }.orEmpty()
                card.section(title, listOf(
                    row("账面结余", yuan(flow.balance) + rate),
                    row("收入", "${yuan(t.income)} · ${t.incomeCount} 笔")
                        .evidence(period.copy(direction = "INCOME"), GroupTotal(t.income, t.incomeCount.toLong())),
                    row("支出", "${yuan(t.expense)} · ${t.expenseCount} 笔")
                        .evidence(period.copy(direction = "EXPENSE"), GroupTotal(t.expense, t.expenseCount.toLong())),
                ))
            }
        }
        return evidence.put("status", "ok").put("card", card)
            .put("query", JSONObject().put("from", f.from.toString()).put("through", f.through.toString()))
    }

    private fun periodLabel(index: Int, period: Filters, monthly: Boolean): String = when {
        index == 0 -> "本期"
        monthly -> "${period.from.monthValue} 月同期"
        else -> "基期"
    }

    private fun addIncomeSources(card: JSONObject, periods: List<Filters>, totals: List<AssistantQueryService.Totals>) {
        val scoped = periods.map { it.copy(direction = "INCOME") }
        val grouped = scoped.map { checkActive(); groups(it, "category") }
        val change = LedgerInsights.changes(grouped.first(), grouped.drop(1))
        if (grouped.indices.any { i ->
                val aggregated = grouped[i].values.fold(GroupTotal(), GroupTotal::plus)
                aggregated.cents != totals[i].income || aggregated.count != totals[i].incomeCount.toLong()
            }) return
        val monthly = periods.size == 4
        val rows = change.groups.map { group ->
            val baseLabel = if (monthly) "三期合计" else "基期"
            val counts = "$baseLabel ${group.baseTotal.count} 笔 · 本期 ${group.current.count} 笔"
            row(group.key, "${signed(group.delta)} · $counts").put("delta", group.delta).put("periods", JSONArray(scoped.mapIndexed { i, period ->
                row(periodLabel(i, period, monthly), "").put("category", group.key)
                    .evidence(period, grouped[i][group.key] ?: GroupTotal())
            }))
        }.toMutableList()
        if (change.otherDelta != 0L) rows += row("其他净额（含舍入差）", signed(change.otherDelta)).put("delta", change.otherDelta)
        card.section("收入分类变化（已计入收入差额）", rows)
        card.put("incomeDelta", change.delta)
    }

    private fun unsupported(message: String) = JSONObject().put("status", "unsupported").put("message", message)
    private val Filters.days get() = ChronoUnit.DAYS.between(from, through) + 1
    private fun day(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    private fun yuan(cents: Long) = "${Money.display(cents)} 元"
    private fun signed(cents: Long) = (if (cents > 0) "+" else "") + yuan(cents)
    private fun row(label: String, value: String) = JSONObject().put("label", label).put("value", value)
    private fun JSONObject.section(title: String, rows: List<JSONObject>) {
        if (rows.isNotEmpty()) getJSONArray("sections").put(JSONObject().put("title", title).put("rows", JSONArray(rows)))
    }
    private fun JSONObject.evidence(f: Filters, total: GroupTotal): JSONObject =
        put("detail", service.detailArgs(f)).put("amount", total.cents).put("count", total.count)
    private fun total(f: Filters) = service.totals(f).let { GroupTotal(it.expense, it.expenseCount.toLong()) }
    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("已停止分析")
    }

    private fun comparisonOptions(args: JSONObject, f: Filters, previous: JSONObject?): JSONObject =
        JSONObject(args.toString()).also { options ->
            if (previous != null && !args.optBoolean("reset") && baseKeys.none(args::has) &&
                previous.optString("from") == f.from.toString() && previous.optString("through") == f.through.toString()) {
                for (key in baseKeys) if (previous.has(key)) options.put(key, previous.get(key))
            }
        }

    private fun JSONObject.writeBaseline(bases: List<Filters>) {
        if (bases.size == 3) put("baseline", "recent_three_months")
        else put("baseFrom", bases.first().from.toString()).put("baseThrough", bases.first().through.toString())
    }

    private fun comparisonPeriods(f: Filters, args: JSONObject, now: LocalDate): List<Filters> {
        val thisMonth = f.from == now.withDayOfMonth(1) && f.through == now
        if (args.optString("baseline") == "recent_three_months" || thisMonth && baseKeys.none(args::has)) {
            require(thisMonth) { "前三个月同期月均仅适用于本月至今" }
            return (1L..3L).map { offset ->
                val start = f.from.minusMonths(offset)
                f.copy(from = start, through = minOf(start.plusDays(f.days - 1), start.plusMonths(1).minusDays(1)))
            }
        }
        val options = if (thisMonth && args.optString("baseline") == "previous_period") JSONObject().put("period", "this_month") else args
        val (from, through) = service.basePeriod(options, f)
        return listOf(f.copy(from = from, through = through))
    }

    private fun groups(f: Filters, by: String) = service.analysisGroups(f, by).mapValues { (_, row) ->
        GroupTotal(row.getLong("amount"), row.getLong("count"))
    }

    private fun activeDays(f: Filters): Int {
        val (where, args) = service.where(f)
        val days = mutableSetOf<LocalDate>()
        store.readableDatabase.rawQuery("SELECT DISTINCT r.occurred_at FROM records r WHERE $where", args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                checkActive()
                days += day(c.getLong(0))
            }
        }
        return days.size
    }

    private fun compare(card: JSONObject, kind: String, f: Filters, bases: List<Filters>): String {
        val periods = listOf(f) + bases
        val groups = periods.map { checkActive(); groups(it, "category") }
        val change = LedgerInsights.changes(groups.first(), groups.drop(1))
        val current = change.current
        val monthly = bases.size == 3
        val summary = JSONObject().put("kind", "report").put("direction", "EXPENSE")
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("current", current.cents).put("count", current.count)
            .put("basePeriods", JSONArray(bases.map { JSONObject().put("from", it.from.toString()).put("through", it.through.toString()) }))
        card.put("summary", summary)
        // 筛选结果为空时单独确认账本覆盖情况。单基期只查实际区间，三个月同期均值逐月查整月。
        val missing = bases.filterIndexed { index, range ->
            if (groups[index + 1].isNotEmpty()) return@filterIndexed false
            val end = if (monthly) range.from.plusMonths(1).minusDays(1) else range.through
            val history = service.totals(Filters(range.from, end))
            history.expenseCount == 0 && history.incomeCount == 0
        }
        val frequency = kind == "frequency"
        val intervalRows = periods.mapIndexed { i, period ->
            val t = groups[i].values.fold(GroupTotal(), GroupTotal::plus)
            val label = if (i == 0) "本期" else if (monthly) "${period.from.monthValue} 月同期" else "基期"
            if (i > 0 && period in missing) return@mapIndexed row(label, "${period.from} 至 ${period.through} · 无可比较记录")
            val value = buildString {
                append("${period.from} 至 ${period.through}（${period.days} 天）· ${yuan(t.cents)} · ${t.count} 笔")
                if (frequency) {
                    append(" · 消费 ${activeDays(period)} 天")
                    t.averageCents?.let { append(" · 每笔 ${yuan(it)}") }
                }
            }
            row(label, value).evidence(period, t)
        }
        card.section(if (monthly) "本期与前三个月同期" else "本期与基期", intervalRows)
        val prefix = "本期支出 ${yuan(current.cents)}"
        if (missing.isNotEmpty()) {
            card.put("reason", "insufficient_history")
            return if (monthly) "$prefix，前三个月的账单历史不足，暂不计算月均变化。" else "$prefix，基期没有可比较的记录。"
        }
        summary.put("base", change.baseCents).put("delta", change.delta).put("trend", change.trend)
            .put("rows", JSONArray(change.groups.take(3).map {
                JSONObject().put("amount", it.current.cents).put("count", it.current.count).put("delta", it.delta)
            }))
        val name = if (monthly) "前三个月同期月均" else "基期"
        val difference = when {
            change.delta > 0 -> "比$name 多 ${yuan(change.delta)}"
            change.delta < 0 -> "比$name 少 ${yuan(-change.delta)}"
            change.trend == "flat" -> "与$name 持平"
            else -> "与$name 的差额不足 1 分"
        }
        val lead = "$prefix，$difference（$name ${yuan(change.baseCents)}）。"
        if (frequency) {
            val base = change.baseTotal
            val count = if (!monthly) base.count.toString() else java.math.BigDecimal.valueOf(base.count)
                .divide(java.math.BigDecimal.valueOf(3), 2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            val prices = if (base.count == 0L || current.count == 0L) "零笔期间不计算客单价。" else
                "${if (monthly) "三期合计" else "基期"}平均每笔 ${yuan(requireNotNull(base.averageCents))}，本期每笔 ${yuan(requireNotNull(current.averageCents))}。"
            val equalDurations = bases.all { it.days == f.days }
            val duration = if (!equalDurations) "各期天数不同，请结合消费天数核对频次。" else ""
            val signals = LedgerAnalysisPlanner.frequency(current, base, bases.size, equalDurations)
            val countSignal = when (signals.countChange) {
                1 -> "本期消费笔数增加"
                -1 -> "本期消费笔数减少"
                0 -> "两期消费笔数相同"
                else -> ""
            }
            val averageChange = signals.averageChange
            val priceSignal = when {
                averageChange == null -> ""
                averageChange == 0 -> "平均每笔金额持平"
                base.averageCents == current.averageCents -> "平均每笔金额变化不足 1 分"
                averageChange > 0 -> "平均每笔金额上升"
                else -> "平均每笔金额下降"
            }
            val signalsText = listOf(countSignal, priceSignal).filter(String::isNotEmpty)
                .joinToString("，", postfix = "。").takeIf { it != "。" }.orEmpty()
            return "$lead$name $count 笔，本期 ${current.count} 笔。$prices$signalsText$duration"
        }
        fun evidencePeriods(key: String, periodsToShow: List<Filters>, data: List<Map<String, GroupTotal>>, category: String?) =
            JSONArray(periodsToShow.mapIndexed { i, period ->
                val label = if (i == 0) "本期" else if (monthly) "${period.from.monthValue} 月同期" else "基期"
                JSONObject().put("label", label).put("category", category).evidence(period, data[i][key] ?: GroupTotal())
            })
        val rows = change.groups.map { group ->
            val suffix = when {
                group.baseTotal.count == 0L -> " · 本期新增"
                group.current.count == 0L -> " · 本期无记录"
                else -> ""
            }
            row(group.key, signed(group.delta) + suffix).put("category", group.key).put("delta", group.delta)
                .put("periods", evidencePeriods(group.key, periods, groups, group.key))
        }.toMutableList()
        if (change.otherDelta != 0L) rows += row("其他净额（含舍入差）", signed(change.otherDelta)).put("delta", change.otherDelta)
        card.section("分类增减", rows)
        val top = change.groups.firstOrNull { it.delta > 0 }
        if (top != null && f.merchant == null) {
            val scoped = periods.map { it.copy(category = it.category ?: top.key) }
            val merchants = scoped.map { checkActive(); groups(it, "merchant") }
            val merchantChanges = LedgerInsights.changes(merchants.first(), merchants.drop(1))
            card.section("${top.key}商户变化（已计入分类）", merchantChanges.groups.take(3).map { merchant ->
                row(merchant.key, signed(merchant.delta)).put("delta", merchant.delta)
                    .put("periods", evidencePeriods(merchant.key, scoped.map { it.copy(merchant = merchant.key) }, merchants, null))
            })
        }
        val main = when {
            change.delta < 0 -> change.groups.firstOrNull { it.delta < 0 }
            change.delta > 0 -> top
            else -> null
        } ?: return lead
        val detail = if (!monthly && main.baseTotal.count > 0L && main.current.count > 0L) {
            val before = yuan(requireNotNull(main.baseTotal.averageCents))
            val after = yuan(requireNotNull(main.current.averageCents))
            "从 ${main.baseTotal.count} 笔（每笔 $before）到 ${main.current.count} 笔（每笔 $after）。"
        } else ""
        val action = if (main.current.count > 0) "可先核对本期${main.key}的 ${main.current.count} 笔支出。" else "可查看基期的${main.key}明细。"
        return "$lead${main.key}${if (main.delta > 0) "增加" else "减少"} ${yuan(abs(main.delta))}。$detail$action"
    }

    private fun budget(card: JSONObject, f: Filters): String {
        val snapshot = service.budgetSnapshot()
        val category = f.category
        val limit = if (category == null) snapshot.optLong("monthlyBudgetCents")
            else snapshot.optJSONObject("categories")?.optLong(category) ?: 0L
        val threshold = snapshot.optInt("alertThreshold", 80).coerceIn(50, 100)
        val spent = total(f)
        val name = "${category.orEmpty()}月预算"
        val status = LedgerInsights.budget(limit, spent.cents, threshold)
        card.put("spentCents", spent.cents)
        card.section(name, listOf(row("已用", yuan(spent.cents)).evidence(f, spent)))
        if (status == null) {
            card.put("reason", "budget_unset")
            return "未设置$name，当前支出 ${yuan(spent.cents)}。"
        }
        card.put("limitCents", limit).put("remainingCents", status.remaining)
        val remaining = if (status.remaining < 0) "超出 ${yuan(-status.remaining)}" else "剩余 ${yuan(status.remaining)}"
        val alert = if (status.alert) "已达到 $threshold% 预警线。" else "预警线为 $threshold%。"
        return "$name ${yuan(limit)}，已用 ${yuan(spent.cents)}，$remaining。$alert"
    }

    private fun forecast(card: JSONObject, f: Filters, now: LocalDate): String {
        val ended = f.from.plusMonths(1) <= now
        if (!ended && now.dayOfMonth == 1) {
            card.put("reason", "insufficient_days")
            return "本月还没有完整自然日，至少需要 7 个完整自然日和支出记录才能估算。"
        }
        val spent = total(f)
        card.section("已入账支出", listOf(row("截至 ${f.through}", yuan(spent.cents)).evidence(f, spent)))
        if (ended) return "该月已结束，整月实际支出 ${yuan(spent.cents)}。"
        val estimate = LedgerInsights.forecastCents(spent.cents, f.days.toInt(), f.from.lengthOfMonth())
        if (estimate == null) {
            card.put("reason", if (f.days < 7) "insufficient_days" else "insufficient_spending")
            return "截至 ${f.through} 样本不足，至少需要 7 个完整自然日和正支出才能估算。"
        }
        card.put("forecastCents", estimate)
        return "截至 ${f.through}，${f.days} 个完整自然日支出 ${yuan(spent.cents)}。按此日均速度估算，月底约 ${yuan(estimate)}，未另加周期扣费。"
    }

    private data class Candidate(
        val label: String, val value: String, val payments: List<Payment>, val review: Boolean = false,
    ) {
        val amount = payments.sumOf { it.cents }
        // 只存重查校验值，不把单号、原始记录或记录 ID 列表写入会话。
        val fingerprint get() = java.util.UUID.nameUUIDFromBytes(payments.joinToString().toByteArray()).toString()
    }

    private data class Findings(val entries: List<Candidate>, val explanation: String, val reason: String? = null)

    private fun patterns(card: JSONObject, kind: String, f: Filters): String {
        val findings = try {
            candidates(kind, f)
        } catch (_: TooManySamples) {
            card.put("reason", "too_many_samples")
            return "符合条件的记录超过 ${SpendingPatterns.MAX_SAMPLES} 条，请缩小日期范围或限定分类后重查。"
        }
        findings.reason?.let { card.put("reason", it) }
        for ((review, indexed) in findings.entries.withIndex().groupBy { it.value.review }) {
            val title = if (review) "待确认中的重复标记" else "已入账 · 待核对"
            card.section(title, indexed.map { (index, entry) ->
                val detail = service.detailArgs(f).put("candidateKind", kind).put("candidateIndex", index)
                    .put("expectedAmount", entry.amount).put("expectedCount", entry.payments.size)
                    .put("evidenceKey", entry.fingerprint)
                row(entry.label, entry.value).put("detail", detail).put("amount", entry.amount).put("count", entry.payments.size)
            })
        }
        return findings.explanation
    }

    /** 按原条件重查并校验当前行。账单变化时不能把同序号的另一笔展示为原结果。 */
    fun resolveCandidate(f: Filters, detail: JSONObject): Filters {
        val kind = detail.getString("candidateKind")
        require(if (kind == "recurring") f.days in 1..184 else f.days in 1..90)
        val entry = try {
            candidates(kind, f).entries.getOrNull(detail.getInt("candidateIndex"))
        } catch (_: TooManySamples) {
            null
        }
        require(entry != null && entry.fingerprint == detail.getString("evidenceKey") &&
            entry.amount == detail.getLong("expectedAmount") && entry.payments.size == detail.getInt("expectedCount")) {
            "账本已更新，请重新分析"
        }
        return f.copy(candidateIds = entry.payments.map { it.id }, reviewOnly = entry.review)
    }

    private class TooManySamples : Exception()

    /** 每次查找共用一个上限，额外读取一条只用于检测溢出。 */
    private inner class Samples {
        private var remaining = SpendingPatterns.MAX_SAMPLES

        fun read(f: Filters, fields: String, predicate: String, accept: (Payment, android.database.Cursor) -> Unit) {
            checkActive()
            val (where, args) = service.where(f)
            val amount = ReimbursementStore.statisticalAmountSql()
            val sql = "SELECT r.id,r.occurred_at,r.merchant,$amount,$fields FROM records r " +
                "WHERE $where AND ($predicate) ORDER BY r.occurred_at DESC,r.id DESC LIMIT ${remaining + 1}"
            store.readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkActive()
                    if (remaining-- <= 0) throw TooManySamples()
                    accept(Payment(c.getLong(0), day(c.getLong(1)), c.getString(2), c.getLong(3)), c)
                }
            }
        }
    }

    private fun candidates(kind: String, f: Filters): Findings = when (kind) {
        "anomaly" -> anomalies(f)
        "recurring" -> recurring(f)
        "duplicate" -> duplicates(f)
        else -> throw IllegalArgumentException("无效的核对类型")
    }

    private fun anomalies(f: Filters): Findings {
        val samples = Samples()
        val current = mutableMapOf<String, MutableList<Payment>>()
        samples.read(f, "r.category", "r.amount>0") { payment, c ->
            current.getOrPut(c.getString(4)) { mutableListOf() } += payment
        }
        if (current.isEmpty()) return Findings(emptyList(), "本期没有可核对的正支出。", "no_spending")
        val history = mutableMapOf<String, MutableList<Long>>()
        val reference = f.copy(from = f.from.minusDays(90), through = f.from.minusDays(1))
        samples.read(reference, "r.category", "r.amount>0") { payment, c ->
            val category = c.getString(4)
            if (category in current) history.getOrPut(category) { mutableListOf() } += payment.cents
        }
        var insufficient = 0
        val entries = current.flatMap { (category, payments) ->
            val ref = SpendingPatterns.reference(history[category].orEmpty())
            if (ref == null) {
                insufficient++
                emptyList()
            } else payments.filter { ref.unusual(it.cents) }.map { payment ->
                Candidate("${payment.date} · $category", "${yuan(payment.cents)} · 同类 ${ref.count} 笔中位数约 ${yuan(ref.medianCents)}", listOf(payment))
            }
        }.sortedByDescending { it.amount }
        val note = if (insufficient > 0) "有 $insufficient 个分类不足 ${SpendingPatterns.MIN_HISTORY} 笔参照，未作判断。" else ""
        if (insufficient == current.size) return Findings(emptyList(), "前 90 天同类正支出样本不足，暂无法核对异常。", "insufficient_history")
        val lead = when {
            entries.isEmpty() -> "未发现达到阈值的支出。"
            entries.size > 5 -> "有 ${entries.size} 笔待核对，列出金额最高的 5 笔。"
            else -> "有 ${entries.size} 笔支出待核对。"
        }
        return Findings(entries.take(5), "${lead}按前 90 天同类正支出中位数筛查，需同时达到 3 倍且高出至少 100 元。$note")
    }

    private fun recurring(f: Filters): Findings {
        val payments = mutableListOf<Payment>()
        Samples().read(f, "1", "r.amount>0") { payment, _ -> payments += payment }
        val series = SpendingPatterns.recurring(payments)
        val entries = series.take(5).map { items ->
            val first = items.first()
            Candidate(first.merchant, "每次 ${yuan(first.cents)} · ${items.joinToString("、") { it.date.toString() }}", items)
        }
        val lead = if (entries.isEmpty()) "未发现符合条件的疑似周期支出。" else
            "发现 ${series.size} 组疑似周期支出待核对${if (series.size > 5) "，列出前 5 组" else ""}，可检查是否还需要续费。"
        return Findings(entries, "最近 6 个自然月内，按同一商户连续至少 3 个月、每月仅一笔、金额相同且扣费日相差不超过 3 天筛查。$lead")
    }

    private fun duplicates(f: Filters): Findings {
        val samples = Samples()
        val review = mutableListOf<Candidate>()
        // 与 LedgerRecord.requiresDuplicateConfirmation 一致，兼容旧备份缺少关联 ID 和手动选图前缀。
        val reviewMarkers = """r.duplicate_id IS NOT NULL OR r.reason IN (
            '疑似与已有账单重复，请核对后保存', '疑似为已退款账单的原付款页面，请核对后保存',
            '手动选图，请核对后确认。疑似与已有账单重复，请核对后保存', '手动选图，请核对后确认。疑似为已退款账单的原付款页面，请核对后保存')"""
        samples.read(f.copy(reviewOnly = true), "1", reviewMarkers) { payment, _ ->
            review += Candidate(payment.date.toString(), "已有重复标记，尚未入账", listOf(payment), review = true)
        }
        // 仅比较账本已验证并按签发方隔离的支付单号，不从备注或商户名猜测身份。
        val matches = mutableMapOf<Pair<net.ankio.ledger.data.TransactionIdentity, Long>, MutableList<Payment>>()
        val marked = mutableListOf<Candidate>()
        samples.read(f, "r.duplicate_id,r.transaction_identities", "r.duplicate_id IS NOT NULL OR r.transaction_identities<>'[]'") { payment, c ->
            if (!c.isNull(4)) marked += Candidate(payment.date.toString(), "已有重复关联，请核对原账单", listOf(payment))
            if (payment.cents > 0) {
                for (identity in TransactionIdentities.decode(c.getString(5))) {
                    if (identity.scope == "wechat" || identity.scope == "alipay") {
                        matches.getOrPut(identity to payment.cents) { mutableListOf() } += payment
                    }
                }
            }
        }
        val groups = matches.values.filter { it.size > 1 }.distinctBy { items -> items.map { it.id } }
        val posted = marked + groups.map { items ->
            // 限制一次明细中的绑定变量数，过大的组保留计数并列出一对可核对账单。
            val shown = if (items.size > 500) items.take(2) else items
            val note = if (shown.size < items.size) "，仅展示最近两笔" else ""
            Candidate("${items.size} 笔 · 每笔 ${yuan(items.first().cents)}", "同支付渠道、交易单号及金额一致$note", shown)
        }
        val entries = review.take(5) + posted.take(5)
        val lead = if (entries.isEmpty()) "没有发现已有重复标记或足够的交易证据。" else
            "待确认中有 ${review.size} 条重复标记，已入账中有 ${posted.size} 组线索待核对，每类最多列出 5 项。"
        return Findings(entries, "${lead}同额、同一分钟不足以认定重复，未扣减任何支出。")
    }
}
