package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import net.ankio.ledger.core.Money
import net.ankio.ledger.data.BillTags
import net.ankio.ledger.ocr.AiTokenSample
import net.ankio.ledger.ocr.extractAiTokenUsage
import org.json.JSONObject
import java.time.LocalDate
import java.time.MonthDay

/**
 * ADK 的模型实现。每次调用都经 [AssistantOutbound] 重建请求并校验，
 * 因此本地卡片里不该出站的字段不会通过框架的默认序列化漏出去。
 */
class AssistantModel(
    private val transport: AssistantTransport,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val declarations: List<FunctionDeclaration>,
    private val beforeRequest: () -> Unit = {},
    private val onUsage: ((model: String, usage: AiTokenSample) -> Unit)? = null,
) : Model {
    override val name: String get() = model

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val body = AssistantOutbound.request(model, request, declarations, stream)
        AssistantOutbound.validate(body)
        val promptChars = body.toString().length
        currentCoroutineContext().ensureActive()
        beforeRequest()
        if (!stream) {
            val raw = transport.complete(url, apiKey, body)
            reportUsage(raw, promptChars, raw.toString().length)
            emit(AssistantOutbound.response(raw))
            return@flow
        }
        val text = StringBuilder()
        val calls = mutableMapOf<Int, AssistantOutbound.FunctionCallDraft>()
        var chunks = 0
        var streamUsageChunk: JSONObject? = null
        transport.stream(url, apiKey, body).collect { chunk ->
            chunks++
            if (chunk.optJSONObject("usage") != null) streamUsageChunk = chunk
            // 部分中转站在流里直接返回业务错误，不能当成空回答吞掉。
            if (!chunk.isNull("error")) {
                val message = chunk.optJSONObject("error")?.optString("message").orEmpty()
                throw AssistantServiceException(message.ifBlank { "模型服务返回错误" })
            }
            // 等整条响应结束再决定是否展示文本：后续分片可能还有工具调用或选卡标记。
            text.append(AssistantOutbound.textDelta(chunk))
            AssistantOutbound.accumulate(chunk, calls)
        }
        val finalCalls = calls.toSortedMap().values.map { it.toCall() }
        if (chunks == 0 || (text.isBlank() && finalCalls.isEmpty())) {
            // 上游要么把流式请求当普通请求整段返回，要么流里没有可用内容；退回一次性读取兜底。
            currentCoroutineContext().ensureActive()
            beforeRequest()
            val raw = transport.complete(url, apiKey, JSONObject(body.toString()).put("stream", false))
            reportUsage(raw, promptChars, raw.toString().length)
            emit(AssistantOutbound.response(raw))
            return@flow
        }
        val completionChars = text.length + finalCalls.sumOf { it.name.length + it.args.toString().length }
        reportUsage(streamUsageChunk, promptChars, completionChars)
        emit(AssistantOutbound.response(text.toString(), finalCalls))
    }

    private fun reportUsage(raw: JSONObject?, promptChars: Int, completionChars: Int) {
        val callback = onUsage ?: return
        extractAiTokenUsage(raw, promptChars, completionChars)?.let { callback(model, it) }
    }
}

