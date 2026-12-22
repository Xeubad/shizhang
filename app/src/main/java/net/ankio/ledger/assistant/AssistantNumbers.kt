package net.ankio.ledger.assistant

import org.json.JSONObject
import java.math.BigDecimal
import java.text.Normalizer

/** 数字出现在某张卡里不能证明它属于回答中的期间、方向或分组。含数值时由本地卡片作答。 */
internal object AssistantNumbers {
    private val numeral = Regex(
        """[\p{N}〇零一二三四五六七八九十百千万亿兆两半壹贰叁肆伍陆柒捌玖拾佰仟萬億兩貳參陸廿卅]|""" +
            """(?i)\b(zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fifteen|eighteen|(?:four|six|seven|nine)teen|(?:twen|thir|for|fif|six|seven|eigh|nine)ty|hundred|thousand|million|billion|half)\b""",
    )

    fun containsNumber(text: String): Boolean = numeral.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFKC))

    // A numeric claim or a qualitative comparison must be bound to its own local evidence.
    private val comparison = Regex("增加|减少|增长|上涨|下降|下跌|持平|超支|超预算|更高|更低|高于|低于|最多|最少|翻倍|上期|去年|上月|本月|昨天|今天")
    fun needsLocalAnswer(text: String) = containsNumber(text.replace("小拾", "")) || comparison.containsMatchIn(text)

    fun localAnswer(cards: Collection<JSONObject>, compact: Boolean = false): String {
        if (cards.isEmpty()) return "未查到可核对的统计，请明确查询范围。"
        val card = cards.singleOrNull() ?: return "请查看以下本地统计。"
        if (card.optString("kind") != "summary") return "请查看以下本地统计。"
        val totals = card.getJSONObject("totals")
        fun line(key: String): String {
            val value = BigDecimal.valueOf(totals.getLong(key), 2)
            val amount = (if (compact) value.stripTrailingZeros() else value).toPlainString()
            return "$amount 元（${totals.getLong(key + "Count")} 笔）"
        }
        val filters = card.getJSONArray("filters")
        val scope = (0 until filters.length()).joinToString(" · ") { i ->
            val filter = filters.getJSONObject(i)
            "${filter.getString("label")}：${filter.getString("value")}"
        }
        val amounts = when (card.getJSONObject("detail").optString("direction")) {
            "INCOME" -> "收入 ${line("income")}"
            "EXPENSE" -> "支出 ${line("expense")}"
            else -> "支出 ${line("expense")}，收入 ${line("income")}"
        }
        return "本地统计（$scope）：$amounts。"
    }
}
