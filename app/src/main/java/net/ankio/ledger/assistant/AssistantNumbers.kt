package net.ankio.ledger.assistant

import org.json.JSONObject
import java.math.BigDecimal
import java.text.Normalizer

/** 只有能完整匹配本地事实的金额句才沿用原话。未匹配的事实由查询结果补齐。 */
internal object AssistantNumbers {
    private val boundary = Regex("(?<=[。！？!?；;\\n])")
    private val whitespace = Regex("\\s+")
    private val unsafe = Regex(
        "(?i)://|www\\.|\\[|\\]|<|>|(?:[a-z0-9-]+\\.)+[a-z]{2,}|" +
            "(?:已|帮你|替你|为你|成功|刚刚|我把|我给你).{0,12}(?:删|改|记下|记了|记好|记账|录入|添加|新增|保存|设置|调整|转账|支付|清空|更新|撤销|取消)|" +
            "(?:删除|修改|记账|入账|保存|添加|设置|转账|扣款|记上|记下)(?:完成|成功|好了|了)",
    )
    private val metric = Regex(
        "[¥$%€£]|[\\p{N}零〇一二三四五六七八九十百千万亿两半壹贰叁肆伍陆柒捌玖拾佰仟]+(?:多|余)?(?:元|块|笔|倍|成|万|亿)|" +
            "百分之|翻倍|超支|超预算|持平|上涨|下跌|增长|减少|下降|增加|最多|最少|高于|低于|涨了|降了|多花|少花",
    )
    private val finance = Regex("支出|收入|开销|开支|消费|账单|账本|预算|余额|结余|花费|花了|花掉|花钱|省了|剩余|还剩|入账|到账|存款|买了|付了|付款|扣款|转账|报销|存了|赚了|花得|花的|花在")
    private val assertion = Regex(
        "(?:花了|支出|收入|还剩|余额|预算|结余|入账|到账|消费|开销|付款|省了|存了|赚了|花掉|花费|付了|记了|转账|扣款|买了)" +
            "(?:只|共|总计|一共|是|为|大约|约|超过|合计|了|有|:|达到|高达|接近){0,3}(?:[\\p{N}零〇一二三四五六七八九十百千万亿两半壹贰叁肆伍陆柒捌玖拾佰仟](?!起|下|眼|看|聊|点点))|" +
            "不足|充足|用完|主要|集中|没有|超出|占比|来自|大头|偏高|偏低|变多|变少|稳定|异常|重复|过快|频繁|太多|很少|更高|更低|比上|比昨",
    )
    private val grounding = Regex("(?<!别)(?<!不要)因为|由于|原因|主因|导致|主要|大头|在于|来自|集中|占比|超出|变多|变少|比上|比昨|更高|更低|建议|可以先|不妨|推荐|查看|下方|卡片|查询结果|已完成|多了|少了|买的|去了|去过|常去|光顾|吃了|点了|订了|购入|下单|合计|涨|跌|排名|第一名|最大|最高|最低|最贵|最划算|最便宜|最常|[0-9]")

    private fun plain(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).replace(whitespace, "")
        .replace("小拾", "").replace("二次元", "").replace("元气", "")

    // “可以帮你看看预算有没有超支”在介绍能力，没有断言用户已经超支。
    private val capability = Regex("(?:预算)?(?:有没有|是否|会不会)(?:超支|超预算|重复|异常)")
    private val everydayTime = Regex("[0-9]+(?:分钟|小时|秒钟?)")

    private fun unverified(s: String): Boolean {
        val claim = s.replace(capability, "")
        return unsafe.containsMatchIn(claim) || metric.containsMatchIn(claim) ||
            finance.containsMatchIn(claim) && assertion.containsMatchIn(claim)
    }

    fun withoutUnverifiedClaims(text: String) = text.split(boundary).filterNot { unverified(plain(it)) }.joinToString("").trim()

    private fun money(cents: Long, compact: Boolean = false): String {
        val value = BigDecimal.valueOf(cents, 2)
        return (if (compact) value.stripTrailingZeros() else value).toPlainString() + " 元"
    }

    private data class Evidence(val body: String, val suggestion: String = "")

