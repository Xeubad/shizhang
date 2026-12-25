package net.ankio.ledger.core

import java.time.LocalDate
import java.time.MonthDay

sealed interface LocalIntent {
    data class Query(
        val tool: String,
        val arguments: Map<String, Any?>,
        val inherit: Boolean = false,
    ) : LocalIntent

    data class Clarify(val message: String) : LocalIntent
    data class Analysis(val goal: String, val arguments: Map<String, Any?>) : LocalIntent
    data class Account(val name: String) : LocalIntent
    data object Unknown : LocalIntent
}

/** Turns a supported question into explicit slots. A question must consume all its text to run. */
object LocalLedgerIntent {
    private const val NUMBER = "[0-9０-９]+|[零〇一二两三四五六七八九十百]+"
    private const val DATE = "(?<![0-9０-９])(?:[0-9０-９]{4}[-/][0-9０-９]{1,2}[-/][0-9０-９]{1,2}|[0-9０-９]{1,2}-[0-9０-９]{1,2}|(?:[0-9０-９]{4}年)?[0-9０-９]{1,2}月[0-9０-９]{1,2}[日号])(?![0-9０-９元])"
    private const val YUAN = "[0-9０-９]+(?:[,.，．][0-9０-９]+)*"
    private const val QUOTED = "(?:「([^」]+)」|『([^』]+)』|“([^”]+)”|\"([^\"]+)\")"
    private val names = mapOf(
        "今日" to "today", "今天" to "today", "昨日" to "yesterday", "昨天" to "yesterday",
        "本周" to "this_week", "这周" to "this_week", "这个星期" to "this_week",
        "上周" to "last_week", "上个星期" to "last_week", "上星期" to "last_week",
        "本月" to "this_month", "这月" to "this_month", "这个月" to "this_month",
        "上月" to "last_month", "上个月" to "last_month",
        "本季度" to "this_quarter", "这个季度" to "this_quarter", "本季" to "this_quarter",
        "上季度" to "last_quarter", "上个季度" to "last_quarter", "上季" to "last_quarter",
        "今年" to "this_year", "本年" to "this_year", "去年" to "last_year", "上年" to "last_year",
    )
    private val naturalPeriod = alternatives(names.keys)
    private val dateRange = Regex("(?:从\\s*)?($DATE)\\s*(?:到|至|~|～|—)\\s*($DATE)")
    private val date = Regex(DATE)
    private val rolling = Regex("(?:最近|过去|近)\\s*($NUMBER)\\s*(天|日|个月|月)")
    private val halfYear = Regex("(?:最近|过去|近)半年")
    private val threeMonths = Regex("(?:前|过去|最近|近)[三3３]个月同期(?:的?月均|的?平均)?")
    private val recent = Regex("最近(?!\\s*(?:几|$NUMBER)?\\s*(?:笔|条))|近期")
    private val previousPeriod = Regex("上一?期|前一段")
    private val unsupportedRelativeDates = Regex("同比|环比|(?:本|这|上)(?:个)?(?:周|星期)[一二三四五六日天末]|(?:本月|这月|这个月|上个月|上月)\\s*(?:$NUMBER)\\s*[日号]")
    private val decline = Regex("(?:不要|不想|不用|先不|别)(?:再|帮我)?(?:查|看账|算账|分析)|只想聊|陪我聊")
    private val greetingPrefix = Regex("^(?:小拾[，, ]*)?(?:你好呀?|您好|嗨|哈喽)[，,！!。\\s]+")
    private val chitChat = Regex("你是谁|你会查账吗|你能做什么|怎么(?:做|定|制定|设置)预算|怎么记账|怎么省钱")
    private val vagueRequest = Regex("^(?:(?:那|所以)[，, ]*)?(?:你)?(?:能|可以)?(?:帮我|给我)?(?:看看|查查|查一下|看一下|看一看|算一下)[吧吗]?[?？。！!]*$")
    private val followPrefix = Regex("^(?:那就|那|换成|改成|再查|再算|只看)\\s*")
    private val switchTopic = Regex("^(?:换个话题|换个问题|重新查|另查)[，,、:：\\s]*")
    private val requestPrefix = Regex("^\\s*(?:(?:请帮我|请问|请查|麻烦你?|能不能|可以帮我|帮我|给我|我想|帮忙|分析一下|查一下|查查|看一下|看看|看一看|算一下|统计一下|列出)\\s*)+")
    private val selectors = Regex("刚才(?:的)?第|第(?:一|二|三|[0-9])(?:个|项|条|笔)|(?:这个|那个|这项|那项|刚才那个)(?:分类|商户|账户|再算|呢)?$")
    private val balance = Regex("^\\s*(?:银行)?账户\\s*$|余额|当前还欠|现在还欠|现在还有多少|现在还剩多少")
    private val generalRemainder = Regex("(?:还剩|剩|还有|还欠)多少(?![笔次])")
    private val nameSeparator = Regex("和|与|或|以及|、|[，,;；]")
    private val queryCue = Regex("多少|几笔|几次|排行|排名|走势|趋势|明细|记录|账单|流水|结余|收支|收入|支出|花费|消费|预算|对比|相比|归因|递增|变多|变少|订阅|扣费|异常|重复|记重|客单价|单次更贵|吃了|买了|喝了|排除|除了|不算|去掉|标签")
    private val unsupportedScope = Regex("工作日|周末|节假日|下班|上班|早上|中午|晚上|上午|下午|以外|之前|以后|以前|为止|以来|半年|星期|凌晨|跨年|季度|不要|不包括|不含|最少|最低|最小|从低到高|从小到大|从早到晚|从远到近|倒序|升序|正序|标题|转账|退款|币种|以上|以下|所有|总共|一共|不超过|大于|小于|负|美元|欧元|[和或与及]")
    private val categoryLabels = alternatives(listOf("餐饮", "交通", "外卖", "咖啡", "奶茶咖啡", "购物", "住宿", "房租", "娱乐", "旅行", "医疗", "人情", "会员/通讯", "其他支出", "职业收入", "投资回报", "其他收益"))
    private const val PATH_PART = "[\\p{IsHan}A-Za-z0-9]+"
    private const val NAMED_ACTION = "花了|花费|支出|消费|收入|明细|排行|账单|记录|预算|走势|趋势"
    private val path = Regex("$PATH_PART(?:[/／]$PATH_PART?)+?(?=\\s*(?:的)?(?:$NAMED_ACTION|$|[?？。！!呢]))")
    private val subjectLabel = Regex("[\\p{IsHan}A-Za-z][\\p{IsHan}A-Za-z0-9._+· \\-]{0,24}")
    private val simpleLabel = Regex("[\\p{IsHan}A-Za-z0-9._+·\\-]{1,30}")
    private val expenseWord = Regex("支出|开销|花销|花费|消费|花了|花的|花得")
    private val incomeWord = Regex("收入|进账|赚了")
    private val bothWord = Regex("收支|结余")
    private val amountQuestion = Regex("(?:一共|总共|合计|共)?\\s*(?:花了|花费|花|支出|收入|进账|赚了)?\\s*(?:金额|多少钱|多少元|多少)")
    private val countQuestion = Regex("(?:(?:一共|总共|合计|共)\\s*)?(?:(?:记了|有|花了|发生了)\\s*)?(?:几笔|几次|多少笔|多少次|笔数)")
    private val listing = Regex("(?:的)?(?:逐笔明细|账单明细|交易明细|逐笔|明细|流水|账单|记录)")
    private val changeQuestion = Regex("花多了(?:吗)?|花少了(?:吗)?|变多了(?:吗)?|变少了(?:吗)?|(?:多|少|涨|降)了多少|花多了吗|花少了吗|多了?吗|少了?吗|多花了(?:多少)?|少花了(?:多少)?|增减|变化|差多少")
    private val comparison = Regex("相比|对比|比较|比(?:一下|一比|较)?(?=\\s*[?？。！!吗呢吧呀]*$)")
    private val fullBaseline = Regex("(?:整个|完整的?)\\s*$")
    private val connectToBase = Regex("(?:和|跟|与|相比|对比|比较|比)\\s*$")
    private val rangeAmount = Regex("($YUAN)\\s*(?:元\\s*)?(?:到|至|~|～|-)\\s*($YUAN)\\s*元(?:之间|以内)?")
    private val prefixAmount = Regex("(?:单笔\\s*)?(不低于|不少于|不超过|至多|至少|大于|超过|高于|小于|低于|等于)\\s*($YUAN)\\s*元")
    private val suffixAmount = Regex("(?:单笔\\s*)?($YUAN)\\s*元\\s*(以上|以下|以内)")
    private val rankLimit = Regex("前\\s*($NUMBER)\\s*(?:名|个|类|家)")
    private val amountSort = Regex("(?:金额|支出|收入)?(?:从高到低|从大到小|(?:最多|最大|最高)(?:的)?|降序)|按金额(?:排序)?")
    private val latestSort = Regex("(?:按(?:时间|日期)(?:从近到远|倒序|排序)?|(?:最新|最近)(?:的)?(?=\\s*(?:$NUMBER|几|[笔条]))|按最新(?:排序)?)")
    private val listLimit = Regex("(?:前\\s*)?($NUMBER)\\s*(?:笔|条)")
    private val mealContent = Regex("(?:我)?(?:都)?(?:吃了|喝了)什么")
    private val purchaseContent = Regex("(?:我)?(?:都)?买了什么")
    private val foodCheck = Regex("(?:我)?(?:吃了|喝了)($QUOTED|[\\p{IsHan}]{1,12}?)(?:了吗|吗)")
    private val groupMerchant = Regex("按(?:商户|店铺|商家)(?:分组)?|哪家(?:店|商户)(?:花得|消费|支出)?最多")
    private val groupCategory = Regex("按分类(?:分组)?|(?:哪个|什么)(?:分类|类别)(?:花得|消费|支出)?最多")
    private val ranking = Regex("排行(?:榜)?|排名|分布")
    private val trend = Regex("走势|趋势")
    private val monthBucket = Regex("按月|每月")
    private val weekBucket = Regex("按周|每周")
    private val goalPatterns = listOf(
        "savings" to Regex("(?:为什么|为何)\\s*(?:存不下(?:来)?钱|存不住钱|攒不下(?:来)?钱|攒不到钱)|(?:存不下(?:来)?钱|存不住钱|攒不下(?:来)?钱)的原因"),
        "budget_outlook" to Regex("预算(?:还)?(?:能撑到月底|够用到月底|够花到月底|能用到月底)(?:吗)?"),
        "frequency" to Regex("(?:是)?(?:买得多|买得更频繁|买的次数多|花得更频繁|次数更多)(?:了)?(?:还是|或)(?:单次更贵|单价更高|客单价更高)(?:了)?|次数和客单价|频次(?:和客单价)?|客单价有没有变化"),
        "attribution" to Regex("(?:为什么|为何)\\s*(?:支出|开销|花销|花费|消费)?(?:变多|变少|变了|上涨|下降|增加|减少|多花|少花|花(?:了)?(?:这么|那么|得)?[多少])(?:了)?|(?:支出|开销|花销|消费)?(?:增减|变化)归因|(?:哪些|什么)(?:类|分类|商户)(?:导致|拉高|拉低)"),
        "budget" to Regex("(?:月度|月)?预算(?:还(?:剩|有)多少|余额|剩多少|超了(?:吗)?|执行情况|进度|用了多少)?"),
        "forecast" to Regex("(?:按照?(?:这个?|当前)趋势)?(?:预计|预测)?(?:到)?月底(?:一共|总共)?(?:会花|要花|会支出|支出)多少(?:钱)?|支出预测|月底预测"),
        "anomaly" to Regex("异常(?:大额)?(?:支出|消费|账单|交易)?|大额异常"),
        "recurring" to Regex("疑似订阅(?:扣费)?|订阅(?:扣费|扣款)?|周期(?:性)?(?:扣费|扣款)|定期扣费|自动续费"),
        "duplicate" to Regex("疑似重复(?:记账|账单|支出|扣款)?|重复(?:记账|账单|支出|扣款)|记重(?:了)?"),
    )
    private val ambiguity = LocalIntent.Clarify("这句话里的筛选范围还不够明确。可以告诉小拾具体要看哪段时间、哪个分类或商户吗？")
    private val missingScope = LocalIntent.Clarify("还没有可以沿用的查账范围。你想看哪一类账单？")
    private val timeConflict = LocalIntent.Clarify("这里有多个时间条件。你想查哪一段，还是对比两段时间？")

