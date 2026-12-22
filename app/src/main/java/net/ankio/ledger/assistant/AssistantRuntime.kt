package net.ankio.ledger.assistant

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.ocr.AiTokenSample
import net.ankio.ledger.ocr.extractAiTokenUsage
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/** 两期取并集，保留新增或本期已无消费的来源。金额相同时沿用查询顺序。 */
internal fun largestExpenseChange(
    kind: String,
    current: Map<String, JSONObject>,
    previous: Map<String, JSONObject>,
): String? {
    var selected: String? = null
    var largest = 0L
    for (name in current.keys + previous.keys) {
        if (name.isBlank() || name.length > 1024) continue
        if (kind == "merchant" && !isTrustedMerchant(name)) continue
        val now = current[name]?.getLong("amount") ?: 0L
        val prior = previous[name]?.getLong("amount") ?: 0L
        val difference = abs(now - prior)
        if (difference > largest) {
            largest = difference
            selected = name
        }
    }
    return selected
}

/** 一轮运行的结果；卡片已在运行过程中通过回调交给本地页面。 */
data class AssistantResult(
    val status: String,
    val explanation: String = "",
    val error: String = "",
    /** 诊断码：异常简单类名，仅失败时展示，方便远程定位问题。 */
    val detail: String = "",
)

/**
 * 一轮对话的编排：构造 Agent、限定预算、收集本地卡片、把纯文本解释回传。
 * 每轮使用独立 ADK 会话，历史只以“用户问题 + 受控状态”的摘要重新注入。
 */