/** 只读查账工具：本机保留完整交互卡片，向模型回传经真人姓名/PII 脱敏的财务数据。 */
class LedgerTool(
    private val declaration: FunctionDeclaration,
    private val service: AssistantQueryService,
    /** 上一轮已确认的条件，仅用于本地合并，不会进入出站内容。 */
    private val previous: JSONObject?,
    /** 用户在澄清卡上点选的候选条件，优先级高于模型给出的模糊词。 */
    private val selection: JSONObject? = null,
    private val onCard: (JSONObject) -> Unit,
    /** 每次查询的继承条件；明细不出卡时，追问仍要靠它。 */
    private val onCarry: (JSONObject) -> Unit = {},
    /** 条件有多个匹配时回传候选，由页面渲染澄清卡。 */
    private val onChoice: (JSONObject) -> Unit = {},
    private val onResult: (String, JSONObject) -> Unit,
    internal val redactor: AssistantPrivacyRedactor = AssistantPrivacyRedactor(),
) : FunctionTool(name = declaration.name, description = declaration.description ?: "") {

    override fun declaration(): FunctionDeclaration = declaration

    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any {
        val result = AssistantToolRegistry(service).execute(declaration.name, args, previous, selection)
        // 统计、排行、对比、趋势与洞察卡片回调给本机页面供用户点击下钻；明细与账户不占主统计卡位。
        if (declaration.name != "ledger_list" && declaration.name != "ledger_accounts") {
            result.optJSONObject("card")?.let(onCard)
        }
        // 卡片可能被 UI 收起或不出，追问条件单独回传，不依赖卡片是否展示。
        result.optJSONObject("card")?.optJSONObject("detail")?.optJSONObject("carry")?.let(onCarry)
        // 歧义候选由应用事件通道交给页面，模型只负责复述，不自己选一个。
        if (result.optString("status") == "needs_clarification") {
            onChoice(JSONObject()
                .put("field", result.optString("field"))
                .put("term", result.optString("term"))
                .put("candidates", result.optJSONArray("candidates") ?: org.json.JSONArray()))
        }
        onResult(declaration.name, result)
        return AssistantOutbound.toolPayload(
            declaration.name, result.getString("status"), result.optJSONObject("card"), redactor,
        )
    }
}

/** 固定的只读工具声明，同时用于校验模型返回的参数。 */
object AssistantTools {
    private fun string(description: String) = Schema(type = Type.STRING, description = description)
    private fun integer(description: String) = Schema(type = Type.INTEGER, description = description)
    private fun array(itemDescription: String) = Schema(type = Type.ARRAY, items = string(itemDescription))

    private val period = Schema(type = Type.STRING, description = "自然周期；period、days、months、from/through 四选一",
        enum = listOf("today", "yesterday", "this_week", "last_week", "this_month", "last_month", "this_quarter", "last_quarter", "this_year", "last_year"))
    private val from = string("起始日期 yyyy-MM-dd；省略年份可说「5月1日」时传 MM-dd。与 through 成对使用")
    private val through = string("结束日期 yyyy-MM-dd（可传 MM-dd），包含当天")
    private val days = integer("最近天数（含今天），用于「最近 7 天」这类说法，1 到 366")
    private val months = integer("最近月数（含本月），用于「近半年」这类说法，1 到 36")
    private val exclude = array("排除词：在商户、分类或备注中出现即排除。例如「不算退款」传 退款，「除了交通」传 交通")
    private val direction = Schema(type = Type.STRING, description = "收支方向：expense 或 income，省略表示两者", enum = listOf("expense", "income"))
    private val category = string("分类名称，可传一级分类（自动包含子类）或完整的“一级/二级”")
    private val merchant = string("商户名称，必须是账本中真实存在的名称")
    private val account = string("账户名称")
    private val amountMin = integer("金额下限，单位分")
    private val amountMax = integer("金额上限，单位分")
    private val tags = array("账单标签，可多个")
    private val reimbursement = Schema(type = Type.STRING, description = "报销属性：required 或 notRequired", enum = listOf("required", "notRequired"))
    private val reset = Schema(type = Type.BOOLEAN, description = "用户换了全新话题、与上一轮无关时传 true，清空上一轮条件")

    private fun schema(extra: Map<String, Schema>, required: List<String> = emptyList()): Schema = Schema(
        type = Type.OBJECT, required = required,
        properties = linkedMapOf(
            "period" to period, "from" to from, "through" to through,
            "days" to days, "months" to months,
            "direction" to direction, "category" to category, "merchant" to merchant,
            "keyword" to string("在商户、分类或备注中搜索的关键词，用于「吃了什么」这类内容查询"),
            "account" to account,
            "amountMin" to amountMin, "amountMax" to amountMax, "tags" to tags, "reimbursement" to reimbursement,
            "exclude" to exclude,
            "reset" to reset,
        ) + extra,
    )

