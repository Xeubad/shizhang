package net.ankio.ledger.assistant

/** 先看本轮有没有查账请求。旧会话里有筛选条件，不代表这句话也需要打开账本。 */
internal object AssistantConversation {
    private val feeling = Regex("心情|压力|有点累|好累|太累|累了|疲惫|忍不住|焦虑|沮丧|伤心|失落|难过|委屈|烦躁|开心|郁闷|崩溃|安慰|抱抱|难受|好烦|好慌|内疚|自责|心疼|倾诉|后悔|总是点|总点|老点")
    private val decline = Regex("(别|不要|不用|不想|先不|不需要)(帮我|给我|再)?(查|看账|算账|分析)|只想聊")
    private val identity = Regex("你是谁|你叫|介绍.*自己|怎么称呼|你的性格|你能做什么|你会查账吗")
    private val generalAdvice = Regex("怎么(做|定|制定|规划|设置)预算|如何(做|定|制定|规划|设置)预算|教我|什么是|是什么意思|怎么记账|怎么省钱")
    private val explicitRequest = Regex(
        "查一下|查查|帮我查|帮我算|帮我看|给我看|算一下|列出|统计一下|查账单|多少钱|花这么多|花那么多|买得多|单次更贵|客单价|有几次|分析.{0,8}(消费|支出|账单|花销|开销)|" +
            "(花|付|收入|支出|开销|预算|结余|余额|还剩|消费|外卖|餐饮|账单|记了).{0,10}(多少|几笔|几次|贵了|多了吗|超了|最多|够吗)|" +
            "(那|换成|再看)(昨天|上周|上个月|上月|去年|本月|这个月)|再查一次|和上月比|和上个月比|排除这项|只看这个分类",
    )
    private val ledgerTopic = Regex(
        "账单|查账|明细|流水|收入|支出|开销|预算|结余|余额|还剩|消费|花销|花了|花多|花费|花得|订阅|扣费|扣款|" +
            "记了|几笔|这笔|那笔|重复|记重|异常大额|排行|报销|退款|分类|商户|餐饮|交通|外卖|咖啡|房租|走势|同期|按月|按周|" +
            "(本月|这月|这个月|上个月|今天|昨天|最近|上周).{0,8}(吃了|买了|喝了|比|多少钱)|[上这本下](个?月|周|年)呢|和上周比",
    )
    private val chatCue = Regex("聊天|聊聊|聊会|陪我|说说话|能不能陪|谢谢|辛苦了|你会不会|你会查账|你能查账吗|打个招呼|今天过得怎么样")
    private val shortFollowUp = Regex("(?:那|换成|改成|只看|不算|除了|排除|再查|再算|去掉|算上).{1,22}|.{1,12}呢[?？]?")

    fun isChat(question: String, hasScope: Boolean = false): Boolean {
        val text = question.trim()
        if (decline.containsMatchIn(text)) return true
        if (explicitRequest.containsMatchIn(text)) return false
        if (feeling.containsMatchIn(text) || identity.containsMatchIn(text) ||
            generalAdvice.containsMatchIn(text) || chatCue.containsMatchIn(text)) return true
        if (ledgerTopic.containsMatchIn(text)) return false
        return !hasScope || !shortFollowUp.matches(text) || text in setOf("你呢", "你呢？", "你呢?")
    }

    fun localReply(question: String): String = when {
        feeling.containsMatchIn(question) -> "小拾在呢。你可以慢慢说，不用急着翻账本。"
        identity.containsMatchIn(question) -> "我是小拾，拾账里的账房少女。能陪你查账，也能陪你聊聊天。"
        else -> "你好呀，账本主人！小拾在呢～"
    }

    fun unavailable(question: String, cause: Throwable?): AssistantResult {
        val message = when (cause) {
            is AssistantHttpException -> when (cause.code) {
                401, 403 -> "模型服务拒绝了请求，请在 AI 设置里检查密钥。"
                429 -> "模型服务有点忙，等一会儿再试吧。"
                else -> "暂时连不上模型服务，稍后再试吧。"
            }
            is AssistantProtocolException -> "模型没有返回可用的文字，稍后再试吧。"
            else -> "暂时连不上模型服务，稍后再试吧。"
        }
        return AssistantResult("failed", explanation = localReply(question), error = message, detail = "ChatUnavailable")
    }
}