class AssistantRuntime(
    private val queryService: AssistantQueryService,
    private val transport: AssistantTransport,
    private val onUsage: ((model: String, usage: AiTokenSample) -> Unit)? = null,
) {
    /** 预算使用完整所选月，变化只看统计页实际参与比较的两段。 */
    fun localSuggestions(input: JSONObject, budgetCents: Long): JSONObject {
        require(input.getString("metric") == "expense")
        val reimbursement = input.getString("reimbursement")
        fun checked(key: String) = queryService.checkedExpenses(input.getJSONObject(key), reimbursement)
        val range = checked("range")
        val current = checked("current")
        val previous = checked("previous")
        require(current.from == range.from && current.through <= range.through && previous.through < current.from)
        val result = JSONObject()
        if (input.getString("period") == "month" && budgetCents in 1..Money.MAX_CENTS && queryService.isBudgetMonth(range)) {
            result.put("budgetCents", budgetCents)
        }
        for (kind in listOf("merchant", "category")) {
            val now = queryService.expenseGroups(current, kind)
            val prior = queryService.expenseGroups(previous, kind)
            val name = largestExpenseChange(kind, now, prior) ?: continue
            val merchant = name.takeIf { kind == "merchant" }
            fun side(filter: AssistantQueryService.Filters, row: JSONObject?) = JSONObject()
                .put("amount", row?.getLong("amount") ?: 0L).put("count", row?.getInt("count") ?: 0)
                .put("detail", queryService.expenseDetail(filter, merchant))
            result.put(kind, JSONObject().put("name", name)
                .put("current", side(current, now[name])).put("previous", side(previous, prior[name])))
        }
        return result
    }

    /** 单次非流式请求，无历史、工具和自动重试。页面用预览时的本地副本校验各字段。 */
    suspend fun analyze(baseUrl: String, apiKey: String, model: String, input: JSONObject): JSONObject =
        withTimeout(TIMEOUT_MS) {
            val body = AssistantOutbound.analysisBody(model, input)
            val response = transport.complete(baseUrl.trimEnd('/') + "/chat/completions", apiKey, body)
            onUsage?.let { cb ->
                val textLen = response.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content")?.length ?: 0
                extractAiTokenUsage(response, body.toString().length, textLen)?.let { cb(model, it) }
            }
            require(!response.has("error"))
            val message = response.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val text = message.getString("content")
            require(text.length <= 1024)
            JSONObject(text)
        }

    suspend fun run(
        baseUrl: String,
        apiKey: String,
        model: String,
        question: String,
        history: List<Pair<String, String>> = emptyList(),
        previous: JSONObject? = null,
        /** 用户在澄清卡上点选的候选条件。 */
        selection: JSONObject? = null,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit = {},
        onChoice: (JSONObject) -> Unit = {},
        onProgress: (AssistantProgress) -> Unit = {},
        isCurrent: () -> Boolean = { true },
    ): AssistantResult {
        val guard = AssistantRunGuard()
        val progress = AssistantProgressTracker(onProgress)
        val cards = mutableListOf<JSONObject>()
        var insufficient = false
        var lastFailure: AssistantResult? = null
        var missingComparison = false
        var emptySummary: JSONObject? = null
        var localList: String? = null
        var listCarry: JSONObject? = null
        val contentOnly = isContentQuestion(question)
        fun checkCurrent() {
            if (!isCurrent()) throw CancellationException("查询范围或授权已变化")
        }
        fun emitCards(selected: List<JSONObject>) {
            selected.forEach(onCard)
            selected.firstOrNull()?.optJSONObject("detail")?.optJSONObject("carry")?.let(onCarry)
        }
        val tools = AssistantTools.all(
            queryService, previous,
            onCard = { card ->
                val kind = card.getString("kind")
                if (kind == "insight" || !contentOnly) {
                    cards += card
                }
            },
            selection = selection,
            onChoice = onChoice,
            onResult = { name, result ->
                val status = result.getString("status")
                insufficient = result.optJSONObject("card")?.has("reason") == true
                if (status != "ok") {
                    emptySummary = result.optJSONObject("emptySummary")
                    if (name == "ledger_compare" && status == "no_match") missingComparison = true
                    lastFailure = AssistantResult(status, explanation = result.optString("message"))
                } else if (name == "ledger_list") {
                    val card = result.getJSONObject("card")
                    localList = listAnswer(card, contentOnly)
                    listCarry = card.optJSONObject("detail")?.optJSONObject("carry")
                }
            },
        ).map { tool ->
            object : com.google.adk.kt.tools.FunctionTool(tool.name, tool.description) {
                override fun declaration() = tool.declaration()
                override suspend fun execute(ctx: com.google.adk.kt.tools.ToolContext, args: Map<String, Any?>): Any =
                    guard.execute(tool.name, args) {
                        checkCurrent()
                        val stage = when (tool.name) {
                            "ledger_compare", "ledger_trend" -> "comparing"
                            "ledger_insight" -> if (args["kind"] in setOf("attribution", "frequency")) "comparing" else "checking"
                            else -> "querying"
                        }
                        progress.start(stage)
                        val payload = tool.execute(ctx, args)
                        checkCurrent()
                        progress.finish(stage, !insufficient && (payload as? Map<*, *>)?.get("status") == "ok")
                        payload
                    }
            }
        }
        val modelAdapter = AssistantModel(transport, baseUrl, apiKey, model, tools.map { it.declaration() },
            beforeRequest = {
                checkCurrent()
                if (!guard.beforeModelRequest()) throw AssistantRunStopped()
            }, onUsage = onUsage)
        val agent = LlmAgent.builder().name(AGENT_NAME).model(modelAdapter)
            .instruction(AssistantPrompt.INSTRUCTION).tools(tools).build()
        val runner = InMemoryRunner(agent, APP_NAME)
        fun interrupted(message: String, code: String): AssistantResult {
            if (lastFailure?.status == "needs_clarification") return requireNotNull(lastFailure)
            emitCards(cards.take(MAX_CARDS))
            return AssistantResult("failed", error = message + if (cards.isEmpty()) "" else "，可查看已核实的本地结果", detail = code)
        }
        try {
            val sessionId = UUID.randomUUID().toString()
            runner.sessionService.createSession(SessionKey(APP_NAME, USER_ID, sessionId))
            val prompt = replayQuestions(history, question)
            val events = withTimeout(TIMEOUT_MS) {
                runner.runAsync(APP_NAME, USER_ID, sessionId,
                    Content(role = "user", parts = listOf(Part(text = prompt))), emptyMap(),
                    RunConfig(streamingMode = StreamingMode.SSE, maxLlmCalls = MAX_LLM_CALLS),
                ).toList()
            }
            currentCoroutineContext().ensureActive()
            checkCurrent()
            guard.stopReason?.let { return interrupted(it, "RunLimit") }
            if (events.any { !it.errorMessage.isNullOrBlank() }) return interrupted("解释没有返回，请重试", "EventError")
            if (WRITE_REQUEST.containsMatchIn(question)) {
                return AssistantResult("ok", "小拾只能查账，不能新增、修改或删除账单。" + localList.orEmpty())
            }
            if (cards.isEmpty() && localList == null) lastFailure?.let {
                if (!contentOnly) emptySummary?.let { card -> onCard(card.put("localFallback", true)) }
                return it
            }
            val insights = cards.filter { it.optString("kind") == "insight" }.take(MAX_CARDS)
            if (insights.isNotEmpty()) {
                emitCards(insights)
                return AssistantResult("ok", insights.joinToString("\n") { it.getString("explanation") })
            }
            if (localList != null && (contentOnly || cards.isEmpty())) {
                listCarry?.let(onCarry)
                return AssistantResult("ok", requireNotNull(localList))
            }
            if (contentOnly && cards.isEmpty() && guard.hasResults) {
                return AssistantResult("ok", "请按商户或分类重新询问账单明细。")
            }
            val text = events.lastOrNull()?.content?.takeIf { content ->
                content.role == "model" && content.parts.none { it.functionCall != null || it.functionResponse != null }
            }?.parts?.mapNotNull { it.text }?.joinToString("").orEmpty().trim()
            val explanation = CARD_MARKER.replace(text, "").trim()
            if (explanation.isBlank()) return interrupted("模型没有给出文字回答，请重试", "EmptyAnswer")
            val requested = CARD_MARKER.matchEntire(text.lineSequence().last().trim())?.groupValues?.get(1)
                ?.split(',')?.map(String::trim)?.distinct().orEmpty()
            val chosen = requested.flatMap { kind -> cards.filter { it.optString("kind") == kind } }
                .ifEmpty { cards }.take(MAX_CARDS)
            if (chosen.isEmpty() && AssistantNumbers.containsNumber(explanation.replace("小拾", "")) &&
                (LEDGER_TERMS.containsMatchIn(question) || LEDGER_TERMS.containsMatchIn(explanation))) {
                return AssistantResult("unavailable", AssistantNumbers.localAnswer(emptyList()))
            }
            val badSelection = requested.any { kind -> cards.none { it.optString("kind") == kind } }
            if (chosen.isNotEmpty() && (missingComparison || badSelection || AssistantNumbers.needsLocalAnswer(explanation))) {
                chosen.forEach { it.put("localFallback", true) }
                emitCards(chosen)
                val noBase = missingComparison && chosen.singleOrNull()?.optString("kind") == "summary"
                val answer = AssistantNumbers.localAnswer(chosen, compact = noBase)
                return AssistantResult("ok", if (noBase) "$answer 基期没有匹配记录，无法比较。" else answer)
            }
            emitCards(chosen)
            return AssistantResult("ok", explanation)
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            guard.stopReason?.let { return interrupted(it, "RunLimit") }
            cards.take(MAX_CARDS).forEach(onCard)
            throw error
        } finally {
            runner.close()
        }
    }

    /** 明细文字由本机按账单生成；当账单数量较多时进行归纳，否则列举。 */
    private fun listAnswer(card: JSONObject, contentOnly: Boolean): String {
        val rows = card.getJSONArray("rows")
        if (rows.length() == 0) return "没有找到相关账单。"

        val size = rows.length()
        val prefix = when {
            !card.optBoolean("hasMore") -> "共查到 $size 笔账单"
            card.optString("sort") == "amount" -> "仅列出金额最高的 $size 笔账单"
            else -> "仅列出最近 $size 笔账单"
        }
        val items = (0 until size).map(rows::getJSONObject)
        val review = card.getJSONObject("detail").optString("state") == "review"
        if (!contentOnly || size == 1 || review || items.any { it.optString("direction") != "EXPENSE" }) {
            val lines = items.joinToString("\n") { row ->
                val merchant = row.optString("merchant").trim().takeIf(::isTrustedMerchant) ?: "未记录具体商户"
                val type = when {
                    review -> "待确认"
                    row.optString("direction") == "INCOME" -> "收入"
                    else -> "支出"
                }
                val amount = if (review && row.optLong("amount") == 0L) "金额待核实" else "${centsToText(row.getLong("amount"))} 元"
                "$merchant · $type $amount"
            }
            return "$prefix。\n$lines" + if (contentOnly) "\n账单未记录具体商品或菜品。" else ""
        }
        if (size > 5) {
            val merchantMap = mutableMapOf<String, Long>()
            var totalAmount = 0L
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val merchant = row.optString("merchant").trim()
                val amount = row.optLong("amount", 0L)
                totalAmount += amount
                if (isTrustedMerchant(merchant)) merchantMap[merchant] = merchantMap.getOrDefault(merchant, 0L) + amount
            }

            val sortedMerchants = merchantMap.entries
                .sortedByDescending { it.value }
                .take(3)

            return buildString {
                append("$prefix，合计 ${centsToText(totalAmount)} 元。")
                if (sortedMerchants.isEmpty()) {
                    append("未记录具体商户或菜品。")
                    return@buildString
                }
                append("\n主要花在：")
                append(sortedMerchants.joinToString("、") { "${it.key}(${centsToText(it.value)}元)" })
                append("。")
                // 明细不出卡片，别让用户往下找；商户多时点明总数。
                if (merchantMap.size > sortedMerchants.size) append("涉及 ${merchantMap.size} 个商户。")
                append("账单未记录具体商品或菜品。")
            }
        }

        // 少量账单：维持原有列举逻辑
        val seen = linkedSetOf<String>()
        var unknown = false
        for (i in 0 until rows.length()) {
            val merchant = rows.getJSONObject(i).optString("merchant").trim()
            if (isTrustedMerchant(merchant)) seen += merchant else unknown = true
        }
        return buildList {
            add("$prefix。")
            if (seen.isNotEmpty()) add("查到的商户：${seen.joinToString("、")}。")
            if (unknown) add("部分账单未记录具体商户。")
            add("账单未记录具体商品或菜品。")
        }.joinToString("\n")
    }

    /** 分转元，仅用于明细归纳回显。 */
    private fun centsToText(cents: Long): String = "%d.%02d".format(cents / 100, cents % 100)

    /**
     * 内容类问法：问「吃了什么、是不是吃了火锅」而不是金额、笔数、排行或对比。
     * 只要出现吃买喝类动词且没有统计口径词就判为内容类，避免把「吃饭花了多少」误判。
     */
    private fun isContentQuestion(question: String): Boolean {
        val contentVerb = listOf("吃", "买", "喝", "逛", "玩").any { question.contains(it) }
        val asksAmount = listOf("多少", "几笔", "几项", "几次", "排行", "最多", "占比", "对比", "比上", "合计", "总额", "花多", "花了", "支出", "开销", "贵了")
            .any { question.contains(it) }
        return contentVerb && !asksAmount
    }

    private companion object {
        const val APP_NAME = "huayoupu_ledger"
        const val AGENT_NAME = "ledger_assistant"
        const val USER_ID = "local"
        const val TIMEOUT_MS = 90_000L
        const val MAX_LLM_CALLS = 20
        const val MAX_CARDS = 2
        val WRITE_REQUEST = Regex("(?:删掉|删除|修改|改成|记一笔|清空|新增(?:一笔|账单|记录))")
        val LEDGER_TERMS = Regex("金额|元|笔|账单|支出|收入|结余|预算|花了|多少钱|消费|余额|开销|还剩|[¥￥%]")
        val CARD_MARKER = Regex("\\[\\[cards:([^\\]\\r\\n]*)]]")
    }
}