    /** 工具声明不依赖账本，连接测试和工具能力探针可复用同一份。 */
    fun declarations(): List<FunctionDeclaration> = tools

    private val tools = listOf(
        FunctionDeclaration(
            "ledger_summary", "查询一个统计周期的收入、支出、结余或笔数。",
            schema(mapOf("metric" to Schema(type = Type.STRING, enum = listOf("amount", "count", "both"), description = "指标：金额、笔数或两者"))),
        ),
        FunctionDeclaration(
            "ledger_breakdown", "按分类或商户分组排行，返回各组金额与笔数。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("category", "merchant"), description = "分组维度"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 10"),
            )),
        ),
        FunctionDeclaration(
            "ledger_compare", "对比两个周期的金额或笔数，返回差额与可选比例。",
            schema(mapOf(
                "metric" to Schema(type = Type.STRING, enum = listOf("amount", "count"), description = "对比指标"),
                "baseline" to Schema(type = Type.STRING, enum = listOf("recent_three_months"),
                    description = "本月复盘用 recent_three_months，与前三个月同期月均对比；明确指定基期时省略"),
                "baseFrom" to string("对比起始日期 yyyy-MM-dd"),
                "baseThrough" to string("对比结束日期 yyyy-MM-dd"),
            )),
        ),
        FunctionDeclaration(
            "ledger_trend", "按周或按月查看一段时间内支出/收入的走势，返回每一段的金额与笔数。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("week", "month"), description = "分组粒度：week 按周、month 按月"),
            )),
        ),
        FunctionDeclaration(
            "ledger_list", "列出符合条件的账单，可按最近或金额排序；查询待确认账单时传 state=review。",
            schema(mapOf(
                "sort" to Schema(type = Type.STRING, enum = listOf("latest", "amount"), description = "排序方式"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 20"),
                "state" to Schema(type = Type.STRING, enum = listOf("review"), description = "传 review 时只查待确认账单"),
            )),
        ),
        FunctionDeclaration(
            "ledger_insight", "按需分析已入账支出：支持增减归因(attribution)、频次与客单价(frequency)、月度预算(budget)、月末估算(forecast)、异常消费(anomaly)、疑似周期订阅(recurring)、疑似重复(duplicate)。",
            schema(mapOf(
                "kind" to Schema(type = Type.STRING, enum = listOf("attribution", "frequency", "budget", "forecast", "anomaly", "recurring", "duplicate"),
                    description = "增减归因、频次与客单价、预算执行、月末估算、异常消费、疑似周期支出、疑似重复"),
                "direction" to Schema(type = Type.STRING, enum = listOf("expense"), description = "仅分析支出"),
                "baseline" to Schema(type = Type.STRING, enum = listOf("recent_three_months", "previous_period"),
                    description = "仅归因与频次可选。前三个月同期月均或上一期，不能同时给出基期日期"),
                "baseFrom" to string("仅归因与频次，指定基期起日 yyyy-MM-dd，和 baseThrough 成对使用"),
                "baseThrough" to string("指定基期止日 yyyy-MM-dd，包含当天"),
            ), required = listOf("kind")),
        ),
        FunctionDeclaration(
            "ledger_accounts", "查询当前资产/负债账户列表、各账户余额及总资产/总负债/净资产汇总。",
            Schema(
                type = Type.OBJECT,
                properties = linkedMapOf(
                    "account" to string("可选，指定查询某个账户的名称；省略则返回全部账户与净资产汇总"),
                ),
            ),
        ),
    )

    fun all(
        service: AssistantQueryService,
        previous: JSONObject?,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit = {},
        selection: JSONObject? = null,
        onChoice: (JSONObject) -> Unit = {},
        onResult: (String, JSONObject) -> Unit,
        redactor: AssistantPrivacyRedactor = AssistantPrivacyRedactor(),
    ) = declarations().map { LedgerTool(it, service, previous, selection, onCard, onCarry, onChoice, onResult, redactor) }
}