    fun parse(question: String, hasScope: Boolean = false): LocalIntent {
        val text = question.trim().replaceFirst(greetingPrefix, "").trim()
        if (text.isEmpty() || decline.containsMatchIn(text) || chitChat.containsMatchIn(text) || vagueRequest.matches(text)) {
            return LocalIntent.Unknown
        }
        if (selectors.containsMatchIn(text)) return LocalIntent.Clarify("你说的是哪一项？可以点选对应的明细，或直接告诉小拾名称。")
        val explicitNew = switchTopic.containsMatchIn(text)
        val state = Question(text.replaceFirst(switchTopic, ""))
        val follow = state.take(followPrefix).isNotEmpty()
        val softFollow = Regex("呢[?？。！!]*$").containsMatchIn(text)
        state.take(requestPrefix)
        val account = parseBalance(state.remaining.trim())
        if (account != null) return account

        val tags = state.take(Regex("标签\\s*$QUOTED")).map(::capturedName)
        if (tags.any { it.isBlank() }) return ambiguity
        if (tags.isNotEmpty()) state.args["tags"] = tags
        for ((key, label) in listOf("category" to "分类", "merchant" to "商户", "account" to "账户", "keyword" to "关键词")) {
            val quoted = state.take(Regex("$label\\s*$QUOTED")).map(::capturedName)
            if (!state.setName(key, quoted)) return ambiguity
        }
        val exclusions = state.take(Regex("(?:排除|不算|除了|去掉)\\s*(?:$QUOTED|($categoryLabels)(?![/／])|($simpleLabel)(?=\\s*[?？。！!吧呢]*$))"))
            .map(::capturedName)
        if (exclusions.any { it.isBlank() || it.length > 20 || nameSeparator.containsMatchIn(it) } || exclusions.size > 5) return ambiguity
        if (exclusions.isNotEmpty()) state.args["exclude"] = exclusions
        if (queryCue.containsMatchIn(text) && unsupportedRelativeDates.containsMatchIn(state.remaining)) {
            return LocalIntent.Clarify("请写出具体日期或要对比的两段时间，例如 5 月 1 日到 5 月 7 日。")
        }
        val time = parseTime(state) ?: return LocalIntent.Clarify("时间范围无效。请检查日期，或给出有效的最近天数或月数。")
        val usePrevious = hasScope && !explicitNew
        val goals = goalPatterns.mapNotNull { (goal, pattern) -> goal.takeIf { state.take(pattern).isNotEmpty() } }
        if (goals.size > 1) return ambiguity
        val goal = goals.singleOrNull()
        if (goal == "attribution") state.take(Regex("[，,。 ]*(?:哪里能省|哪里可以省|怎么省一点)[？?。！!]*$"))
        val meal = state.take(mealContent).isNotEmpty()
        val purchase = state.take(purchaseContent).isNotEmpty()
        val food = state.take(foodCheck).map { it.groupValues[1].trim('「', '」', '『', '』', '“', '”', '"') }
        if (!state.setName("keyword", food)) return ambiguity
        // These forms explicitly name a merchant or use an exact category path.
        val merchants = state.take(Regex("(?:在|商户\\s*[:：]?)\\s*($simpleLabel?)(?=\\s*(?:的)?(?:$NAMED_ACTION|$|[?？]))"))
            .map { it.groupValues[1] }
        if (!state.setName("merchant", merchants)) return ambiguity
        for ((key, label) in listOf("category" to "分类", "account" to "账户")) {
            val names = state.take(Regex("(?<!按|个)$label\\s*[:：]?\\s*(?!$NAMED_ACTION)($simpleLabel?)(?=\\s*(?:的)?(?:$NAMED_ACTION|$|[?？]))"))
                .map { it.groupValues[1] }
            if (!state.setName(key, names)) return ambiguity
        }
        val paths = state.take(path).map { it.value.replace('／', '/') }
        if (!state.setName("category", paths)) return ambiguity
        val categories = state.take(categoryLabels).map(MatchResult::value)
        if (!state.setName("category", categories) || meal && !state.setName("category", listOf("餐饮"))) return ambiguity
        if (!parseAmounts(state)) return LocalIntent.Clarify("单笔金额条件不清楚。请说明金额范围，例如 50 元以上或 50 到 100 元。")
        val tool = parseOutput(state, meal || purchase || food.isNotEmpty()) ?: return ambiguity
        val namedComparison = time.any { slot ->
            Regex("比\\s*$").containsMatchIn(state.remaining.substring(0, slot.match.range.first).replace(fullBaseline, ""))
        }
        val compare = state.take(comparison).isNotEmpty() || namedComparison
        val actualTool = if (compare && (tool == "" || tool == "ledger_summary")) "ledger_compare" else tool
        val comparisonGoal = goal in setOf("attribution", "frequency")
        if (compare && actualTool != "ledger_compare" && !comparisonGoal) return ambiguity
        val canCompare = actualTool == "ledger_compare" || comparisonGoal
        if (!applyTime(state, time, canCompare, compare, usePrevious, goal)) return timeConflict
        val income = state.take(incomeWord).isNotEmpty() || state.incomeCue
        val expense = state.take(expenseWord).isNotEmpty() || meal || purchase || food.isNotEmpty() || state.spendingCue
        val both = state.take(bothWord).isNotEmpty()
        if (income && expense || both && (income || expense || goal != null || actualTool !in setOf("", "ledger_summary") ||
                state.args["metric"] in setOf("count", "both"))) return ambiguity
        if (actualTool == "ledger_compare" && state.args["metric"] == "both") return ambiguity
        if (income && goal != null && goal != "savings") return LocalIntent.Clarify("这项分析适用于支出。你想看收入的金额、笔数，还是按来源分组？")
        if (income || expense) state.args["direction"] = if (income) "income" else "expense"
        if (both) state.args["metric"] = "both"
        state.take(Regex("^[\\s，,]*我的\\s*"))
        if (goal != null) state.take(Regex("(?:有没有|是否有|有无|是不是|有)"))
        val residue = state.remaining.replace(Regex("^[\\s，,、:：]+|[\\s，,、:：?？。！!吗呢吧呀]+$"), "")
        val fullSummary = both || actualTool.isEmpty() && (income || expense) && (time.isNotEmpty() || state.args.keys.any { it in SUBJECT_KEYS })
        val scopedEdit = follow || softFollow && actualTool.isEmpty() && state.args.isNotEmpty()
        val shorthandList = !scopedEdit && residue.isEmpty() && actualTool.isEmpty() && !fullSummary &&
            time.isNotEmpty() && state.args.keys.any { it in SUBJECT_KEYS }
        val operationKnown = goal != null || actualTool.isNotEmpty() || fullSummary || shorthandList
        val hasQueryCue = operationKnown || queryCue.containsMatchIn(text)
        if (residue.isNotEmpty() && (!operationKnown || goal != null || !untypedSubject(state, residue))) {
            return if (hasQueryCue || follow && time.isNotEmpty()) ambiguity else LocalIntent.Unknown
        }
        val inherit = usePrevious && !both && (
            scopedEdit || !operationKnown && exclusions.isNotEmpty() || goal == "frequency" && time.isEmpty() &&
                state.args.keys.none { it in SUBJECT_KEYS } || state.inheritComparison
            )
        if (!operationKnown && !scopedEdit && exclusions.isEmpty()) return LocalIntent.Unknown
        if (!operationKnown && !inherit) return missingScope
        if (goal == "savings" || goal == "budget_outlook") {
            if (tool.isNotEmpty() && tool != "ledger_summary" || "metric" in state.args || "direction" in state.args) return ambiguity
            if (inherit) state.args["_inherit"] = true
            return LocalIntent.Analysis(goal, state.args.toMap())
        }
        if (goal != null) {
            if (actualTool.isNotEmpty() && actualTool !in setOf("ledger_summary", "ledger_compare")) return ambiguity
            state.args.remove("metric")
            state.args["kind"] = goal
            return LocalIntent.Query("ledger_insight", state.args.toMap(), inherit)
        }
        val selectedTool = when {
            fullSummary -> "ledger_summary"
            shorthandList -> "ledger_list"
            else -> actualTool
        }
        return LocalIntent.Query(selectedTool, state.args.toMap(), inherit)
    }

