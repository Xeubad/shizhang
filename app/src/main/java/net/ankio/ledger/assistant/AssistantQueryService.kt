package net.ankio.ledger.assistant

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.data.AccountType
import net.ankio.ledger.data.BillTags
import net.ankio.ledger.data.CategoryCatalog
import net.ankio.ledger.data.CategoryNames
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.data.LedgerStore
import net.ankio.ledger.data.ReimbursementStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToLong

/**
 * 助手各只读工具共用一套筛选和统计口径，卡片保留在本机。出站摘要由独立白名单构造。
 */
class AssistantQueryService(
    private val store: LedgerStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val today: () -> LocalDate = { LocalDate.now(zone) },
) {

    internal var budgetSnapshot: () -> JSONObject = { JSONObject() }
    private val insights = AssistantInsights(this, store, zone, today)

    /** 解析后的筛选条件；只在本地流转，不进入任何出站内容。 */
    internal data class Filters(
        val from: LocalDate,
        val through: LocalDate,
        val direction: String = "",
        val category: String? = null,
        val merchant: String? = null,
        /** 在商户、分类和备注中做包含匹配；备注只参与本地筛选，不会随结果出站。 */
        val keyword: String? = null,
        val accountUid: String? = null,
        val accountName: String? = null,
        val amountMin: Long? = null,
        val amountMax: Long? = null,
        val tags: List<String> = emptyList(),
        val reimbursement: String = "",
        val reviewOnly: Boolean = false,
        /** 排除词：在商户、分类或备注中出现即排除。 */
        val exclude: List<String> = emptyList(),
        val excludedCategory: String? = null,
        // 只用于打开候选行时本机重算得到的明细，禁止从工具或持久化条件读入。
        val candidateIds: List<Long> = emptyList(),
    ) {
        fun labels(): JSONArray = JSONArray().apply {
            put(JSONObject().put("label", "日期").put("value", "$from 至 $through"))
            if (direction.isNotEmpty()) put(JSONObject().put("label", "方向").put("value", if (direction == "INCOME") "收入" else "支出"))
            category?.let { put(JSONObject().put("label", "分类").put("value", it)) }
            merchant?.let { put(JSONObject().put("label", "商户").put("value", it)) }
            keyword?.let { put(JSONObject().put("label", "关键词").put("value", it)) }
            accountName?.let { put(JSONObject().put("label", "账户").put("value", it)) }
            if (amountMin != null || amountMax != null) {
                val text = when {
                    amountMin != null && amountMax != null -> "¥${centsText(amountMin)} - ¥${centsText(amountMax)}"
                    amountMin != null -> "≥ ¥${centsText(amountMin)}"
                    else -> "≤ ¥${centsText(amountMax!!)}"
                }
                put(JSONObject().put("label", "金额").put("value", text))
            }
            if (tags.isNotEmpty()) put(JSONObject().put("label", "标签").put("value", tags.joinToString("、")))
            if (reimbursement.isNotEmpty()) put(JSONObject().put("label", "报销").put("value", if (reimbursement == "required") "需要报销" else "不需要报销"))
            if (exclude.isNotEmpty()) put(JSONObject().put("label", "排除").put("value", exclude.joinToString("、")))
            excludedCategory?.let { put(JSONObject().put("label", "排除分类").put("value", it)) }
            if (reviewOnly) put(JSONObject().put("label", "范围").put("value", "待确认账单"))
        }
    }

    /** 工具入口；[previous] 用于追问继承，[selection] 用于消歧后继续原查询。 */
    fun execute(tool: String, arguments: JSONObject, previous: JSONObject? = null, selection: JSONObject? = null): JSONObject = queryResult {
        when (tool) {
            "ledger_summary" -> summary(arguments, previous, selection)
            "ledger_breakdown" -> breakdown(arguments, previous, selection)
            "ledger_compare" -> compare(arguments, previous, selection)
            "ledger_trend" -> trend(arguments, previous, selection)
            "ledger_list" -> list(arguments, previous, selection)
            "ledger_accounts" -> accounts(arguments)
            "ledger_insight" -> {
                insights.validate(arguments, ARG_KEYS)
                val filter = filters(arguments, previous, selection)
                insights.execute(arguments, filter, previous)
            }
            "local_savings_snapshot", "local_income_sources" -> {
                insights.validateSavings(arguments, ARG_KEYS)
                insights.savings(arguments, filters(arguments, previous, selection), previous, tool == "local_income_sources")
            }
            // 写入类或未知工具一律拒绝，账本保持只读。
            else -> status("unsupported").put("message", "只能查询账单，不能修改账本")
        }
    }

    private inline fun queryResult(read: () -> JSONObject): JSONObject = try {
        read()
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (choice: AssistantChoiceException) {
        // 商户/账户有多个匹配：把候选交给页面做澄清卡，不猜一个继续查。
        status("needs_clarification")
            .put("message", choice.message ?: "有多个匹配，请选择")
            .put("field", choice.field).put("term", choice.term)
            .put("candidates", JSONArray(choice.candidates))
    } catch (error: IllegalArgumentException) {
        status("invalid_filter").put("message", error.message ?: "查询条件无效")
    } catch (error: Exception) {
        status("unavailable").put("message", "本地查询暂时不可用")
    }

    private fun summary(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val metric = args.optString("metric", "both").takeIf { it in setOf("amount", "count", "both") }
            ?: throw IllegalArgumentException("指标只能是金额、笔数或两者")
        val totals = totals(f)
        val card = JSONObject().put("kind", "summary").put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("metric", metric)
            .put("calculatedAt", System.currentTimeMillis())
            .put("totals", JSONObject().put("income", totals.income).put("expense", totals.expense)
                .put("balance", totals.income - totals.expense)
                .put("incomeCount", totals.incomeCount).put("expenseCount", totals.expenseCount))
            .put("detail", detailArgs(f))
        if (totals.expenseCount + totals.incomeCount == 0) {
            // 空结果仍回 no_match，零值仅供本机说明筛选范围，不能覆盖追问条件。
            val hint = if (f.from == f.through && f.from == today()) "也可以看看昨天。" else ""
            return noMatch(f).put("emptySummary", card).put("message", "没有符合条件的账单，合计 0 元。$hint")
        }
        return ok(f, card)
    }

    private fun breakdown(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val groupBy = args.optString("groupBy", "category")
        if (groupBy !in setOf("category", "merchant")) throw IllegalArgumentException("只能按分类或商户分组")
        val limit = args.optInt("limit", 10).also { if (it !in 1..10) throw IllegalArgumentException("分组条数需在 1 到 10 之间") }
        val rows = group(f, groupBy, limit)
        if (rows.length() == 0) return noMatch(f)
        // 方向随卡片下发，前端才能给每一行配对应的分类图标。
        val card = JSONObject().put("kind", "breakdown").put("groupBy", groupBy)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("rows", rows).put("detail", detailArgs(f))
        return ok(f, card)
    }

    private fun compare(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val metric = args.optString("metric", "amount")
        if (metric !in setOf("amount", "count")) throw IllegalArgumentException("对比指标只能是金额或笔数")
        if (metric == "amount" && args.optString("baseline") == "recent_three_months" &&
            args.optString("baseFrom").isBlank() && args.optString("baseThrough").isBlank()
        ) {
            val today = today()
            require(!f.reviewOnly && f.from == today.withDayOfMonth(1) && f.through == today) {
                "前三个月同期月均仅适用于本月至今的已入账统计"
            }
            return monthlyReport(f.copy(direction = f.direction.ifEmpty { "EXPENSE" }))
        }
        val base = basePeriod(args, f)
        val current = totals(f)
        val baseTotals = totals(f.copy(from = base.first, through = base.second))
        // 基期没有匹配账单时沿用统计页的提示，不编造比例。
        if (baseTotals.expenseCount + baseTotals.incomeCount == 0) {
            return status("no_match").put("message", "对比区间没有可比较的账单")
                .put("query", queryJson(f))
        }
        val key = if (f.direction == "INCOME") "income" else "expense"
        val currentValue = if (metric == "amount") if (key == "income") current.income else current.expense
        else if (key == "income") current.incomeCount.toLong() else current.expenseCount.toLong()
        val baseValue = if (metric == "amount") if (key == "income") baseTotals.income else baseTotals.expense
        else if (key == "income") baseTotals.incomeCount.toLong() else baseTotals.expenseCount.toLong()
        val delta = currentValue - baseValue
        // 仅当基期金额为正且指标为金额时才给百分比；结余、笔数和零基期只给差额。
        // 未指定方向时按支出对比（与上方 key 的默认一致），因此同样允许比例。
        val ratio = if (metric == "amount" && baseValue > 0) delta.toDouble() / baseValue else null
        val trend = when {
            ratio == null -> null
            ratio > 0.005 -> "higher"
            ratio < -0.005 -> "lower"
            else -> "flat"
        }
        // 方向决定「增加是好是坏」，前端据此给差额上色。
        val card = JSONObject().put("kind", "compare").put("metric", metric)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("baseFrom", base.first.toString()).put("baseThrough", base.second.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("current", currentValue).put("base", baseValue).put("delta", delta)
            .put("ratio", ratio ?: JSONObject.NULL)
            .put("trend", trend ?: JSONObject.NULL)
            .put("detail", detailArgs(f))
        return ok(f, card).also { result ->
            if (trend != null) result.put("trend", trend)
        }
    }

    private fun monthlyReport(f: Filters): JSONObject {
        val current = totals(f)
        val income = f.direction == "INCOME"
        fun amount(totals: Totals) = if (income) totals.income else totals.expense
        val elapsed = ChronoUnit.DAYS.between(f.from, f.through)
        val months = (1L..3L).map { offset ->
            val start = f.from.minusMonths(offset)
            f.copy(from = start, through = minOf(start.plusDays(elapsed), start.plusMonths(1).minusDays(1)))
        }
        // 有入账记录的整月才算有历史；同期或当前筛选没有命中时，金额仍可按零比较。
        val hasHistory = months.all { range ->
            val covered = totals(Filters(range.from, range.from.plusMonths(1).minusDays(1)))
            covered.expenseCount + covered.incomeCount > 0
        }
        val value = amount(current)
        val count = if (income) current.incomeCount else current.expenseCount
        val card = JSONObject().put("kind", "report").put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("current", value).put("count", count).put("filters", f.labels())
            .put("detail", detailArgs(f)).put("calculatedAt", System.currentTimeMillis())
        card.put("basePeriods", JSONArray().apply {
            months.forEach { put(JSONObject().put("from", it.from.toString()).put("through", it.through.toString())) }
        })
        val rows = JSONArray()
        if (hasHistory) {
            val previous = months.map { amount(totals(it)) }
            val baseTotal = previous.sum()
            val base = (baseTotal / 3.0).roundToLong()
            val delta = (value - baseTotal / 3.0).roundToLong()
            card.put("base", base).put("delta", delta).put("previousDelta", value - previous.first())
            // 比例基于未取整的月均；不足一分的真实差值也不应被显示成持平。
            val ratio = if (baseTotal > 0) (value - baseTotal / 3.0) / (baseTotal / 3.0) else null
            card.put("ratio", ratio ?: JSONObject.NULL)
            // 与对比卡同一阈值；差额取整为 0 时前端仍能按趋势给出涨跌。
            card.put("trend", when {
                ratio == null -> JSONObject.NULL
                ratio > 0.005 -> "higher"
                ratio < -0.005 -> "lower"
                else -> "flat"
            })
            // 每期取完整分类，再按变化量截取前三；按各期金额提前截断会漏掉新增长项。
            val historical = mutableMapOf<String, Long>()
            for (range in months) {
                val groups = group(range, "category")
                for (i in 0 until groups.length()) {
                    val item = groups.getJSONObject(i)
                    val name = item.getString("name")
                    historical[name] = historical.getOrDefault(name, 0L) + item.getLong("amount")
                }
            }
            val groups = group(f, "category")
            (0 until groups.length()).map { groups.getJSONObject(it) }.mapNotNull { item ->
                val name = item.getString("name")
                val change = (item.getLong("amount") - historical.getOrDefault(name, 0L) / 3.0).roundToLong()
                item.put("delta", change).takeIf { change > 0 }
            }.sortedWith(compareByDescending<JSONObject> { it.getLong("delta") }.thenBy { it.getString("name") })
                .take(3).forEach { rows.put(it) }
        }
        return ok(f, card.put("rows", rows))
    }

    /** 按周或按月输出时间序列；缺数据的桶补 0，走势才连续。 */
    private fun trend(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val groupBy = args.optString("groupBy", "month")
        if (groupBy !in setOf("week", "month")) throw IllegalArgumentException("趋势只能按周或按月分组")
        val byBucket = bucketTotals(f, groupBy)
        if (byBucket.isEmpty()) return noMatch(f)
        val series = JSONArray()
        for ((start, end) in buckets(f.from, f.through, groupBy)) {
            val totals = byBucket[bucketKey(start, groupBy)]
            series.put(JSONObject()
                .put("label", bucketLabel(start, end, groupBy))
                .put("from", start.toString()).put("through", end.toString())
                .put("income", totals?.income ?: 0L).put("expense", totals?.expense ?: 0L)
                .put("incomeCount", totals?.incomeCount ?: 0).put("expenseCount", totals?.expenseCount ?: 0))
        }
        val card = JSONObject().put("kind", "trend").put("groupBy", groupBy)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("series", series).put("detail", detailArgs(f))
        return ok(f, card)
    }

    private data class BucketTotals(
        var income: Long = 0L,
        var expense: Long = 0L,
        var incomeCount: Int = 0,
        var expenseCount: Int = 0,
    )

    /** 先按账单发生时间取数，再按本地时区归入周/月桶，避免 SQL 时区差异。 */
    private fun bucketTotals(f: Filters, by: String): Map<String, BucketTotals> {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        val result = mutableMapOf<String, BucketTotals>()
        store.readableDatabase.rawQuery(
            "SELECT r.occurred_at,r.direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r " +
                "WHERE $condition GROUP BY r.occurred_at,r.direction",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val date = java.time.Instant.ofEpochMilli(c.getLong(0)).atZone(zone).toLocalDate()
                val totals = result.getOrPut(bucketKey(date, by)) { BucketTotals() }
                if (c.getString(1) == "INCOME") {
                    totals.income += c.getLong(2); totals.incomeCount += c.getInt(3)
                } else {
                    totals.expense += c.getLong(2); totals.expenseCount += c.getInt(3)
                }
            }
        }
        return result
    }

    private fun buckets(from: LocalDate, through: LocalDate, by: String): List<Pair<LocalDate, LocalDate>> {
        val out = mutableListOf<Pair<LocalDate, LocalDate>>()
        var start = if (by == "month") from.withDayOfMonth(1)
        else from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        while (!start.isAfter(through)) {
            val end = if (by == "month") start.with(TemporalAdjusters.lastDayOfMonth()) else start.plusDays(6)
            out += start to end
            if (out.size > MAX_TREND_BUCKETS) throw IllegalArgumentException("区间太长，请缩短范围或改用按月分组")
            start = if (by == "month") start.plusMonths(1) else start.plusWeeks(1)
        }
        return out
    }

    private fun bucketKey(date: LocalDate, by: String): String =
        if (by == "month") "%04d-%02d".format(date.year, date.monthValue)
        else date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()

    private fun bucketLabel(start: LocalDate, end: LocalDate, by: String): String =
        if (by == "month") "${start.year}年${start.monthValue}月"
        else "${start.monthValue}/${start.dayOfMonth}-${end.monthValue}/${end.dayOfMonth}"

    private fun list(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val sort = args.optString("sort", "latest")
        if (sort !in setOf("latest", "amount")) throw IllegalArgumentException("排序只能是最近或金额")
        val limit = args.optInt("limit", 20).also { if (it !in 1..20) throw IllegalArgumentException("条数需在 1 到 20 之间") }
        val rows = records(f, sort, limit + 1)
        if (rows.length() == 0) return noMatch(f)
        val hasMore = rows.length() > limit
        if (hasMore) rows.remove(limit)
        val card = JSONObject().put("kind", "list").put("sort", sort).put("hasMore", hasMore)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("rows", rows).put("detail", detailArgs(f))
        // 待确认账单可能缺金额或疑似重复，卡片不汇总金额。
        if (!f.reviewOnly) card.put("count", rows.length())
        return ok(f, card)
    }

    // ---- 条件解析 ----

    private fun filters(args: JSONObject, previous: JSONObject?, selection: JSONObject?): Filters {
        // 追问沿用上一轮条件；只有模型明确说换话题（reset）才清空。
        // 早期实现用「日期不同=新话题」判断，导致「那上个月呢」丢掉餐饮等条件。
        val reset = args.optBoolean("reset", false)
        val merged = if (previous != null && !reset) JSONObject(previous.toString()) else JSONObject()
        // 本轮显式给了周期就以本轮为准，否则上一轮的日期区间会把新周期盖掉。
        // days/months 也算显式周期，换说法时必须一起清掉，否则旧区间优先级更高。
        if (args.has("from") || args.has("through") || args.has("period") || args.has("days") || args.has("months")) {
            merged.remove("from"); merged.remove("through"); merged.remove("period")
            merged.remove("days"); merged.remove("months")
        }
        // 本轮显式参数先落，再由澄清选择覆盖，保证用户点选的候选优先于模型的模糊词。
        for (key in args.keys()) {
            if (key in ARG_KEYS) merged.put(key, args.get(key))
        }
        selection?.optJSONObject("filters")?.let { picked -> pickInto(merged, picked) }
        val range = resolvePeriod(merged)
        val direction = when (merged.optString("direction").lowercase()) {
            "", "both" -> ""
            "expense" -> "EXPENSE"
            "income" -> "INCOME"
            else -> throw IllegalArgumentException("收支方向只能是收入或支出")
        }
        val category = merged.optString("category").trim().takeIf { it.isNotEmpty() }?.let { resolveCategory(it, direction) }
        val merchant = merged.optString("merchant").trim().takeIf { it.isNotEmpty() }?.let { resolveMerchant(it) }
        val keyword = merged.optString("keyword").trim().takeIf { it.isNotEmpty() }
            ?.also { if (it.length > 50) throw IllegalArgumentException("关键词过长") }
        val account = merged.optString("account").trim().takeIf { it.isNotEmpty() }?.let { resolveAccount(it) }
        val min = merged.opt("amountMin")?.takeIf { it != JSONObject.NULL }?.let { money(it) }
        val max = merged.opt("amountMax")?.takeIf { it != JSONObject.NULL }?.let { money(it) }
        if (min != null && max != null && min > max) throw IllegalArgumentException("金额下限不能大于上限")
        val tags = merged.optJSONArray("tags")?.let { array ->
            (0 until array.length()).map { array.optString(it).trim() }.filter { it.isNotEmpty() }
                .also { if (it.isNotEmpty()) BillTags.validate(it) }
        }.orEmpty()
        val reimbursement = merged.optString("reimbursement").takeIf { it in setOf("required", "notRequired") } ?: ""
        val reviewOnly = merged.optString("state") == "review"
        // 模型偶尔把单元素数组写成字符串，这里两种形态都接受。
        val exclude = run {
            val raw = merged.opt("exclude")
            val list = when (raw) {
                is JSONArray -> (0 until raw.length()).map { raw.optString(it).trim() }
                is String -> listOf(raw.trim())
                else -> emptyList()
            }.filter { it.isNotEmpty() }
            if (list.size > 5) throw IllegalArgumentException("最多排除 5 个词")
            list.firstOrNull { it.length > 20 }?.let { throw IllegalArgumentException("排除词过长") }
            list
        }
        return Filters(
            from = range.first, through = range.second, direction = direction,
            category = category, merchant = merchant, keyword = keyword,
            accountUid = account?.first, accountName = account?.second,
            amountMin = min, amountMax = max, tags = tags,
            reimbursement = reimbursement, reviewOnly = reviewOnly, exclude = exclude,
            excludedCategory = merged.optString("excludedCategory").takeIf { it.isNotBlank() && !merged.isNull("excludedCategory") },
        )
    }

    /** 消歧选择直接覆盖同名字段。 */
    private fun pickInto(target: JSONObject, picked: JSONObject) {
        for (key in picked.keys()) target.put(key, picked.get(key))
    }

    private fun resolvePeriod(args: JSONObject): Pair<LocalDate, LocalDate> {
        val from = args.optString("from").trim()
        val through = args.optString("through").trim()
        if (from.isNotEmpty() || through.isNotEmpty()) {
            val start = parseDate(from)
            var end = parseDate(through)
            if (start == null || end == null) throw IllegalArgumentException("日期格式需为 yyyy-MM-dd（也可省略年份为 MM-dd）")
            // 「12月20日到1月5日」这类跨年区间，结束日补一年。
            if (start > end && MONTH_DAY.matches(through)) end = end.plusYears(1)
            if (start > end) throw IllegalArgumentException("开始日期不能晚于结束日期")
            return start to end
        }
        val today = today()
        // 模型不知道今天是几号，「最近 7 天」「近半年」用数字表达，晚上再落到具体日期。
        val days = args.optInt("days", 0)
        if (days != 0) {
            if (days !in 1..366) throw IllegalArgumentException("最近天数需在 1 到 366 之间")
            return today.minusDays(days - 1L) to today
        }
        val months = args.optInt("months", 0)
        if (months != 0) {
            if (months !in 1..36) throw IllegalArgumentException("最近月数需在 1 到 36 之间")
            return today.minusMonths(months - 1L).withDayOfMonth(1) to today
        }
        return when (args.optString("period", "this_month")) {
            "today" -> today to today
            "yesterday" -> today.minusDays(1) to today.minusDays(1)
            "this_week" -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) to today
            "last_week" -> today.minusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { it to it.plusDays(6) }
            "this_month" -> today.withDayOfMonth(1) to today
            "last_month" -> today.minusMonths(1).withDayOfMonth(1).let { it to it.with(TemporalAdjusters.lastDayOfMonth()) }
            "this_quarter" -> quarterStart(today) to today
            "last_quarter" -> quarterStart(today).minusMonths(3) to quarterStart(today).minusDays(1)
            "this_year" -> today.withDayOfYear(1) to today
            "last_year" -> today.minusYears(1).withDayOfYear(1).let { it to it.with(TemporalAdjusters.lastDayOfYear()) }
            else -> throw IllegalArgumentException("不支持的统计周期")
        }
    }

    private fun quarterStart(date: LocalDate): LocalDate =
        LocalDate.of(date.year, ((date.monthValue - 1) / 3) * 3 + 1, 1)

    /** 从「月初至今」「本周至今」等日期形状还原自然周期，供没有显式 period 的追问使用。 */
    private fun inheritedNaturalPeriod(f: Filters, today: LocalDate): String = when {
        f.from == today.withDayOfMonth(1) && f.through == today -> "this_month"
        f.from == today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) && f.through == today -> "this_week"
        f.from == quarterStart(today) && f.through == today -> "this_quarter"
        f.from == today.withDayOfYear(1) && f.through == today -> "this_year"
        else -> ""
    }

    /** 对比基期：进行中的周期取等长前段，已结束的自然周期取完整上一周期。 */
    internal fun basePeriod(args: JSONObject, f: Filters): Pair<LocalDate, LocalDate> {
        val baseFrom = args.optString("baseFrom").trim()
        val baseThrough = args.optString("baseThrough").trim()
        if (baseFrom.isNotEmpty() || baseThrough.isNotEmpty()) {
            val start = parseDate(baseFrom) ?: throw IllegalArgumentException("对比起始日期格式需为 yyyy-MM-dd")
            val end = parseDate(baseThrough) ?: throw IllegalArgumentException("对比结束日期格式需为 yyyy-MM-dd")
            if (start > end) throw IllegalArgumentException("对比开始日期不能晚于结束日期")
            return start to end
        }
        val today = today()
        val natural = when {
            args.has("from") || args.has("through") || args.optInt("days") != 0 || args.optInt("months") != 0 -> ""
            args.has("period") -> args.optString("period")
            // 追问只继承日期时，按日期形状还原自然周期；否则「和上个月比」会取紧邻的 5 天。
            else -> inheritedNaturalPeriod(f, today)
        }
        val elapsed = ChronoUnit.DAYS.between(f.from, f.through)
        // 截止日期包含当天，上期天数较少时必须截在上期末，避免把本期账单也算进去。
        return when (natural) {
            "this_month" -> f.from.minusMonths(1).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_month" -> f.from.minusMonths(1).let { it to f.from.minusDays(1) }
            "this_week" -> f.from.minusWeeks(1).let { it to it.plusDays(elapsed) }
            "last_week" -> f.from.minusWeeks(1).let { it to f.from.minusDays(1) }
            "this_quarter" -> f.from.minusMonths(3).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_quarter" -> f.from.minusMonths(3).let { it to f.from.minusDays(1) }
            "this_year" -> f.from.minusYears(1).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_year" -> f.from.minusYears(1).let { it to f.from.minusDays(1) }
            // 自定义周期默认对比紧邻的前一段等长区间。
            else -> {
                val days = ChronoUnit.DAYS.between(f.from, f.through)
                val end = f.from.minusDays(1)
                end.minusDays(days) to end
            }
        }.also { if (it.second >= today.plusYears(1)) throw IllegalArgumentException("对比区间超出范围") }
    }

    private fun categoryPaths(directions: List<Direction>): Set<Pair<Direction, String>> = buildSet {
        for (direction in directions) CategoryCatalog.builtInNames(direction).forEach { add(direction to it) }
        store.customCategories().filter { it.direction in directions }.forEach {
            val path = if (it.parent == null) it.name else "${it.parent}/${it.name}"
            add(it.direction to path)
        }
    }

    private fun compact(s: String) = s.replace(CATEGORY_NAME_SEPARATOR, "").lowercase(java.util.Locale.ROOT)

    internal fun localSubject(text: String, direction: String): Pair<String, String>? {
        val name = text.trim()
        if (name.isEmpty()) return null
        val directions = Direction.entries.filter { direction.isBlank() || direction.equals("both", true) || it.name.equals(direction, true) }
        if (directions.isEmpty()) return null
        val renames = store.categoryRenames()
        val candidates = categoryPaths(directions).map { (type, path) -> path to CategoryNames.labels(renames, type, path) }
        fun key(value: String) = compact(java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC))
        val normalized = key(name)
        val exact = candidates.filter { (path, label) -> path == name || label == name }
        val categories = exact.ifEmpty {
            candidates.filter { (path, label) ->
                normalized.isNotEmpty() && listOf(path, label).any { key(it) == normalized || key(it.substringAfterLast('/')) == normalized }
            }
        }.map { it.first }.distinct()
        if (categories.size > 1) return null
        val merchant = isTrustedMerchant(name) && store.readableDatabase.rawQuery(
            "SELECT 1 FROM records r WHERE r.merchant=? AND r.state='POSTED' " +
                "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id) LIMIT 1", arrayOf(name),
        ).use { it.moveToFirst() }
        return when {
            merchant && categories.isEmpty() -> "merchant" to name
            !merchant && categories.size == 1 -> "category" to categories.single()
            else -> null
        }
    }

    internal fun localPeriod(period: String): Pair<LocalDate, LocalDate> =
        resolvePeriod(JSONObject().put("period", period))

    private fun resolveCategory(name: String, direction: String): String {
        val directions = if (direction.isEmpty()) Direction.entries else listOf(Direction.valueOf(direction))
        val known = categoryPaths(directions).mapTo(mutableSetOf()) { it.second }
        store.categoryRenames().forEach { known += it.name }
        val target = compact(name)
        val matched = known.firstOrNull { it == name }
            ?: known.filter { it.substringAfterLast('/') == name }.singleOrNull()
            ?: known.filter { compact(it) == target }.singleOrNull()
            ?: known.filter { compact(it.substringAfterLast('/')) == target }.singleOrNull()
            ?: run {
                val hints = known.filter {
                    val c = compact(it)
                    target.isNotEmpty() && (c.contains(target) || target.contains(c))
                }.sorted().take(8)
                val builtins = directions
                    .flatMap(CategoryCatalog::topLevelNames)
                    .distinct().joinToString("、")
                val extra = if (hints.isNotEmpty()) "；相近分类：${hints.joinToString("、")}" else ""
                throw IllegalArgumentException("没有找到分类「$name」$extra；可用一级分类：$builtins")
            }
        return matched
    }

    private fun resolveMerchant(term: String): String {
        val all = mutableListOf<String>()
        store.readableDatabase.rawQuery("SELECT DISTINCT merchant FROM records WHERE merchant<>'' AND state='POSTED' LIMIT 2000", null).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)
                if (isTrustedMerchant(name)) all += name
            }
        }
        all.firstOrNull { it == term }?.let { return it }
        val hits = all.filter { it.contains(term) }
        return when (hits.size) {
            1 -> hits.first()
            0 -> throw IllegalArgumentException("没有找到商户「$term」")
            else -> throw AssistantChoiceException("merchant", term, hits.take(8))
        }
    }

    internal fun accounts(args: JSONObject): JSONObject = queryResult {
        val term = args.optString("account").trim()
        val list = if (term.isNotEmpty()) listOf(matchAccount(term)) else store.accounts()
        if (list.isEmpty()) {
            return@queryResult status("no_match").put("message", "当前还没有添加任何资产或负债账户")
        }
        val totalAssets = list.filter { it.includedInAssets && it.type == AccountType.ASSET }.sumOf { it.amountCents }
        val totalLiabilities = list.filter { it.includedInAssets && it.type == AccountType.LIABILITY }.sumOf { it.amountCents }
        val netWorth = totalAssets - totalLiabilities
        val rows = JSONArray()
        for (a in list) {
            rows.put(
                JSONObject()
                    .put("name", a.name)
                    .put("type", a.type.name)
                    .put("kind", a.kind)
                    .put("amountCents", a.amountCents)
                    .put("includedInAssets", a.includedInAssets),
            )
        }
        val card = JSONObject()
            .put("kind", "accounts")
            .put("totalAssets", totalAssets)
            .put("totalLiabilities", totalLiabilities)
            .put("netWorth", netWorth)
            .put("accounts", rows)
        status("ok").put("card", card)
    }

    internal fun accountBalance(name: String): JSONObject = queryResult {
        val term = name.trim()
        require(term.isNotEmpty()) { "请指定要查询的账户名称" }
        val account = matchAccount(term)
        val label = if (account.type == AccountType.LIABILITY) "当前账户待还金额" else "当前账户可用余额"
        status("ok").put("explanation", "「${account.name}」的$label 为 ${Money.display(account.amountCents)} 元。")
            .put("account", JSONObject().put("name", account.name).put("type", account.type.name)
                .put("amountCents", account.amountCents).put("currency", "CNY"))
    }

    /** 返回 (uid, 显示名)：本地筛选用 uid，卡片回显用名字。 */
    private fun resolveAccount(term: String): Pair<String, String> = matchAccount(term).let { it.uid to it.name }

    private fun matchAccount(term: String): LedgerAccount {
        val accounts = store.accounts()
        val key = LedgerAccount.nameKey(term)
        require(key.isNotEmpty()) { "请指定要查询的账户名称" }
        val exact = accounts.filter { LedgerAccount.nameKey(it.name) == key }
        val hits = exact.ifEmpty { accounts.filter { LedgerAccount.nameKey(it.name).contains(key) } }
        return when (hits.size) {
            1 -> hits.single()
            0 -> throw IllegalArgumentException("没有找到账户「$term」")
            else -> {
                val unambiguous = hits.groupBy { LedgerAccount.nameKey(it.name) }.values.mapNotNull { it.singleOrNull()?.name }
                throw AssistantChoiceException("account", term, unambiguous.take(8))
            }
        }
    }

    // ---- 统计查询（与统计页同一口径） ----

    internal data class Totals(val income: Long, val expense: Long, val incomeCount: Int, val expenseCount: Int)

    internal fun where(f: Filters): Pair<String, List<String>> {
        val amount = ReimbursementStore.statisticalAmountSql()
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (f.reviewOnly) {
            // 待确认账单与已入账统计分开，不套统计口径的金额条件。
            clauses += "r.state<>'POSTED'"
            clauses += "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"
        } else {
            clauses += "r.state='POSTED' AND (r.direction='EXPENSE' OR (r.direction='INCOME' AND $amount>0))"
            clauses += "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"
        }
        when (f.reimbursement) {
            "required" -> clauses += "r.requires_reimbursement=1"
            "notRequired" -> clauses += "r.requires_reimbursement=0"
        }
        clauses += "r.occurred_at>=? AND r.occurred_at<?"
        args += startMillis(f.from).toString()
        args += startMillis(f.through.plusDays(1)).toString()
        if (f.direction.isNotEmpty()) {
            clauses += if (f.direction == "EXPENSE") "(r.direction=? OR r.direction IS NULL)" else "r.direction=?"
            args += f.direction
        }
        f.category?.let {
            clauses += CategoryCatalog.matchesSql("r.category")
            args += it; args += it; args += it
        }
        f.excludedCategory?.let { clauses += "$CATEGORY_GROUP<>?"; args += it }
        if (f.candidateIds.isNotEmpty()) {
            clauses += "r.id IN (${f.candidateIds.joinToString { "?" }})"
            args += f.candidateIds.map { it.toString() }
        }
        f.merchant?.let { clauses += "r.merchant=?"; args += it }
        f.keyword?.let {
            // 备注只在这里参与匹配，查询结果里的 note 会在出站前裁掉。
            clauses += "(r.merchant LIKE ? ESCAPE '\\' OR r.category LIKE ? ESCAPE '\\' OR r.note LIKE ? ESCAPE '\\')"
            val like = "%${likeEscape(it)}%"
            args += like; args += like; args += like
        }
        f.accountUid?.let { clauses += "r.account_uid=?"; args += it }
        f.amountMin?.let { clauses += "$amount>=CAST(? AS INTEGER)"; args += it.toString() }
        f.amountMax?.let { clauses += "$amount<=CAST(? AS INTEGER)"; args += it.toString() }
        if (f.tags.isNotEmpty()) {
            for (tag in f.tags) { clauses += "instr(r.tags,?)>0"; args += BillTags.toStorage(listOf(tag)) }
        }
        // 排除词同时匹配商户、分类和备注；分类用包含匹配，一级分类能连带排除子类。
        for (term in f.exclude) {
            clauses += "(COALESCE(r.merchant,'') NOT LIKE ? ESCAPE '\\' AND COALESCE(r.category,'') NOT LIKE ? ESCAPE '\\' AND COALESCE(r.note,'') NOT LIKE ? ESCAPE '\\')"
            val like = "%${likeEscape(term)}%"
            args += like; args += like; args += like
        }
        return clauses.joinToString(" AND ") to args
    }

    internal fun totals(f: Filters): Totals {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        var income = 0L; var expense = 0L; var incomeCount = 0; var expenseCount = 0
        store.readableDatabase.rawQuery(
            "SELECT r.direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE $condition GROUP BY 1",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == "INCOME") { income = c.getLong(1); incomeCount = c.getInt(2) }
                else { expense = c.getLong(1); expenseCount = c.getInt(2) }
            }
        }
        return Totals(income, expense, incomeCount, expenseCount)
    }

    private fun group(f: Filters, by: String, limit: Int? = null): JSONArray {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        val column = if (by == "merchant") "r.merchant" else CATEGORY_GROUP
        val limitSql = if (limit == null || by == "merchant") "" else " LIMIT $limit"
        val rows = JSONArray()
        store.readableDatabase.rawQuery(
            "SELECT $column,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE $condition GROUP BY 1 ORDER BY 2 DESC,1$limitSql",
            args.toTypedArray(),
        ).use { c ->
            while ((limit == null || rows.length() < limit) && c.moveToNext()) {
                if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("已停止查询")
                val name = c.getString(0)
                if (by == "merchant" && !isTrustedMerchant(name)) continue
                rows.put(JSONObject().put("name", name).put("amount", c.getLong(1)).put("count", c.getInt(2)))
            }
        }
        return rows
    }

    /** 统计页的金额和笔数只用于核对，建议使用本机重新查询的分组。 */
    internal fun checkedExpenses(slice: JSONObject, reimbursement: String): Filters {
        val from = LocalDate.parse(slice.getString("from"))
        val through = LocalDate.parse(slice.getString("through"))
        require(from <= through && reimbursement in setOf("", "required", "notRequired"))
        val filter = Filters(from, through, "EXPENSE", reimbursement = reimbursement)
        val local = totals(filter)
        fun integer(key: String): Long = when (val value = slice.get(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> throw IllegalArgumentException("统计数字无效")
        }
        require(integer("amountCents") == local.expense && integer("count") == local.expenseCount.toLong())
        return filter
    }

    internal fun isBudgetMonth(filter: Filters): Boolean {
        val start = filter.from
        return filter.reimbursement.isEmpty() && start.dayOfMonth == 1 &&
            filter.through == minOf(start.plusMonths(1).minusDays(1), today())
    }

    internal fun analysisGroups(filter: Filters, by: String): Map<String, JSONObject> {
        val rows = group(filter, by)
        return (0 until rows.length()).associate { index ->
            val row = rows.getJSONObject(index)
            row.optString("name") to row
        }
    }

    internal fun expenseDetail(filter: Filters, merchant: String?) = detailArgs(filter.copy(merchant = merchant))

    /** 报告明细与合计共用筛选；点分类只收窄范围，不替换原查询的二级分类。 */
    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject {
        require((beforeAt == 0L && beforeId == 0L) || beforeId > 0)
        val carry = detail.getJSONObject("carry")
        val (from, through) = resolvePeriod(carry)
        val direction = detail.getString("direction")
        require(direction in setOf("EXPENSE", "INCOME"))
        // 使用卡片保存的精确商户和账户 ID，改名后也不会重新做模糊匹配。
        fun text(key: String) = detail.optString(key).takeIf { !detail.isNull(key) && it.isNotEmpty() }
        fun words(key: String) = detail.getJSONArray(key).let { array ->
            (0 until array.length()).map { array.getString(it) }
        }
        val saved = Filters(from, through, direction,
            category = text("category"), merchant = text("merchant"), keyword = text("keyword"),
            accountUid = text("accountUid"), amountMin = text("amountMin")?.let(::money),
            amountMax = text("amountMax")?.let(::money), tags = words("tags"),
            reimbursement = detail.getString("reimbursement"), exclude = words("exclude"),
            excludedCategory = text("excludedCategory"))
        val f = if (detail.has("candidateKind")) {
            require(category == null && direction == "EXPENSE")
            insights.resolveCandidate(saved, detail)
        } else saved
        val limit = 50
        val (condition, filterArgs) = where(f)
        val groupCondition = if (category == null) "" else " AND $CATEGORY_GROUP=?"
        val totalArgs = filterArgs.toMutableList().apply { if (category != null) add(category) }
        var income = 0L; var expense = 0L; var incomeCount = 0; var expenseCount = 0
        val statisticalAmount = ReimbursementStore.statisticalAmountSql()
        store.readableDatabase.rawQuery(
            "SELECT r.direction,COALESCE(SUM($statisticalAmount),0),COUNT(*) FROM records r " +
                "WHERE $condition$groupCondition GROUP BY r.direction", totalArgs.toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == "INCOME") {
                    income = cursor.getLong(1); incomeCount = cursor.getInt(2)
                } else {
                    expense = cursor.getLong(1); expenseCount = cursor.getInt(2)
                }
            }
        }
        val rows = records(f, "latest", limit + 1, category, beforeAt, beforeId)
        val more = rows.length() > limit
        if (more) rows.remove(limit)
        // 明细弹层复用统计页的记录字段，金额沿用报告的统计口径。
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            row.put("statisticalAmountCents", row.remove("amount"))
            row.remove("note")
        }
        val last = rows.optJSONObject(rows.length() - 1)
        val total = if (direction == "INCOME") income to incomeCount else expense to expenseCount
        return JSONObject().put("ok", true).put("records", rows).put("hasMore", more)
            .put("amount", total.first).put("count", total.second)
            .put("nextCursor", if (more && last != null) JSONObject()
                .put("occurredAt", last.getLong("occurredAt")).put("id", last.getLong("id")) else JSONObject.NULL)
    }

    private fun records(f: Filters, sort: String, limit: Int, group: String? = null, beforeAt: Long = 0, beforeId: Long = 0): JSONArray {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, filters) = where(f)
        val args = filters.toMutableList()
        val extra = buildString {
            if (group != null) { append(" AND $CATEGORY_GROUP=?"); args += group }
            if (beforeId != 0L) {
                append(" AND (r.occurred_at<? OR (r.occurred_at=? AND r.id<?))")
                args += listOf(beforeAt.toString(), beforeAt.toString(), beforeId.toString())
            }
        }
        // 按序号排序（SQLite 从 1 开始）：第 5 列才是统计金额；写错列会按备注排序。
        val order = if (sort == "amount") "5 DESC,r.occurred_at DESC,r.id DESC" else "r.occurred_at DESC,r.id DESC"
        val rows = JSONArray()
        store.readableDatabase.rawQuery(
            "SELECT r.id,r.merchant,r.category,r.note,$amount,r.direction,r.occurred_at,r.state FROM records r " +
                "WHERE $condition$extra ORDER BY $order LIMIT $limit",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) rows.put(JSONObject().put("id", c.getLong(0)).put("merchant", c.getString(1))
                .put("category", c.getString(2)).put("note", c.getString(3))
                .put("amount", c.getLong(4)).put("direction", c.getString(5))
                .put("occurredAt", c.getLong(6)).put("state", c.getString(7)))
        }
        return rows
    }

    internal fun detailArgs(f: Filters): JSONObject = JSONObject()
        .put("from", f.from.toString()).put("through", f.through.toString())
        .put("direction", f.direction).put("category", f.category ?: JSONObject.NULL)
        .put("merchant", f.merchant ?: JSONObject.NULL).put("keyword", f.keyword ?: JSONObject.NULL)
        .put("accountUid", f.accountUid ?: JSONObject.NULL)
        .put("amountMin", f.amountMin ?: JSONObject.NULL).put("amountMax", f.amountMax ?: JSONObject.NULL)
        .put("tags", JSONArray(f.tags)).put("reimbursement", f.reimbursement)
        .put("exclude", JSONArray(f.exclude)).put("excludedCategory", f.excludedCategory)
        .put("state", if (f.reviewOnly) "review" else "posted")
        // 下一轮追问的继承源：只含用户可见条件，不含内部标识。
        .put("carry", JSONObject()
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("direction", if (f.direction.isEmpty()) "" else f.direction.lowercase())
            .put("category", f.category ?: "").put("merchant", f.merchant ?: "").put("keyword", f.keyword ?: "")
            .put("account", f.accountName ?: "")
            .put("amountMin", f.amountMin ?: JSONObject.NULL)
            .put("amountMax", f.amountMax ?: JSONObject.NULL)
            .put("tags", JSONArray(f.tags)).put("reimbursement", f.reimbursement)
            .put("exclude", JSONArray(f.exclude)).put("excludedCategory", f.excludedCategory)
            .put("state", if (f.reviewOnly) "review" else ""))

    private fun queryJson(f: Filters) = JSONObject().put("from", f.from.toString()).put("through", f.through.toString())

    // ---- 结果包装 ----

    private fun ok(f: Filters, card: JSONObject): JSONObject =
        JSONObject().put("status", "ok").put("query", queryJson(f)).put("card", card)

    private fun noMatch(f: Filters): JSONObject =
        JSONObject().put("status", "no_match").put("message", "这段时间没有符合条件的账单").put("query", queryJson(f))

    private fun status(value: String) = JSONObject().put("status", value)

    // ---- 小工具 ----

    private fun parseDate(text: String): LocalDate? {
        if (DATE.matches(text)) {
            return runCatching { LocalDate.parse(text) }.getOrNull()
                ?.takeIf { !it.isBefore(LocalDate.of(1800, 1, 1)) && !it.isAfter(LocalDate.of(2100, 12, 31)) }
        }
        // 用户常说「5月1日」而不带年份：按最近一次发生推断，晚于今天的算去年。
        if (MONTH_DAY.matches(text)) {
            val today = today()
            val date = runCatching {
                LocalDate.of(today.year, text.substring(0, 2).toInt(), text.substring(3, 5).toInt())
            }.getOrNull() ?: return null
            return if (date.isAfter(today)) date.minusYears(1) else date
        }
        return null
    }

    private fun startMillis(date: LocalDate): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

    /** 转义 LIKE 的通配符，避免用户输入 % 或 _ 时把整表匹配出来。 */
    private fun likeEscape(text: String): String =
        text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun money(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: throw IllegalArgumentException("金额需为整数分")
        else -> throw IllegalArgumentException("金额需为整数分")
    }.also { if (it < 0) throw IllegalArgumentException("金额不能为负") }

    private companion object {
        // 含斜杠的内置一级（会员/通讯）不能按首个斜杠截断。
        val CATEGORY_GROUP = buildString {
            append("CASE ")
            for (direction in net.ankio.ledger.core.Direction.entries) {
                for (name in CategoryCatalog.topLevelNames(direction).filter { '/' in it }) {
                    val literal = "'${name.replace("'", "''")}'"
                    append("WHEN r.direction='${direction.name}' AND ${CategoryCatalog.matchesSql("r.category", literal)} THEN $literal ")
                }
            }
            append("ELSE substr(r.category,1,instr(r.category||'/','/')-1) END")
        }
        val CATEGORY_NAME_SEPARATOR = Regex("[/\\s·\\-_]+")
        val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
        val MONTH_DAY = Regex("\\d{2}-\\d{2}")
        // 趋势图最多 60 个桶（约 5 年按月或 14 个月按周），再长就不适合在一屏里看。
        const val MAX_TREND_BUCKETS = 60
        // 白名单键：未知参数一律丢弃，防止模型塞入任意筛选表达式。
        val ARG_KEYS = setOf(
            "period", "from", "through", "direction", "category", "merchant", "keyword", "account",
            "amountMin", "amountMax", "tags", "reimbursement", "state", "days", "months", "exclude",
        )
    }
}

/** 分转元，仅用于卡片条件回显。 */
private fun centsText(cents: Long): String = "%d.%02d".format(cents / 100, cents % 100)

/** 条件有多个匹配时抛出；[field] 是澄清字段，[candidates] 是用户可点的候选。 */
class AssistantChoiceException(
    val field: String,
    val term: String,
    val candidates: List<String>,
) : Exception("「$term」有多个匹配，请选择")