    fun financialReply(text: String, cards: List<JSONObject>, missingComparison: Boolean = false): String {
        if (cards.isEmpty()) return "小拾还没拿到可以核对的账单。"
        val sentences = text.split(boundary).map(String::trim).filter(String::isNotEmpty)
        val intro = mutableListOf<String>()
        val closing = mutableListOf<String>()
        var foundClaim = false
        for (sentence in sentences) {
            val s = plain(sentence)
            if (unverified(s) || finance.containsMatchIn(s) || grounding.containsMatchIn(s.replace(everydayTime, ""))) {
                foundClaim = true
            } else if (foundClaim) closing += sentence else intro += sentence
        }
        val evidence = cards.map { card ->
            val direction = card.optString("direction").ifBlank { card.optJSONObject("detail")?.optString("direction").orEmpty() }
            val label = if (direction == "INCOME") "收入" else "支出"
            when (card.optString("kind")) {
                "summary" -> summary(card, direction, sentences.takeIf { cards.size == 1 }.orEmpty(), missingComparison)
                "insight" -> insight(card)
                "report", "compare" -> comparison(card, label, missingComparison)
                "breakdown" -> breakdown(card, direction)
                "trend" -> trend(card, direction)
                else -> Evidence("这份统计暂时无法解读，可以重新查一次。")
            }
        }
        return buildString {
            if (intro.isEmpty()) append("小拾帮你核对了。") else append(intro.joinToString(""))
            append(evidence.joinToString("\n") { it.body })
            if (missingComparison) append("基期没有匹配记录，无法比较。可以换个有记录的时间段再比。")
            else append(evidence.firstOrNull { it.suggestion.isNotEmpty() }?.suggestion.orEmpty())
            append(closing.joinToString(""))
        }
    }

    private fun JSONObject.rows(key: String) = optJSONArray(key)?.let { array ->
        List(array.length()) { array.getJSONObject(it) }
    }.orEmpty()

    private fun scope(card: JSONObject): String {
        val labels = card.rows("filters").filter { it.optString("label") != "方向" }.joinToString("，") {
            val value = it.getString("value")
            if (it.getString("label") == "日期") value else "${it.getString("label")}「$value」"
        }
        return if (labels.isBlank()) "" else "$labels，"
    }

    // 整句匹配，不能让同一金额从别的方向、分组或日期借过来。
    private val total = Regex("(?:你|您)?(?:本期|这期|这段时间)?(?:一共|总共|共|合计)?(支出|花了|收入|收到)(?:了|共|合计|为|是|总计)?(-?[0-9]+(?:\\.[0-9]{1,2})?)元(?:[,(]共?([0-9]+)笔\\)?)?[啦呀哦呢]?[。!~]?")

    private fun summary(card: JSONObject, direction: String, sentences: List<String>, compact: Boolean): Evidence {
        val totals = card.getJSONObject("totals")
        val keys = listOf("expense", "income").filter { direction.isBlank() || it.equals(direction, true) }
        val body = keys.joinToString("") { key ->
            val income = key == "income"
            val label = if (income) "收入" else "支出"
            val cents = totals.getLong(key)
            val count = totals.getLong(key + "Count")
            val original = sentences.firstOrNull { sentence ->
                val match = total.matchEntire(Normalizer.normalize(sentence, Normalizer.Form.NFKC).replace(whitespace, ""))
                    ?: return@firstOrNull false
                val (verb, amount, number) = match.destructured
                income == (verb == "收入" || verb == "收到") &&
                    amount.toBigDecimal().compareTo(BigDecimal.valueOf(cents, 2)) == 0 &&
                    (number.isEmpty() || number == count.toString())
            }
            when {
                original == null -> "$label ${money(cents, compact)}（$count 笔）。"
                original.last() in "。！!" -> original
                else -> "$original。"
            }
        }
        val key = keys.maxBy { totals.getLong(it + "Count") }
        val count = totals.getLong(key + "Count")
        val label = if (key == "income") "收入" else "支出"
        val suggestion = when {
            count == 0L -> "可以把日期范围放宽些再查。"
            count == 1L -> "可以核对这笔${label}的日期和金额。"
            key == "income" -> "可以把这 $count 笔收入按来源分开看，确认哪些是固定收入。"
            else -> "想知道钱花在哪儿，可以把这 $count 笔支出按分类排个序。"
        }
        return Evidence(scope(card) + body, suggestion)
    }