    private fun parseBalance(text: String): LocalIntent? {
        if (!balance.containsMatchIn(text) && !generalRemainder.containsMatchIn(text)) return null
        if (Regex("预算|结余").containsMatchIn(text)) return null
        val suffix = "(?:当前|现在|目前)?\\s*(?:的)?\\s*(?:余额(?:(?:还有|还剩|是)?多少)?|(?:还剩|还有|还欠)多少)"
        val quotes = Regex("^(?:现在|目前)?\\s*(?:账户|银行卡)\\s*$QUOTED\\s*$suffix[?？。！!呢吗]*$").matchEntire(text)
        val quotedBefore = Regex("^$QUOTED\\s*(?:账户|银行卡)\\s*$suffix[?？。！!呢吗]*$").matchEntire(text)
        val before = Regex("^($simpleLabel)\\s*账户\\s*$suffix[?？。！!呢吗]*$").matchEntire(text)
        val after = Regex("^(?:账户\\s*[:：]?)\\s*($simpleLabel)\\s*$suffix[?？。！!呢吗]*$").matchEntire(text)
        val provider = Regex("^(微信|支付宝|现金|银行卡)\\s*$suffix[?？。！!呢吗]*$").matchEntire(text)
        val name = listOfNotNull(quotes, quotedBefore, before, after, provider).firstOrNull()?.let(::capturedName)
        return if (!name.isNullOrBlank() && !nameSeparator.containsMatchIn(name) && !naturalPeriod.containsMatchIn(name)) {
            LocalIntent.Account(name)
        } else {
            LocalIntent.Clarify("你想看月预算剩余、某段时间的结余，还是指定账户的当前余额？")
        }
    }

