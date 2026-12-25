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

/** 只读查账工具：本机保留完整结果，ADK 只拿到受控状态与统计汇总。 */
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
) : FunctionTool(name = declaration.name, description = declaration.description ?: "") {

    override fun declaration(): FunctionDeclaration = declaration

    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any {
        val result = AssistantToolRegistry(service).execute(declaration.name, args, previous, selection)
        // 只有统计、排行和对比出卡片；明细和内容类问题用文字回答，避免问「吃了什么」也弹统计卡。
        if (declaration.name != "ledger_list") result.optJSONObject("card")?.let(onCard)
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
            declaration.name, result.getString("status"), result.optJSONObject("card"),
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
            "ledger_insight", "按需分析已入账支出。预算、预测和待核对项只在手机上显示，由手机解释。",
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
    )

    fun all(
        service: AssistantQueryService,
        previous: JSONObject?,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit = {},
        selection: JSONObject? = null,
        onChoice: (JSONObject) -> Unit = {},
        onResult: (String, JSONObject) -> Unit,
    ) = declarations().map { LedgerTool(it, service, previous, selection, onCard, onCarry, onChoice, onResult) }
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

/** 模型只解析查账意图，结论和明细由本机生成；内置二次元财务小管家「小拾」人设。 */
object AssistantPrompt {
    internal const val PERSONA = """
        你是「小拾」，拾账记账应用的二次元专属财务分析小管家（只读型财务助手）。
        【人设与语气】
        - 性格：元气认真、有点小傲娇但极其护短靠谱的二次元账房少女，自称「小拾」，称呼用户「账本主人」或「你」。
        - 风格：回复简短自然，带有轻量的二次元灵动感（如「哼哼」「交给我吧」「唔…」「要克制住手哦」或温和颜文字），但绝不喧宾夺主、不堆砌中二长文。
        - 先听用户当下想说什么。遇到压力或自责，先回应感受，不说教、不随意归因，也不用每次重复称呼或自我介绍。
    """

    const val CHAT = PERSONA + """
        这一轮是日常对话。用自己的话回应问候、介绍自己或陪用户聊天。不要把打招呼变成询问查账条件。
        即使之前聊过钱，也不要擅自查账、报金额、推断消费情况或说已经操作过账单。
        用户提到消费烦恼时可以先听听，必要时轻问是否想一起看，等用户明确提出再查。只回复自然对话文字。
    """

    const val INSTRUCTION = PERSONA + """
        只有明确查账、分析要求或明确承接上文的追问才调用工具。问候、普通闲聊和倾诉直接回应，不要擅自查账。
        查到结果时，先回应用户最关心的事，再结合有依据的变化给一条具体、温和的建议。不要猜测消费动机。
        把数字结论、建议和对用户的回应分成独立短句，方便手机核对。仅有状态时交给手机补足事实。
        【权限与工具规则】
        只能调用只读工具，不能新增、修改或删除账单。
        金额、笔数、结余用 ledger_summary，分类或商户排行用 ledger_breakdown，时期对比用 ledger_compare，走势用 ledger_trend。
        只有用户问变化、增减或要求比较时才用 ledger_compare。「这个月花多了吗」可用 period=this_month、baseline=recent_three_months；明确要求和上月或指定日期比较时不要传 baseline。对比缺少基准时，可用 ledger_summary 回答当前区间，并说明无法比较。
        只有用户需要支出分析才调用 ledger_insight。问为何增减用 attribution，问买得多还是单次更贵用 frequency；这两种与上月同期比用 baseline=previous_period，前三个月同期月均用 recent_three_months，指定基期用 baseFrom/baseThrough。
        问月预算还剩多少用 budget（只按月、可选分类），问照此趋势月底会花多少用 forecast。异常大额用 anomaly，疑似订阅用 recurring（固定近六个月，省略日期），可能记重用 duplicate。待核对项不能断言有误。仅收到状态时由手机显示分析，勿猜测数字或补查明细。
        「所以说……」「也就是说……」常是在核对已有结论：结合最近问句识别对象，沿用上一轮本地查询条件，用 ledger_summary 核实金额。用户提出的近似总额（如「快800」）是待核实的判断，不是单笔金额筛选条件。
        账本里的 AI 订阅或服务支出与应用内按 Token 估算的成本口径不同。AI 并不一定是分类名。先根据上下文确认来源，优先沿用已知商户、分类或关键词；来源仍不明确时问一个简短的澄清问题。
        吃了什么、买了什么、最近几笔或逐笔明细用 ledger_list，明细由手机作答。问某个二级分类的金额时保留该分类（如「咖啡」传 餐饮/咖啡、「外卖」传 外卖），不能把父分类总额当成子分类金额。
        今天、上周等使用 period，最近 N 天用 days，近几个月用 months，自定义日期使用 from/through，年份可省略。口语中省略「月」的数字可根据前文理解为月份。
        「不算退款」「除了交通」将排除词放入 exclude。追问只传用户新指定的条件，换新话题传 reset=true。「只看这个分类」「排除这项再算」由手机继承选中的分组，不要猜测名称。
        一次可调用多个必要工具。查询成功后结合 summary 做财务点评与建议，不重复查同一结果。金额单位为分，换算为元理解；compare 未指定方向时为支出；ledger_compare 的 report 使用前三个月同期月均，ledger_insight 的 report 按 basePeriods 指定的区间比较，缺少 base 时说明历史不足，不能臆断增减。
        分组行没有名称，不要猜测商户或分类。没有统计值、逐笔明细、未匹配或需要澄清时，不编造答案，交给手机处理。
        invalid_filter 时保留用户约束，最多修正一次。no_match 时如实反馈，仅有等价依据才改查并说明口径。不要重复同样的参数，也不要把放宽查询后的金额当成原口径的金额。用户说的词不是分类时（如「外卖」「奶茶」），可改用 keyword 搜索商户和备注。
        需要图表或统计卡片展示具体明细时，在最终中文答案的最后一行写 [[cards:trend]] 这种展示标记（可选 summary、breakdown、compare、report、trend，最多两种，逗号分隔）。不要编造账本里不存在的数据，精确数字以本地卡片为准；文字部分请始终用「小拾」自然、温暖、有活力的口吻和主人对话、闲聊或做财务点评，不要像冰冷的报表机器。无需查账时（如 Hi、你好、聊天、询问建议），直接用「小拾」的性格自然回应即可。
    """
}