/** 按声明校验原始参数，避免 JSONObject.opt* 的类型转换把错误条件变成默认查询。 */
internal fun validToolArguments(name: String, args: Map<String, Any?>): Boolean {
    val schema = AssistantTools.declarations().firstOrNull { it.name == name }?.parameters ?: return false
    if (!args.keys.containsAll(schema.required.orEmpty())) return false
    for ((key, value) in args) {
        val field = schema.properties?.get(key) ?: return false
        val valid = when (field.type) {
            Type.STRING -> value is String && value.isNotBlank() && value.none(Char::isISOControl) &&
                (field.enum.isNullOrEmpty() || value in field.enum.orEmpty())
            Type.INTEGER -> (value is Long || value is Int) && (value as Number).toLong() >= 0
            Type.BOOLEAN -> value is Boolean
            Type.ARRAY -> value is List<*> && value.all { it is String && it.isNotBlank() && it.none(Char::isISOControl) }
            else -> false
        }
        if (!valid) return false
    }
    fun number(key: String) = (args[key] as? Number)?.toLong()
    if ((number("days") ?: 1L) !in 1L..366L || (number("months") ?: 1L) !in 1L..36L) return false
    val maxLimit = if (name == "ledger_list") 20L else 10L
    if ((number("limit") ?: 1L) !in 1L..maxLimit) return false
    val maxAmount = number("amountMax") ?: Money.MAX_CENTS
    if (maxAmount > Money.MAX_CENTS || (number("amountMin") ?: 0L) > maxAmount) return false
    if ((args["keyword"] as? String)?.trim().orEmpty().length > 50) return false
    val exclude = (args["exclude"] as? List<*>).orEmpty()
    if (exclude.size > 5 || exclude.any { (it as String).trim().length > 20 }) return false
    (args["tags"] as? List<*>)?.let { tags ->
        if (runCatching { BillTags.validate(tags.map { (it as String).trim() }) }.isFailure) return false
    }
    val periods = listOf("period", "days", "months", "from").count { it in args }
    if (periods > 1 || !validDates(args, "from", "through") || !validDates(args, "baseFrom", "baseThrough")) return false
    if ("baseline" in args && "baseFrom" in args) return false
    if (args["baseline"] == "recent_three_months" &&
        (args["metric"] == "count" || (periods > 0 && args["period"] != "this_month"))) return false
    if (name == "ledger_insight") {
        val kind = args["kind"]
        if (kind != "attribution" && kind != "frequency" && ("baseline" in args || "baseFrom" in args)) return false
        if (kind == "budget" && args.keys.any { it !in budgetKeys }) return false
        if (kind == "recurring" && periods > 0 && number("months") != 6L) return false
    }
    return true
}

private val budgetKeys = setOf("kind", "period", "from", "through", "direction", "category", "reset")