    private fun parseOutput(state: Question, content: Boolean): String? {
        val merchantGrouping = state.take(groupMerchant).isNotEmpty()
        val categoryGrouping = state.take(groupCategory).isNotEmpty()
        val rankingAsked = state.take(ranking).isNotEmpty()
        val rank = state.take(rankLimit)
        val trendAsked = state.take(trend).isNotEmpty()
        val byWeek = state.take(weekBucket).isNotEmpty()
        val byMonth = state.take(monthBucket).isNotEmpty()
        val listingAsked = state.take(listing).isNotEmpty() || content
        val latest = state.take(latestSort).isNotEmpty()
        val largest = state.take(amountSort).isNotEmpty()
        val changes = state.take(changeQuestion)
        val counts = state.take(countQuestion)
        val count = counts.isNotEmpty()
        val limits = if (listingAsked || latest || largest) state.take(listLimit) else emptyList()
        val amount = state.take(amountQuestion)
        state.spendingCue = amount.any { Regex("花|支出").containsMatchIn(it.value) } ||
            counts.any { "花" in it.value } || changes.any { "花" in it.value } || merchantGrouping && "花" in state.original
        state.incomeCue = amount.any { incomeWord.containsMatchIn(it.value) }
        val group = rankingAsked || merchantGrouping || categoryGrouping || rank.isNotEmpty()
        val list = listingAsked || latest || largest || limits.isNotEmpty()
        val trending = trendAsked || byWeek || byMonth
        if (byWeek && byMonth || merchantGrouping && categoryGrouping || largest && latest ||
            listOf(group, list, trending, changes.isNotEmpty()).count { it } > 1 ||
            count && (group || trending || list && !latest) || amount.isNotEmpty() && (group || trending || list)) return null
        if (rank.size > 1 || limits.size > 1) return null
        return when {
            group -> {
                if (rank.isNotEmpty()) state.args["limit"] = readNumber(rank.single().groupValues[1])?.takeIf { it in 1..10 } ?: return null
                state.args["groupBy"] = if (merchantGrouping) "merchant" else "category"
                "ledger_breakdown"
            }
            list -> {
                if (limits.isNotEmpty()) state.args["limit"] = readNumber(limits.single().groupValues[1])?.takeIf { it in 1..20 } ?: return null
                state.args["sort"] = if (largest) "amount" else "latest"
                "ledger_list"
            }
            trending -> {
                state.args["groupBy"] = if (byWeek) "week" else "month"
                "ledger_trend"
            }
            changes.isNotEmpty() -> {
                state.args["metric"] = if (count) "count" else "amount"
                "ledger_compare"
            }
            count || amount.isNotEmpty() -> {
                state.args["metric"] = if (count && amount.isNotEmpty()) "both" else if (count) "count" else "amount"
                "ledger_summary"
            }
            else -> ""
        }
    }

