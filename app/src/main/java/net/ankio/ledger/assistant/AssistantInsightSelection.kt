package net.ankio.ledger.assistant

import org.json.JSONObject

/** A report button selects a saved local row. Never trust a category supplied by the WebView. */
internal fun resolveInsightSelection(session: JSONObject, input: JSONObject, question: String): InsightSelection? {
    if (input.length() != 5) return null
    val turn = session.optJSONArray("turns")?.optJSONObject(input.opt("turnIndex") as? Int ?: return null) ?: return null
    if (turn.optString("state") != "completed" || turn.optString("status") != "ok") return null
    val card = turn.optJSONArray("cards")?.optJSONObject(input.opt("cardIndex") as? Int ?: return null) ?: return null
    if (card.optString("kind") != "insight" || card.optInt("schemaVersion") != 1 ||
        card.optString("insightKind") != "attribution") return null
    val section = card.optJSONArray("sections")?.optJSONObject(input.opt("sectionIndex") as? Int ?: return null) ?: return null
    val row = section.optJSONArray("rows")?.optJSONObject(input.opt("rowIndex") as? Int ?: return null) ?: return null
    val category = (row.opt("category") as? String)?.takeIf { it.isNotBlank() } ?: return null
    val carry = card.optJSONObject("detail")?.optJSONObject("carry") ?: return null
    val only = when (input.optString("action")) {
        "only" -> if (question == "只看这个分类") true else return null
        "exclude" -> if (question == "排除这项再算") false else return null
        else -> return null
    }
    return InsightSelection(carry, category, row.optJSONArray("periods") ?: return null, only)
}

internal class InsightSelection(
    val carry: JSONObject,
    private val category: String,
    private val periods: org.json.JSONArray,
    private val only: Boolean,
) {
    fun run(query: AssistantQueryService): JSONObject {
        val stale = JSONObject().put("status", "unavailable").put("message", "账本已更新，请重新分析")
        if (periods.length() !in setOf(2, 4)) return stale
        for (i in 0 until periods.length()) {
            val side = periods.getJSONObject(i)
            val now = query.reportRecords(side.getJSONObject("detail"), category, 0, 0)
            if (now.optLong("amount", -1) != side.getLong("amount") || now.optLong("count", -1) != side.getLong("count")) return stale
        }
        val scope = JSONObject(carry.toString())
        if (only) {
            if (scope.optString("category").isBlank()) scope.put("category", category)
        } else {
            if (!scope.isNull("excludedCategory")) return JSONObject().put("status", "unsupported")
                .put("message", "当前已排除一个分类，请回到原报告重新选择。")
            scope.put("excludedCategory", category)
        }
        return query.execute("ledger_insight", JSONObject().put("kind", "attribution"), scope)
    }
}
