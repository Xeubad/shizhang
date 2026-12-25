package net.ankio.ledger.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import net.ankio.ledger.core.LocalIntent
import net.ankio.ledger.core.LocalLedgerIntent
import org.json.JSONArray
import org.json.JSONObject

internal data class HarnessTurn(
    val result: AssistantResult,
    val cards: List<JSONObject> = emptyList(),
    val carry: JSONObject? = null,
    val choice: JSONObject? = null,
    val source: String = "local",
    val offer: LocalQuery? = null,
    val offerLabel: String = "",
    val resetScope: Boolean = false,
)

internal data class HarnessModel(val access: AssistantModelAccess, val history: List<Pair<String, String>>)

/** 同一轮任务共用预算、已核验的结果和取消条件，本机计划不需要访问模型设置。 */
internal class AssistantHarness(
    private val query: AssistantQueryService,
    private val transport: AssistantTransport,
    private val getModel: () -> HarnessModel?,
    private val isCurrent: () -> Boolean,
    onProgress: (AssistantProgress) -> Unit,
) {
    private val guard = AssistantRunGuard()
    private val registry = AssistantToolRegistry(query)
    private val tracker = AssistantProgressTracker(onProgress)
    private val runtime = AssistantRuntime(query, transport)
    private val evidence = mutableListOf<JSONObject>()
    private val model by lazy(getModel)

    suspend fun run(
        question: String,
        previous: JSONObject?,
        selected: JSONObject? = null,
        followUp: InsightSelection? = null,
        accepted: LocalQuery? = null,
        asksToAccept: Boolean = false,
        reset: Boolean = false,
        choicePlan: LocalQuery? = null,
        balanceName: String? = null,
    ): HarnessTurn = try {
        withTimeout(90_000L) {
            checkCurrent()
            when {
                reset -> reply("好呀，小拾先把刚才的话题放一放。接下来想聊什么？").copy(resetScope = true)
                followUp != null -> finish(runInterruptible { followUp.run(query) }, "ledger_insight", question)
                balanceName != null -> account(balanceName)
                choicePlan != null -> resolve(choicePlan, question, previous, selected)
                accepted != null -> resolve(accepted, question, null, null)
                asksToAccept -> clarify("你想让小拾看哪段时间、哪类支出？也可以直接点上方的明细。")
                outsideFacts.containsMatchIn(question) -> external(question, previous)
                writesLedger.containsMatchIn(question) -> refuseWrite(question)
                else -> route(question, previous, selected)
            }.also { checkCurrent() }
        }
    } catch (error: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        checkCurrent()
        partial("这一轮没在限时内查完。")
    }

    private suspend fun refuseWrite(question: String): HarnessTurn {
        val refusal = "小拾只能查账，不能新增、修改或删除账单。"
        val period = if ("昨天" in question) "yesterday" else if ("今天" in question) "today" else return reply(refusal)
        val result = execute("ledger_list", mapOf("period" to period), null)
        val card = result.optJSONObject("card") ?: return reply(refusal)
        return reply(refusal + "\n如果你想核对，以下是当天的记录。\n" + runtime.listAnswer(card, false))
    }

    private suspend fun route(question: String, previous: JSONObject?, selected: JSONObject?): HarnessTurn {
        val adjusted = question.replaceFirst(explainSuffix, "").trim()
        val intent = LocalLedgerIntent.parse(adjusted, previous != null)
        return when (intent) {
            is LocalIntent.Query -> {
                val carry = previous.takeIf { intent.inherit }
                val tool = intent.tool.ifBlank { carry?.optString("primaryTool").orEmpty().ifBlank { "ledger_summary" } }
                val priorOptions = carry?.optJSONObject("toolOptions")?.takeIf { carry.optString("primaryTool") == tool }
                val args = priorOptions?.let(::localArguments).orEmpty().toMutableMap().apply { putAll(intent.arguments) }
                if (tool == "ledger_insight" && "kind" !in args) {
                    val kind = carry?.optString("insightKind").orEmpty()
                    if (kind !in existingInsights) return clarify("想看支出变化、已用预算，还是那段时间的账单？")
                    args["kind"] = kind
                }
                if (tool in compositeGoals) return analyze(tool, args, carry, question)
                val local = resolve(LocalQuery(tool, args), question, carry, selected)
                if (deepExplanation.containsMatchIn(question) && carry == null && selected == null) explain(local, question) else local
            }
            is LocalIntent.Clarify -> clarify(intent.message)
            is LocalIntent.Analysis -> {
                val carry = previous.takeIf { intent.arguments["_inherit"] == true }
                val local = analyze(intent.goal, intent.arguments - "_inherit", carry, question)
                if (carry == null && deepExplanation.containsMatchIn(question)) explain(local, question) else local
            }
            is LocalIntent.Account -> account(intent.name)
            LocalIntent.Unknown -> when {
                AssistantConversation.isChat(question, previous != null) -> chat(question)
                previous != null && privateFollowUp.containsMatchIn(question) -> clarify("小拾需要再确认一下。你想沿用哪个日期或筛选条件？")
                else -> interpret(question)
            }
        }
    }

    private suspend fun account(name: String): HarnessTurn {
        tracker.start("checking")
        val result = runInterruptible { query.accountBalance(name) }
        val ok = result.optString("status") == "ok"
        tracker.finish("checking", ok)
        val answer = if (ok) reply("小拾帮你核对了。" + result.getString("explanation")) else finish(result, "account_balance", "")
        return answer.copy(choice = answer.choice?.put("tool", "account_balance"))
    }

    private suspend fun resolve(plan: LocalQuery, question: String, previous: JSONObject?, selected: JSONObject?): HarnessTurn {
        val args = prepare(plan.args) ?: return clarify("小拾还不能确定你指的是哪个商户或分类。可以说「商户…」或「分类…」再查一次。")
        if (selected == null && plan.tool == "ledger_insight" && args["kind"] in setOf("attribution", "frequency")) {
            return analyze(args.getValue("kind").toString(), args - "kind", previous, question)
        }
        val resolved = if (plan.tool == "ledger_compare" && previous != null && args.keys.none { it in periodKeys || it in baseKeys }) {
            args + localArguments(previous).filterKeys { it in baseKeys }
        } else args
        val result = execute(plan.tool, resolved, previous, selected)
        val answer = finish(result, plan.tool, question)
        answer.carry?.put("toolOptions", JSONObject(resolved.filterKeys { it in primaryOptions }))
        val total = answer.cards.singleOrNull()?.optJSONObject("totals")
        val showBalance = question.contains("结余") || previous?.optBoolean("showBalance") == true
        val finished = if (total != null && showBalance) {
            answer.carry?.put("showBalance", true)
            answer.copy(result = answer.result.copy(explanation = answer.result.explanation +
                "\n这段时间的账面结余是 ${net.ankio.ledger.core.Money.display(total.getLong("balance"))} 元。"))
        } else answer
        if (finished.choice == null) return finished
        return finished.copy(choice = finished.choice.put("tool", plan.tool).put("args", JSONObject(resolved))
            .put("scope", previous ?: JSONObject.NULL))
    }

    private suspend fun analyze(goal: String, raw: Map<String, Any?>, previous: JSONObject?, question: String): HarnessTurn {
        val args = prepare(raw) ?: return clarify("要分析哪个分类或商户？告诉小拾具体名称吧。")
        var steps = 0
        val result = AssistantLocalAnalysis(query).run(goal, args, previous) { tool, arguments, carry ->
            if (++steps > 6) JSONObject().put("status", "unavailable").put("message", "本轮分析步骤已用完")
            else execute(tool, localArguments(arguments), carry, internalStep = true)
        }
        if (result.optString("status") == "unavailable" && evidence.isNotEmpty()) return partial("还有部分分析没有完成。")
        return finish(result, goal, question)
    }

    private suspend fun prepare(raw: Map<String, Any?>): Map<String, Any?>? {
        val args = raw.toMutableMap()
        val subject = args.remove("_subject") as? String
        if (subject != null) {
            val (field, exact) = runInterruptible { query.localSubject(subject, args["direction"]?.toString().orEmpty()) } ?: return null
            args[field] = exact
        }
        val base = args.remove("_basePeriod") as? String
        if (base != null) {
            val (from, through) = query.localPeriod(base)
            args["baseFrom"] = from.toString()
            args["baseThrough"] = through.toString()
        }
        return args
    }

    private suspend fun execute(
        tool: String, args: Map<String, Any?>, previous: JSONObject?, selected: JSONObject? = null,
        internalStep: Boolean = false,
    ): JSONObject {
        // 重复请求键包含本地范围。真实参数仅交给注册表，不暴露给模型。
        val key = if (previous == null) args else args + ("_localScope" to previous.toString())
        val result = guard.execute(tool, key) {
            checkCurrent()
            val stage = when (tool) {
                "ledger_compare", "ledger_trend", "local_savings_snapshot" -> "comparing"
                "ledger_insight", "local_income_sources" -> "checking"
                else -> "querying"
            }
            tracker.start(stage)
            val value = registry.execute(tool, args, previous, selected, internalStep)
            checkCurrent()
            val card = value.optJSONObject("card")
            val status = value.optString("status")
            if (tool != "local_income_sources" && card != null && card.optString("kind") in visibleEvidence) evidence += card
            tracker.finish(stage, status == "ok" && card?.has("reason") != true)
            mapOf("status" to status, "result" to value)
        } as Map<*, *>
        return result["result"] as? JSONObject ?: JSONObject().put("status", "unavailable")
            .put("message", guard.stopReason ?: "本轮查询未完成")
    }

    private suspend fun chat(question: String): HarnessTurn {
        val available = model
        val response = if (available == null) AssistantResult("ok", AssistantConversation.localReply(question)) else {
            checkCurrent()
            val access = available.access
            tracker.start("composing")
            runtime.chat(access.baseUrl, access.apiKey, access.model, question, available.history, isCurrent)
        }
        val draft = HarnessTurn(response, source = if (available != null && response.status == "ok") "model" else "local")
        if ("外卖" !in question || !takeoutConcern.containsMatchIn(question)) return draft
        val offer = "要小拾对比本月和上月同期的外卖支出吗？"
        return draft.copy(result = response.copy(explanation = response.explanation + "\n" + offer),
            offer = LocalQuery("ledger_insight", mapOf("kind" to "attribution", "period" to "this_month", "baseline" to "previous_period", "keyword" to "外卖")),
            offerLabel = "对比外卖支出")
    }

    private suspend fun interpret(question: String): HarnessTurn {
        val available = model ?: return clarify("小拾还没确定要查什么。可以说「本月餐饮花了多少」或「上个月支出排行」。")
        tracker.start("composing")
        val proposal = assist { AssistantModelAssist(transport).interpret(available.access, replayQuestions(available.history, question)) }
        return when (proposal) {
            is ModelProposal.Query -> {
                // 模型提出的新范围先经确认，避免把没识别出的筛选条件静默丢掉。
                val action = LocalQuery(proposal.tool, proposal.args)
                val scope = describe(action)
                clarify("小拾理解的查询范围是 $scope。和你想的一样吗？")
                    .copy(offer = action, offerLabel = "按这个范围查询", source = "model")
            }
            is ModelProposal.Clarify -> clarify(AssistantNumbers.withoutUnverifiedClaims(proposal.message)
                .ifBlank { "想看哪段时间和哪类账单？" }).copy(source = "model")
            is ModelProposal.Chat -> reply(AssistantNumbers.withoutUnverifiedClaims(proposal.text)
                .ifBlank { AssistantConversation.localReply(question) }).copy(source = "model")
            null -> clarify("小拾暂时没弄清查询范围。可以告诉我日期、分类或希望比较的两期。")
        }
    }

    private suspend fun explain(local: HarnessTurn, question: String): HarnessTurn {
        if (local.result.status != "ok" || local.cards.isEmpty() || local.cards.none(::canExplain)) return local
        val available = model ?: return local
        if (!available.access.canSendSummary) return local
        tracker.start("composing")
        val text = assist { AssistantModelAssist(transport).explain(available.access, replayQuestions(available.history, question), local.cards.filter(::canExplain)) }
        return if (text.isNullOrBlank()) local.copy(source = "local_partial", result = local.result.copy(
            explanation = local.result.explanation + "\n模型暂时没能补充解读，上面是小拾已核对的本机结果。"))
        else local.copy(source = "model", result = local.result.copy(explanation = text))
    }

    private suspend fun <T> assist(call: suspend () -> T): T? {
        checkCurrent()
        return try {
            call().also { checkCurrent() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            checkCurrent()
            null
        }
    }

    private suspend fun external(question: String, previous: JSONObject?): HarnessTurn {
        val text = "小拾现在没法核实最新的外部价格或政策。你可以告诉我参考价格，我再和本机账单一起对照。"
        val intent = LocalLedgerIntent.parse(question.substringBefore('，').substringBefore(','), previous != null)
        if (intent !is LocalIntent.Query || intent.tool.isBlank() || intent.inherit) return reply(text)
        val local = resolve(LocalQuery(intent.tool, intent.arguments), question, null, null)
        return local.copy(result = local.result.copy(explanation = local.result.explanation + "\n" + text))
    }

    private fun finish(data: JSONObject, tool: String, question: String): HarnessTurn {
        val status = data.optString("status", "unavailable")
        val card = data.optJSONObject("card")
        if (status == "ok" && card != null) {
            val carry = card.optJSONObject("detail")?.optJSONObject("carry")?.put("primaryTool", tool)
            if (carry != null) when (card.optString("kind")) {
                "compare" -> carry.put("baseFrom", card.getString("baseFrom")).put("baseThrough", card.getString("baseThrough"))
                "report" -> carry.put("baseline", "recent_three_months")
            }
            if (card.optString("kind") == "list") {
                return reply("小拾帮你翻了翻账本，" + runtime.listAnswer(card, runtime.isContentQuestion(question))).copy(carry = carry)
            }
            card.put("localFallback", true)
            return HarnessTurn(AssistantResult("ok", AssistantNumbers.financialReply("", listOf(card))), listOf(card), carry)
        }
        val empty = data.optJSONObject("emptySummary")?.put("localFallback", true)
        val choice = if (status == "needs_clarification" && data.optJSONArray("candidates") != null) JSONObject()
            .put("field", data.optString("field")).put("term", data.optString("term"))
            .put("candidates", data.getJSONArray("candidates")) else null
        val message = data.optString("message").ifBlank { "暂时查不到这个范围，可以换个说法试试。" }
        return HarnessTurn(AssistantResult(status, "小拾核对了一下。$message"), listOfNotNull(empty), choice = choice)
    }

    private fun reply(text: String) = HarnessTurn(AssistantResult("ok", text))
    private fun clarify(text: String) = HarnessTurn(AssistantResult("needs_clarification", text))
    private fun partial(reason: String): HarnessTurn {
        val saved = evidence.distinct().take(2)
        val summary = if (saved.isEmpty()) "" else "\n" + AssistantNumbers.financialReply("", saved)
        return HarnessTurn(AssistantResult("unavailable", "小拾$reason$summary"), saved, source = "local_partial")
    }

    private fun checkCurrent() {
        if (!isCurrent()) throw CancellationException("任务已取消或账本已变化")
    }

    private fun canExplain(card: JSONObject) = card.optString("kind") in setOf("summary", "breakdown", "compare", "report", "trend") ||
        card.optString("kind") == "insight" && card.optString("insightKind") in setOf("attribution", "frequency")

    private fun describe(plan: LocalQuery): String {
        val operation = when (plan.tool) {
            "ledger_list" -> "查看明细"
            "ledger_summary" -> "汇总"
            "ledger_breakdown" -> "分组排行"
            "ledger_compare" -> "比较"
            "ledger_trend" -> "查看趋势"
            else -> "分析"
        }
        val labels = mapOf("period" to "周期", "from" to "起日", "through" to "止日", "days" to "最近天数", "months" to "最近月数",
            "direction" to "方向", "metric" to "指标", "category" to "分类", "merchant" to "商户", "keyword" to "关键词",
            "account" to "账户", "tags" to "标签", "exclude" to "排除", "amountMin" to "金额下限（分）", "amountMax" to "金额上限（分）",
            "baseFrom" to "基期起日", "baseThrough" to "基期止日", "baseline" to "比较方式", "kind" to "分析内容", "groupBy" to "分组",
            "limit" to "条数", "sort" to "排序", "reimbursement" to "报销", "reset" to "清空之前的条件")
        val names = mapOf("this_month" to "本月至今", "last_month" to "上月", "today" to "今天", "yesterday" to "昨天",
            "this_week" to "本周至今", "last_week" to "上周", "this_year" to "今年至今", "last_year" to "去年",
            "this_quarter" to "本季度至今", "last_quarter" to "上季度", "amount" to "金额", "count" to "笔数",
            "both" to "金额和笔数", "expense" to "支出", "income" to "收入", "merchant" to "商户", "category" to "分类",
            "latest" to "最近发生", "required" to "需报销", "notRequired" to "无需报销", "recent_three_months" to "前三个月同期",
            "previous_period" to "前一可比期间", "attribution" to "支出变化归因", "frequency" to "频次与客单价",
            "forecast" to "月底支出估算", "budget" to "月度预算", "duplicate" to "疑似重复", "recurring" to "疑似周期扣费", "anomaly" to "异常消费")
        val state = if (plan.args["state"] == "review") "待确认记录" else "已入账记录"
        val details = plan.args.filterKeys { it in labels }.entries.map { (key, value) ->
            "${labels.getValue(key)} ${(value as? String)?.let(names::get) ?: value}"
        }
        val defaultPeriod = if (plan.args.keys.none(periodKeys::contains)) {
            if (plan.args["kind"] == "recurring") listOf("最近 6 个自然月") else listOf("本月至今")
        } else emptyList()
        return (listOf("$operation$state") + defaultPeriod + details).joinToString("、")
    }

    private companion object {
        val takeoutConcern = Regex("压力|后悔|忍不住|总点|老点|常点")
        val writesLedger = Regex("(?:帮我|请|^)(?:把.{0,12})?(?:删掉|删除|清空|修改|记一笔|新增(?:账单|记录))")
        val outsideFacts = Regex("最新.*(?:政策|油价|利率|市价|套餐)|联网|网上查|现在的油价|查油价|实时(?:价格|汇率|行情)|油价上涨")
        val privateFollowUp = Regex("刚才|那笔|这项|那个|上一次|同一|继续|前面|上一个|同样")
        val explainSuffix = Regex("[，,。\\s]+(?:并且?|再)?(?:帮我)?(?:深入|详细)(?:解释|分析|解读)(?:一下)?[。！？!?\\s]*$")
        val deepExplanation = Regex("深入(?:分析|解读|解释)|详细(?:解释|分析|解读)|拟定.{0,8}计划|制定.{0,8}计划|详细建议")
        val visibleEvidence = setOf("summary", "breakdown", "trend", "compare", "report", "insight")
        val primaryOptions = setOf("sort", "limit", "metric", "groupBy")
        val periodKeys = setOf("from", "through", "days", "months", "period")
        val baseKeys = setOf("baseFrom", "baseThrough", "baseline")
        val existingInsights = setOf("attribution", "frequency", "budget", "forecast", "anomaly", "recurring", "duplicate")
        val compositeGoals = setOf("savings", "budget_outlook")
    }
}

internal fun localArguments(args: JSONObject): Map<String, Any?> = args.keys().asSequence().associateWith { key ->
    when (val value = args.get(key)) {
        is JSONArray -> (0 until value.length()).map(value::get)
        JSONObject.NULL -> null
        else -> value
    }
}