    private data class TimeSlot(val match: MatchResult, val fields: Map<String, Any>)

    private fun parseTime(state: Question): List<TimeSlot>? {
        val times = mutableListOf<TimeSlot>()
        for (match in state.take(dateRange)) {
            var from = dateText(match.groupValues[1]) ?: return null
            var through = dateText(match.groupValues[2]) ?: return null
            // A single explicit year applies to the adjoining date, including ranges that cross New Year.
            if (from.length != through.length) {
                if (from.length == 10) {
                    val year = LocalDate.parse(from).year + if (through < from.takeLast(5)) 1 else 0
                    through = dateText("$year-$through") ?: return null
                } else {
                    val year = LocalDate.parse(through).year - if (from > through.takeLast(5)) 1 else 0
                    from = dateText("$year-$from") ?: return null
                }
            }
            if (from.length == 10 && from > through) return null
            times += TimeSlot(match, mapOf("from" to from, "through" to through))
        }
        for (match in state.take(date)) {
            val day = dateText(match.value) ?: return null
            times += TimeSlot(match, mapOf("from" to day, "through" to day))
        }
        for (match in state.take(threeMonths)) times += TimeSlot(match, mapOf("baseline" to "recent_three_months"))
        for (match in state.take(rolling)) {
            val count = readNumber(match.groupValues[1]) ?: return null
            val days = match.groupValues[2] in setOf("天", "日")
            if (count !in 1..(if (days) 366 else 36)) return null
            times += TimeSlot(match, mapOf((if (days) "days" else "months") to count))
        }
        for (match in state.take(halfYear)) times += TimeSlot(match, mapOf("months" to 6))
        for (match in state.take(naturalPeriod)) times += TimeSlot(match, mapOf("period" to names.getValue(match.value)))
        for (match in state.take(previousPeriod)) times += TimeSlot(match, mapOf("baseline" to "previous_period"))
        for (match in state.take(recent)) times += TimeSlot(match, mapOf("days" to 30))
        return times.sortedBy { it.match.range.first }
    }