    private fun comparison(card: JSONObject, label: String, missing: Boolean): Evidence {
        val report = card.optString("kind") == "report"
        val count = card.optString("metric") == "count"
        fun value(n: Long) = if (count) "$n 笔" else money(n)
        val current = card.getLong("current")
        val lead = "按本地统计，${scope(card)}$label ${value(current)}"
        if (missing) return Evidence("$lead。")
        if (!card.has("base")) return Evidence("$lead。前三个月的账单历史不足，暂时无法比较。", "可以换个有记录的时间段再比。")
        val base = card.getLong("base")
        val period = if (report) "前三个月同期月均" else "基期"
        val delta = card.optLong("delta", current - base)
        val change = when {
            delta > 0 -> "较${period}增加 ${value(delta)}"
            delta < 0 -> "较${period}减少 ${value(-delta)}"
            card.optDouble("ratio", 0.0) != 0.0 -> "和${period}相差不到 1 分"
            else -> "与${period}持平"
        }
        val dates = if (card.has("baseFrom")) "（${card.getString("baseFrom")} 至 ${card.getString("baseThrough")}）" else ""
        val body = "$lead，$change。$period${dates}为 ${value(base)}。"
        val row = card.rows("rows").firstOrNull { delta > 0 && it.optLong("delta") > 0 }
        if (row != null) {
            val category = row.getString("name")
            return Evidence(body + "其中，${category}${label}增加 ${money(row.getLong("delta"))}。",
                "可以先看看${category}的明细，分清哪些是偶尔才有的${label}。")
        }
        return Evidence(body, "想了解差异从哪儿来，可以按分类对照两边的${label}。")
    }

    private fun breakdown(card: JSONObject, direction: String): Evidence {
        val top = card.rows("rows").firstOrNull() ?: return Evidence("这个范围内没有找到可分组的账单。")
        val name = top.getString("name")
        val kind = if (card.optString("groupBy") == "merchant") "商户" else "分类"
        val label = when (direction) {
            "INCOME" -> "收入"
            "EXPENSE" -> "支出"
            else -> "收支合计"
        }
        val count = top.getLong("count")
        return Evidence("${scope(card)}按${kind}看，${label}最高的是「$name」，共 $count 笔，合计 ${money(top.getLong("amount"))}。",
            "可以先核对「$name」的这 $count 笔账单。")
    }

    private fun trend(card: JSONObject, direction: String): Evidence {
        val series = card.rows("series")
        val keys = listOf("expense", "income").filter { direction.isBlank() || it.equals(direction, true) }
        val body = keys.joinToString("") { key ->
            val label = if (key == "income") "收入" else "支出"
            val peak = series.maxByOrNull { it.getLong(key) } ?: return@joinToString ""
            val sum = series.sumOf { it.getLong(key) }
            val highest = if (series.size > 1 && peak.getLong(key) > 0) {
                "，其中${peak.getString("label")}最高，为 ${money(peak.getLong(key))}"
            } else ""
            "${label}合计 ${money(sum)}$highest。"
        }
        val suggestion = if (series.size > 1) "比较各期时，记得看看首尾两期是否覆盖了相同的天数。" else "可以扩大日期范围，再对照不同时间段的金额。"
        return Evidence(scope(card) + body, suggestion)
    }

    // explanation 由 AssistantInsights 在设备上生成。分类增减已有核对建议，避免再叠一条。
    private fun insight(card: JSONObject): Evidence {
        val explanation = card.getString("explanation")
        val first = card.rows("sections").firstOrNull()?.rows("rows")?.firstOrNull()
        val suggestion = when {
            card.optString("reason") == "budget_unset" -> "可以先参考以往整月的支出，再定一个合适的预算。"
            card.optString("reason") == "insufficient_history" -> "可以先补齐对比期的记录再查。"
            card.has("reason") -> ""
            else -> when (card.optString("insightKind")) {
                "budget" -> "可以把当月的固定开销单独列出来，看看还剩多少预算能灵活安排。"
                "forecast" -> if ("估算" in explanation) "可以再对照月底前要付的固定账单，看看估算是否合适。" else ""
                "frequency" -> if ("请结合" in explanation) "" else "可以对照两期的消费天数，看看消费频次有没有变化。"
                "anomaly" -> first?.let { "可以先核对${it.optString("label")}这笔 ${money(it.getLong("amount"))} 的原始凭证。" }.orEmpty()
                "duplicate" -> if (first != null) "可以先对照支付平台的交易单号，确认是否重复。" else ""
                else -> ""
            }
        }
        return Evidence(explanation, suggestion)
    }
}
