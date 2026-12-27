package net.ankio.ledger.assistant

import net.ankio.ledger.core.LedgerAnalysisPlanner
import net.ankio.ledger.core.LedgerAnalysisPlanner.CashFlow
import net.ankio.ledger.core.LedgerAnalysisPlanner.SavingsCheck
import net.ankio.ledger.core.Money
import org.json.JSONArray
import org.json.JSONObject

private typealias LocalAnalysisQuery = suspend (String, JSONObject, JSONObject?) -> JSONObject

/** Composes only guarded, read-only queries. The chosen branches share the primary card's resolved scope. */
internal class AssistantLocalAnalysis(private val query: AssistantQueryService) {
    suspend fun run(
        goal: String,
        arguments: Map<String, Any?>,
        previous: JSONObject?,
        execute: LocalAnalysisQuery,
    ): JSONObject {
        val args = JSONObject(arguments)
        args.remove("kind")
        if (goal == "savings" && dateKeys.none(args::has) && (previous == null || args.optBoolean("reset"))) {
            args.put("days", 30)
        }
        return when (goal) {
            "savings" -> savings(args, previous, execute)
            "budget_outlook" -> budgetOutlook(args, previous, execute)
            "attribution" -> expenseAttribution(args, previous, execute)
            "frequency" -> execute("ledger_insight", args.put("kind", "frequency"), previous)
            else -> JSONObject().put("status", "unsupported").put("message", "当前不支持这项账本分析。")
        }
    }

    private suspend fun savings(args: JSONObject, previous: JSONObject?, execute: LocalAnalysisQuery): JSONObject {
        val result = execute("local_savings_snapshot", args, previous)
        val source = result.okCard() ?: return result
        val card = JSONObject(source.toString())
        val periods = result.getJSONArray("cashFlow").objects()
        result.remove("cashFlow")
        val historical = periods.drop(1)
        fun flow(period: JSONObject) = CashFlow(period.getLong("income"), period.getLong("expense"))
        val analysis = LedgerAnalysisPlanner.savings(flow(periods.first()), historical.takeIf { bases ->
            bases.all { it.getBoolean("hasHistory") }
        }.orEmpty().map(::flow))
        val base = analysis.base
        val current = analysis.current
        val explanation = buildString {
            append("本期账面结余 ${yuan(current.balance)}，收入 ${yuan(current.income)}，支出 ${yuan(current.expense)}。")
            current.balanceRate?.let { append("账面结余率为 ${it.toPlainString()}%。") }
            if (base == null) {
                card.put("reason", "insufficient_history")
                append("基期账单历史不足，暂时无法判断变化原因。")
            } else {
                val monthly = historical.size == 3
                val baseline = if (monthly) "前三个月同期月均" else "基期"
                val balanceChange = requireNotNull(analysis.balanceChange)
                val incomeChange = requireNotNull(analysis.incomeChange)
                val expenseChange = requireNotNull(analysis.expenseChange)
                val balancePhrase = movement(balanceChange, "增加", "下降", "持平")
                val incomePhrase = movement(incomeChange, "多收", "少收", "收入持平")
                val expensePhrase = movement(expenseChange, "多花", "少花", "支出持平")
                val startingBalance = if (balanceChange == 0L) "结余仍为 ${yuan(base.balance)}" else "结余从 ${yuan(base.balance)} $balancePhrase"
                append("与${baseline}相比，${startingBalance}。${incomePhrase}，${expensePhrase}。")
                card.getJSONArray("sections").put(JSONObject().put("title", "账面结余变化").put("rows", JSONArray(listOf(
                    row("${baseline}结余", yuan(base.balance)),
                    row("结余变化", balancePhrase),
                    row("收入变化", incomePhrase),
                    row("支出变化", expensePhrase),
                ))))
                val days = periods.map { java.time.temporal.ChronoUnit.DAYS.between(
                    java.time.LocalDate.parse(it.getString("from")), java.time.LocalDate.parse(it.getString("through")),
                ) }
                if (days.distinct().size > 1) append("各期天数不同，以上为账面区间金额对比。")
            }
        }
        val carry = card.carry()
        val supplemental = mutableListOf<String>()
        for (check in analysis.checks) {
            when (check) {
                SavingsCheck.INCOME_SOURCES -> {
                    val sources = execute("local_income_sources", JSONObject(), carry).okCard()
                    if (sources?.optLong("incomeDelta", Long.MIN_VALUE) == analysis.incomeChange) {
                        card.appendSections(requireNotNull(sources))
                    } else supplemental += "收入来源明细暂未查到。"
                }
                SavingsCheck.EXPENSE_ATTRIBUTION -> {
                    val result = expenseAttribution(JSONObject(), carry, execute)
                    val expenses = result.okCard()
                    if (expenses?.optJSONObject("summary")?.optLong("delta", Long.MIN_VALUE) == analysis.expenseChange) {
                        card.appendSections(requireNotNull(expenses), "支出归因 · ")
                        if (expenses.optString("reason") == "partial_analysis") supplemental += "部分支出明细暂未查到。"
                    } else supplemental += "支出增减明细暂未查到。"
                }
            }
        }
        if (supplemental.isNotEmpty()) card.put("reason", "partial_analysis")
        return result.put("card", card.put("explanation", explanation + supplemental.joinToString("")))
    }