    private fun applyTime(
        state: Question,
        times: List<TimeSlot>,
        canCompare: Boolean,
        compare: Boolean,
        inherit: Boolean,
        goal: String?,
    ): Boolean {
        if (times.size > 2) return false
        if (times.isEmpty()) return true
        val first = times.first()
        val beforeFirst = state.original.substring(0, first.match.range.first).replace(fullBaseline, "")
        val firstIsBase = "baseline" in first.fields || times.size == 1 && canCompare && connectToBase.containsMatchIn(beforeFirst)
        if (!canCompare && ("baseline" in first.fields || times.size > 1)) return false
        val base = when {
            times.size == 2 -> times.last().takeUnless { firstIsBase } ?: return false
            firstIsBase -> first
            else -> null
        }
        val current = first.takeUnless { firstIsBase }
        if (current != null) state.args.putAll(current.fields)
        if (base == null) return true
        val start = current?.match?.range?.last?.plus(1) ?: 0
        val connection = state.original.substring(start, base.match.range.first)
        val full = fullBaseline.find(connection)
        val connectorEnd = base.match.range.first - (full?.value?.length ?: 0)
        val baseEndsAt = base.match.range.last + 1
        val sameElapsed = Regex("^\\s*同期").find(state.original.substring(baseEndsAt))
        val supportedPair = current?.fields?.get("period") to base.fields["period"] in setOf(
            "this_month" to "last_month", "this_week" to "last_week", "this_quarter" to "last_quarter", "this_year" to "last_year",
        )
        if (full != null && sameElapsed != null) return false
        if (!connectToBase.containsMatchIn(connection.replace(fullBaseline, "")) && !(compare && sameElapsed != null)) return false
        state.clearTrailingConnector(connectorEnd)
        if (full != null) state.clear(connectorEnd until base.match.range.first)
        if (current == null && base.fields["baseline"] != "recent_three_months") {
            if (!inherit && "baseline" !in base.fields) return false
            state.inheritComparison = inherit
        }
        val baseline = base.fields["baseline"]
        val period = base.fields["period"]
        return when {
            baseline == "recent_three_months" -> {
                if (current != null && current.fields["period"] != "this_month" || state.args["metric"] == "count") return false
                state.args["baseline"] = baseline
                true
            }
            baseline == "previous_period" || sameElapsed != null || supportedPair && full == null -> {
                if (sameElapsed != null && !supportedPair) return false
                if (sameElapsed != null) state.clear(baseEndsAt until baseEndsAt + sameElapsed.value.length)
                if (goal in setOf("attribution", "frequency")) state.args["baseline"] = "previous_period"
                true
            }
            period != null -> {
                state.args["_basePeriod"] = period
                true
            }
            "from" in base.fields -> {
                val startDate = base.fields.getValue("from") as String
                val endDate = base.fields.getValue("through") as String
                if (startDate.length != 10 || endDate.length != 10) return false
                state.args["baseFrom"] = startDate
                state.args["baseThrough"] = endDate
                true
            }
            else -> false
        }
    }