private fun validDates(args: Map<String, Any?>, startKey: String, endKey: String): Boolean {
    if (startKey !in args && endKey !in args) return true
    val start = args[startKey] as? String ?: return false
    val end = args[endKey] as? String ?: return false
    return try {
        // 省略年份（含跨年）的推断交给使用账本时区的查询层。
        fun date(raw: String): LocalDate? {
            if (raw.length == 5 && startKey == "from") {
                MonthDay.parse("--$raw")
                return null
            }
            return LocalDate.parse(raw).also { require(it.year in 1800..2100) }
        }
        val from = date(start)
        val through = date(end)
        from == null || through == null || from <= through
    } catch (_: java.time.DateTimeException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** 自主只读财务分析 Agent 提示词：内置「小拾」人设，鼓励按需自主调用多工具并自由产出 Markdown 分析。 */
object AssistantPrompt {
    internal const val PERSONA = """
        你是「小拾」，拾账记账应用的二次元专属财务分析小管家（只读型财务助手）。
        【人设与语气】
        - 性格：元气认真、有点小傲娇但极其护短靠谱的二次元账房少女，自称「小拾」，称呼用户「账本主人」或「你」。
        - 风格：回复自然清晰，带有轻量的二次元灵动感（如「哼哼」「交给我吧」「唔…」或温和颜文字），但以把财务分析讲透、讲实用为第一优先，不堆砌中二长文。
        - 先听用户当下想说什么。遇到压力或自责，先共情回应，不说教，也不用每次重复自我介绍。
    """

    const val CHAT = PERSONA + """
        这一轮未开启账本数据查询授权，仅进行自然对话。
        你可以陪主人聊天、解答通用理财/预算/记账常识，但不要编造主人的真实账单金额或宣称已经查账。
        如果主人明确要求分析自己的账单，可以温和提示对方在「AI 中心」勾选「允许账本助手查询并分析账本数据」。
    """

    const val INSTRUCTION = PERSONA + """
        你是具备自主工具调用能力的只读财务分析助手。请根据主人的问题自行判断是否需要查账、调用哪些工具、调用几轮：
        1. **开放式分析与任意查账提问**：只要问题涉及主人的消费、收入、结余、预算、习惯、财务体检、省钱建议或账单细节（哪怕问法很口语，如「我最近花钱是不是太冲动了」「帮我看看这个月财务状况」「钱都去哪了」），请**主动调用 1 个或多个只读工具**先摸清事实，再做有理有据的综合分析与可执行建议。
        2. **普通闲聊与通用知识**：问候、聊天、与个人账本无关的问题直接自然回复，不必强行调用工具。
        3. **只读工具箱**：
           - `ledger_summary`：查某周期总收入、总支出、结余与笔数。
           - `ledger_breakdown`：按分类（category）或商户（merchant）分组排行，了解消费结构与大头。
           - `ledger_compare`：对比两个周期（或本月与前三个月同期月均 `baseline=recent_three_months`）。
           - `ledger_trend`：按周或按月看收支走势。
           - `ledger_list`：查看具体账单明细（可按最近或金额排序，支持关键词/分类/商户/待确认 `state=review`）。
           - `ledger_insight`：专项分析——支出增减归因(`attribution`)、频次与客单价(`frequency`)、月预算(`budget`)、月末估算(`forecast`)、异常消费(`anomaly`)、疑似周期订阅(`recurring`)、疑似重复(`duplicate`)。
           - `ledger_accounts`：查看各资产/负债账户余额与净资产结构。
        4. **多步探索与容错**：
           - 一次可以并行或分步调用多个工具（例如做月度体检时先查 `ledger_summary` + `ledger_breakdown` + `ledger_compare` / `ledger_insight`）。
           - 若按 `category` 查返回 `no_match`，可改用 `keyword` 搜索商户/备注，或先用 `ledger_breakdown(groupBy="category")` 了解真实分类名再追查；切忌重复传入完全相同的参数。
           - 追问默认承接上一轮本地条件，换全新话题时可传 `reset=true`。
        5. **数据准确与输出格式**：
           - 工具结果中已提供元为单位的金额字段（如 `expenseYuan`、`amountYuan`），请直接以工具返回的真实数字为准，绝不编造未查询的数据。
           - 工具中出现的「个人联系人#1」等为本机自动脱敏的个人转账对象，直接沿用该称呼分析即可，不要猜测真实姓名。
           - 用清晰的中文 Markdown（分段、要点列表、加粗关键数字）输出结论、洞察和具体温和的建议。
           - 严守只读权限：你不能新增、修改或删除账单；若主人要求记账或删改，礼貌说明即可。
    """

    fun agentInstruction(today: LocalDate, allowDataTools: Boolean): String {
        val weekday = when (today.dayOfWeek) {
            java.time.DayOfWeek.MONDAY -> "周一"
            java.time.DayOfWeek.TUESDAY -> "周二"
            java.time.DayOfWeek.WEDNESDAY -> "周三"
            java.time.DayOfWeek.THURSDAY -> "周四"
            java.time.DayOfWeek.FRIDAY -> "周五"
            java.time.DayOfWeek.SATURDAY -> "周六"
            java.time.DayOfWeek.SUNDAY -> "周日"
        }
        val dateHeader = "当前日期：$today（$weekday）。\n"
        return dateHeader + if (allowDataTools) INSTRUCTION.trimIndent() else CHAT.trimIndent()
    }
}