    private suspend fun expenseAttribution(args: JSONObject, previous: JSONObject?, execute: LocalAnalysisQuery): JSONObject {
        val result = execute("ledger_insight", args.put("kind", "attribution"), previous)
        val source = result.okCard() ?: return result
        if ((source.optJSONObject("summary")?.optLong("delta") ?: 0) <= 0) return result
        val top = source.getJSONArray("sections").objects().asSequence()
            .flatMap { it.getJSONArray("rows").objects().asSequence() }
            .firstOrNull { it.optString("category").isNotBlank() && it.optLong("delta") > 0 }
            ?: return result
        val periods = top.getJSONArray("periods").objects()
        if (periods.first().getLong("count") == 0L || periods.drop(1).none { it.getLong("count") > 0 }) return result
        val category = top.getString("category")
        val carry = source.carry()
        val scope = JSONObject().put("kind", "frequency")
        if (carry.optString("category").isBlank()) scope.put("category", category)
        val followUp = execute("ledger_insight", scope, carry).okCard()
        val card = JSONObject(source.toString())
        if (followUp != null && !followUp.has("reason")) {
            card.appendSections(followUp, "$category · ")
            card.put("explanation", "${card.getString("explanation")}${category}频次核对：${followUp.getString("explanation")}")
        } else {
            card.put("reason", "partial_analysis")
            card.put("explanation", "${card.getString("explanation")}消费天数暂未查到。")
        }
        return result.put("card", card)
    }

    private suspend fun budgetOutlook(args: JSONObject, previous: JSONObject?, execute: LocalAnalysisQuery): JSONObject {
        val result = execute("ledger_insight", args.put("kind", "budget"), previous)
        val source = result.okCard() ?: return result
        val card = JSONObject(source.toString()).put("insightKind", "budget_outlook").put("title", "月底预算展望")
        card.carry().put("insightKind", "budget_outlook")
        result.put("card", card)
        if (card.has("reason")) return result
        val (monthStart, today) = query.localPeriod("this_month")
        if (card.getString("from") != monthStart.toString() || card.getString("through") != today.toString()) {
            return result.put("card", card.put("explanation", "${card.getString("explanation")}该月已结束，以上为实际使用情况。"))
        }
        if (card.getLong("remainingCents") < 0) return result
        val forecast = execute("ledger_insight", JSONObject().put("kind", "forecast"), source.carry()).okCard()
        val baseExplanation = card.getString("explanation")
        if (forecast == null) {
            card.put("reason", "partial_analysis").put("explanation", "$baseExplanation 月末支出暂未估算。")
            return result
        }
        card.appendSections(forecast)
        if (!forecast.has("forecastCents")) {
            if (forecast.has("reason")) card.put("reason", forecast.getString("reason"))
            card.put("explanation", baseExplanation + forecast.getString("explanation"))
            return result
        }
        val estimate = maxOf(forecast.getLong("forecastCents"), card.getLong("spentCents"))
        val gap = card.getLong("limitCents") - estimate
        val outlook = movement(gap, "预计剩余", "预计超出", "预计刚好用完")
        card.getJSONArray("sections").put(JSONObject().put("title", "按当前支出速度估算").put("rows", JSONArray(listOf(
            row("月底支出", yuan(estimate)), row("预算展望", outlook),
        ))))
        val forecastExplanation = if (estimate > forecast.getLong("forecastCents")) {
            "按本月完整自然日的支出速度估算，计入今天已经入账的支出后，月底支出预计至少 ${yuan(estimate)}。"
        } else forecast.getString("explanation")
        card.put("explanation", "$baseExplanation${forecastExplanation}按此估算，$outlook。")
        return result
    }

    private fun JSONObject.okCard() = optJSONObject("card").takeIf { optString("status") == "ok" }
    private fun JSONObject.carry() = getJSONObject("detail").getJSONObject("carry")

    private fun JSONObject.appendSections(source: JSONObject, titlePrefix: String = "") {
        val target = getJSONArray("sections")
        for (section in source.getJSONArray("sections").objects()) {
            target.put(JSONObject(section.toString()).put("title", titlePrefix + section.getString("title")))
        }
    }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun row(label: String, value: String) = JSONObject().put("label", label).put("value", value)
    private fun yuan(cents: Long) = "${Money.display(cents)} 元"

    private fun movement(delta: Long, higher: String, lower: String, flat: String): String = when {
        delta > 0 -> "$higher ${yuan(delta)}"
        delta < 0 -> "$lower ${yuan(-delta)}"
        else -> flat
    }

    private companion object {
        val dateKeys = setOf("period", "from", "through", "days", "months")
    }
}