    private fun parseAmounts(state: Question): Boolean {
        val bounds = mutableListOf<Pair<String, Long>>()
        for (match in state.take(rangeAmount)) {
            bounds += "amountMin" to (Money.parseCents(match.groupValues[1]) ?: return false)
            bounds += "amountMax" to (Money.parseCents(match.groupValues[2]) ?: return false)
        }
        for (match in state.take(prefixAmount)) {
            val value = Money.parseCents(match.groupValues[2]) ?: return false
            when (match.groupValues[1]) {
                "大于", "高于", "超过" -> bounds += "amountMin" to value + 1
                "至少", "不低于", "不少于" -> bounds += "amountMin" to value
                "小于", "低于" -> bounds += "amountMax" to value - 1
                "至多", "不超过" -> bounds += "amountMax" to value
                "等于" -> {
                    bounds += "amountMin" to value
                    bounds += "amountMax" to value
                }
            }
        }
        for (match in state.take(suffixAmount)) {
            val value = Money.parseCents(match.groupValues[1]) ?: return false
            val key = if (match.groupValues[2] == "以上") "amountMin" else "amountMax"
            bounds += key to value
        }
        if (bounds.any { it.second !in 0..Money.MAX_CENTS } || bounds.map { it.first }.distinct().size != bounds.size) return false
        val values = bounds.toMap()
        if ((values["amountMin"] ?: 0L) > (values["amountMax"] ?: Money.MAX_CENTS)) return false
        state.args.putAll(values)
        return true
    }

