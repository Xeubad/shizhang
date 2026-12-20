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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.ocr.AiTokenSample
import net.ankio.ledger.ocr.extractAiTokenUsage
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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
        /** 本轮最后一次查询的继承条件，由调用方随轮次保存。 */
        onCarry: (JSONObject) -> Unit = {},
        /** 条件有多个匹配时回传候选。 */
        onChoice: (JSONObject) -> Unit = {},
    ): AssistantResult {
        val toolsUsed = AtomicInteger(0)
        val cards = linkedMapOf<String, JSONObject>()
        val failures = mutableListOf<Pair<String, String>>()
        var localAnswer = ""
        // 内容类问题仍由本机回答；即使模型误用了统计工具，也不把统计当成商品或菜品明细。
        val suppressCards = isContentQuestion(question)
        val tools = AssistantTools.all(
            queryService, previous,
            onCard = { card -> if (!suppressCards) cards[card.getString("kind")] = card },
            onCarry = onCarry,
            selection = selection,
            onChoice = onChoice,
            onResult = { name, result ->
                val status = result.getString("status")
                if (status != "ok") {
                    val pair = status to result.optString("message")
                    if (failures.lastOrNull() != pair) failures += pair
                }
                else if (name == "ledger_list") localAnswer = listAnswer(result.getJSONObject("card"))
            },
        ).map { tool ->
            object : com.google.adk.kt.tools.FunctionTool(tool.name, tool.description) {
                override fun declaration() = tool.declaration()
                override suspend fun execute(ctx: com.google.adk.kt.tools.ToolContext, args: Map<String, Any?>): Any {
                    // 工具调用次数硬上限：超出后不再查账，直接回不可用。
                    if (toolsUsed.incrementAndGet() > MAX_TOOL_CALLS) {
                        return mapOf("status" to "unavailable")
                    }
                    return tool.execute(ctx, args)
                }
            }
        }
        val agent = LlmAgent.builder()
            .name(AGENT_NAME)
            .model(AssistantModel(transport, baseUrl, apiKey, model, tools.map { it.declaration() }, onUsage))
            .instruction(AssistantPrompt.INSTRUCTION)
            .tools(tools)
            .build()
        val runner = InMemoryRunner(agent, APP_NAME)
        try {
            val sessionId = UUID.randomUUID().toString()
            runner.sessionService.createSession(SessionKey(APP_NAME, USER_ID, sessionId))
            val prompt = replay(history, question)
            // 总预算覆盖所有模型请求与工具调用；取消时由调用方取消协程。
            val events = withTimeout(TIMEOUT_MS) {
                runner.runAsync(
                    APP_NAME, USER_ID, sessionId,
                    Content(role = "user", parts = listOf(Part(text = prompt))),
                    emptyMap(),
                    RunConfig(streamingMode = StreamingMode.SSE, maxLlmCalls = MAX_LLM_CALLS),
                ).toList()
            }
            val error = events.firstNotNullOfOrNull { it.errorMessage?.takeIf(String::isNotBlank) }
            // 澄清、查询失败和逐笔账单只认本地结果，不能由模型的成功文案覆盖。
            val failure = failures.firstOrNull { it.first == "needs_clarification" } ?: failures.firstOrNull()
            if (failure != null) return AssistantResult(status = failure.first, explanation = failure.second)
            if (localAnswer.isNotBlank()) return AssistantResult(status = "ok", explanation = localAnswer)
            if (toolsUsed.get() > MAX_TOOL_CALLS) {
                return AssistantResult(status = "failed", error = "查询步骤太多，换个更具体的问法试试")
            }
            if (error != null) {
                // 解释失败时保留已经查到的统计，用户仍可查看本地结果。
                cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
                val message = if (cards.isEmpty()) "解释没有返回，请重试" else "解释没有返回，可查看下方卡片或重试"
                return AssistantResult(status = "failed", error = message, detail = "EventError")
            }
            if (suppressCards && toolsUsed.get() > 0) {
                return AssistantResult(status = "ok", explanation = "请按商户或分类重新询问账单明细。")
            }
            // 只取最终模型回复。含工具调用的事件即使有文本，也是查询过程。
            val text = events.lastOrNull()?.content?.takeIf { content ->
                content.role == "model" && content.parts.none { it.functionCall != null || it.functionResponse != null }
            }?.parts?.mapNotNull { it.text }?.joinToString("").orEmpty().trim()
            val marker = text.lineSequence().lastOrNull()?.trim().orEmpty()
            val explanation = CARD_MARKER.replace(text, "").trim()
            if (explanation.isBlank()) {
                cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
                return AssistantResult(status = "failed", error = "模型没有给出文字回答，请重试")
            }
            val selected = CARD_MARKER.matchEntire(marker)?.groupValues?.get(1)
                ?.split(',')?.map(String::trim).orEmpty()
            val chosen = if ("none" !in selected) {
                selected.distinct().mapNotNull(cards::get).take(MAX_CARDS)
            } else {
                emptyList()
            }
            // 有统计卡片时始终挂载本地核对卡片作为数字权威来源，同时保留「小拾」的自然对话回复，不再替换为冰冷兜底文案。
            val toEmit = if (chosen.isNotEmpty()) chosen else cards.values.toList().takeLast(MAX_CARDS)
            if (toEmit.isNotEmpty() && selected.isEmpty()) {
                toEmit.forEach(onCard)
            } else {
                chosen.forEach(onCard)
            }
            return AssistantResult(status = "ok", explanation = explanation)
        } catch (error: Exception) {
            if (error !is CancellationException || error is TimeoutCancellationException) {
                cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
            }
            throw error
        } finally {
            runner.close()
        }
    }

    /** 明细文字由本机按账单生成；当账单数量较多时进行归纳，否则列举。 */
    private fun listAnswer(card: JSONObject): String {
        val rows = card.getJSONArray("rows")
        if (rows.length() == 0) return "没有找到相关账单。"

        // 归纳逻辑：当账单笔数较多时，按金额分组统计
        if (rows.length() > 5) {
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
                append("共查到 ${rows.length()} 笔账单，合计 ${centsToText(totalAmount)} 元。")
                if (sortedMerchants.isEmpty()) return@buildString
                append("\n主要花在：")
                append(sortedMerchants.joinToString("、") { "${it.key}(${centsToText(it.value)}元)" })
                append("。")
                // 明细不出卡片，别让用户往下找；商户多时点明总数。
                if (merchantMap.size > sortedMerchants.size) append("涉及 ${merchantMap.size} 个商户。")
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

    /**
     * 自动压缩上下文：
     * - 最近 RECENT_FULL_TURNS 轮保留完整问句与状态；
     * - 更早的轮次（最多 MAX_HISTORY_TURNS 轮）折叠为紧凑摘要；
     * - 超出 MAX_REPLAY_CHARS 字符预算时从最早条目开始裁剪。
     */
    private fun replay(history: List<Pair<String, String>>, question: String): String {
        if (history.isEmpty()) return question
        val bounded = history.takeLast(MAX_HISTORY_TURNS)
        val splitIndex = (bounded.size - RECENT_FULL_TURNS).coerceAtLeast(0)
        val older = bounded.subList(0, splitIndex)
        val recent = bounded.subList(splitIndex, bounded.size)

        val olderLines = older.map { (q, status) ->
            val compactQ = q.replace(Regex("\\s+"), " ").trim().let {
                if (it.length > 48) it.take(48) + "…" else it
            }
            "• $compactQ → $status"
        }.toMutableList()

        fun render(): String = buildString {
            if (olderLines.isNotEmpty()) {
                appendLine("更早对话摘要（已自动压缩）：")
                for (line in olderLines) appendLine(line)
                appendLine()
            }
            if (recent.isNotEmpty()) {
                appendLine("最近对话（供理解追问）：")
                for ((q, status) in recent) appendLine("- 用户：$q（结果：$status）")
                appendLine()
            }
            append("本轮问题：$question")
        }

        var result = render()
        while (result.length > MAX_REPLAY_CHARS && olderLines.isNotEmpty()) {
            olderLines.removeAt(0)
            result = render()
        }
        return if (result.length > MAX_REPLAY_CHARS) {
            result.takeLast(MAX_REPLAY_CHARS)
        } else {
            result
        }
    }

    private companion object {
        const val APP_NAME = "huayoupu_ledger"
        const val AGENT_NAME = "ledger_assistant"
        const val USER_ID = "local"
        // 本地结果不回传，轮次上限只用于防止模型重复查询。
        const val TIMEOUT_MS = 90_000L
        const val MAX_LLM_CALLS = 20
        const val MAX_TOOL_CALLS = 20
        const val MAX_CARDS = 2
        const val RECENT_FULL_TURNS = 6
        const val MAX_REPLAY_CHARS = 6_000
        val CARD_MARKER = Regex("\\[\\[cards:([^\\]\\r\\n]*)]]")
    }
}

internal const val MAX_HISTORY_TURNS = 16
