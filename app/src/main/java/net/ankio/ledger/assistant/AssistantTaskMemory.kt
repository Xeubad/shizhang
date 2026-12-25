package net.ankio.ledger.assistant

import org.json.JSONObject
import java.util.UUID

/** 保留已确认的查询条件；闲聊和失败不会覆盖。显式换话题停止向前查找。 */
internal fun previousLedgerTask(session: JSONObject): JSONObject? {
    val turns = session.optJSONArray("turns") ?: return null
    for (i in turns.length() - 1 downTo 0) {
        val turn = turns.optJSONObject(i) ?: continue
        if (turn.optString("state") != "completed") continue
        if (turn.optBoolean("resetScope")) return null
        if (turn.optString("status", "ok") != "ok") continue
        turn.optJSONObject("carry")?.let { return it }
        val cards = turn.optJSONArray("cards") ?: continue
        cards.optJSONObject(cards.length() - 1)?.optJSONObject("detail")?.optJSONObject("carry")?.let { return it }
    }
    return null
}

/** 待确认建议仅存当前进程。源轮次由会话中的最新轮次确定，接受或拒绝便不再可用。 */
internal class AssistantTaskMemory {
    private val process = UUID.randomUUID().toString()

    fun remember(plan: LocalQuery, revision: Long, label: String, now: Long): JSONObject = JSONObject()
        .put("process", process).put("revision", revision.toString()).put("expiresAt", now + 10 * 60_000L)
        .put("label", label).put("question", "那你帮我看看")
        .put("tool", plan.tool).put("args", JSONObject(plan.args))

    fun accepted(session: JSONObject, question: String, revision: Long, now: Long): LocalQuery? {
        if (!accepts(question)) return null
        val turns = session.optJSONArray("turns") ?: return null
        val turn = turns.optJSONObject(turns.length() - 1) ?: return null
        val action = turn.optJSONObject("pendingAction") ?: return null
        if (turn.optString("state") != "completed" || action.optString("process") != process ||
            action.optString("revision") != revision.toString() || action.optLong("expiresAt") <= now) return null
        val args = action.optJSONObject("args") ?: return null
        return LocalQuery(action.getString("tool"), args.keys().asSequence().associateWith { key ->
            when (val value = args.get(key)) {
                is org.json.JSONArray -> (0 until value.length()).map(value::get)
                else -> value
            }
        })
    }

    fun accepts(text: String): Boolean = text.trim().trimEnd('。', '！', '!', '？', '?', '~', '～') in
        setOf("那你帮我看看", "帮我看看", "看看吧", "好", "好呀", "可以", "那就查吧", "继续")

    fun resets(text: String): Boolean = Regex("换个话题|先不查|不查了|别查了|不要查|忘掉刚才|重新开始|不看账了").containsMatchIn(text)
}

internal data class LocalQuery(val tool: String, val args: Map<String, Any?>)

/** 仅在最近的回答有一张归因卡、且分组所在栏目唯一时接受数字指代。 */
internal fun uniqueReportSelection(session: JSONObject, text: String): InsightSelection? {
    val ordinal = Regex("^只看(?:刚才(?:的)?)?第([一二三123])(?:项|组)[。？?！!]*$")
        .matchEntire(text.trim())?.groupValues?.get(1) ?: return null
    val rowIndex = when (ordinal) { "一", "1" -> 0; "二", "2" -> 1; else -> 2 }
    val turns = session.optJSONArray("turns") ?: return null
    val index = turns.length() - 1
    val cards = turns.optJSONObject(index)?.optJSONArray("cards") ?: return null
    if (cards.length() != 1) return null
    val card = cards.optJSONObject(0) ?: return null
    if (card.optString("insightKind") != "attribution") return null
    val sections = card.optJSONArray("sections") ?: return null
    val group = (0 until sections.length()).filter { i -> sections.optJSONObject(i)?.optString("title") == "分类增减" }.singleOrNull() ?: return null
    val args = JSONObject().put("turnIndex", index).put("cardIndex", 0).put("sectionIndex", group).put("rowIndex", rowIndex).put("action", "only")
    return resolveInsightSelection(session, args, "只看这个分类")
}