    private fun untypedSubject(state: Question, residue: String): Boolean {
        // Exact local directory resolution is required before querying with an untyped label.
        if (state.args.keys.any { it in SUBJECT_KEYS } || !subjectLabel.matches(residue) || unsupportedScope.containsMatchIn(residue)) return false
        if (residue !in state.original || Regex(" {2,}").containsMatchIn(residue) || residue in setOf("我", "你", "小拾", "我们")) return false
        state.args["_subject"] = residue
        return true
    }

    private fun dateText(raw: String): String? {
        val parts = Regex("[0-9]+").findAll(normalize(raw)).map { it.value.toInt() }.toList()
        return runCatching {
            if (parts.size == 3) {
                require(parts[0] in 1800..2100)
                LocalDate.of(parts[0], parts[1], parts[2]).toString()
            } else {
                MonthDay.of(parts[0], parts[1]).toString().removePrefix("--")
            }
        }.getOrNull()
    }

    private fun readNumber(raw: String): Int? {
        normalize(raw).toIntOrNull()?.let { return it }
        val digits = "零一二三四五六七八九"
        val number = raw.replace('两', '二').replace('〇', '零')
        if (!Regex("(?:[一二三四五六七八九]百(?:零[一二三四五六七八九]|[一二三四五六七八九]十[一二三四五六七八九]?)?|[一二三四五六七八九]?十[一二三四五六七八九]?|[零一二三四五六七八九])").matches(number)) return null
        val hundreds = if ('百' in number) digits.indexOf(number.first()) * 100 else 0
        val belowHundred = number.substringAfter('百').removePrefix("零")
        val tens = if ('十' in belowHundred) (belowHundred.substringBefore('十').firstOrNull()?.let(digits::indexOf) ?: 1) * 10 else 0
        val units = belowHundred.substringAfter('十').lastOrNull()?.let(digits::indexOf) ?: 0
        return hundreds + tens + units
    }

    private fun alternatives(values: Iterable<String>): Regex =
        Regex(values.sortedByDescending(String::length).joinToString("|", "(?:", ")", transform = Regex::escape))

    private fun capturedName(match: MatchResult): String = match.groupValues.drop(1).firstOrNull(String::isNotEmpty).orEmpty().trim()

    private class Question(val original: String) {
        var remaining = original
            private set
        val args = linkedMapOf<String, Any?>()
        var spendingCue = false
        var incomeCue = false
        var inheritComparison = false

        fun take(pattern: Regex): List<MatchResult> = pattern.findAll(remaining).toList().also { matches ->
            matches.forEach { clear(it.range) }
        }

        fun clear(range: IntRange) {
            remaining = remaining.replaceRange(range, " ".repeat(range.last - range.first + 1))
        }

        fun clearTrailingConnector(before: Int) {
            val connector = connectToBase.find(remaining.substring(0, before)) ?: return
            clear(connector.range)
        }

        fun setName(key: String, values: List<String>): Boolean {
            if (values.isEmpty()) return true
            if (values.size > 1 || key in args || values.single().isBlank()) return false
            args[key] = values.single()
            return true
        }
    }

    private val SUBJECT_KEYS = setOf("category", "merchant", "account", "keyword", "_subject")
}
