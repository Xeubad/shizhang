package net.ankio.ledger.assistant

import org.json.JSONObject

/** 从已经结束的轮次先确定窗口，再核验同一授权目的地。旧记录没有送达凭据。 */
internal fun deliveredHistory(session: JSONObject, destination: String): List<Pair<String, String>> {
    if (destination.isBlank()) return emptyList()
    val turns = session.optJSONArray("turns") ?: return emptyList()
    return (turns.length() - 1 downTo 0).asSequence()
        .mapNotNull(turns::optJSONObject)
        .filter { it.optString("state") == "completed" && (it.opt("question") as? String)?.isNotBlank() == true }
        .take(MAX_HISTORY_TURNS)
        .filter {
            val receipt = it.optJSONObject("delivery")
            receipt?.opt("destinationId") == destination && receipt.opt("originalQuestionDelivered") == true
        }
        .map { it.getString("question") to historyStatus(it.optString("status", "ok")) }
        .toList().asReversed()
}

/** 提取近期已完成且送达同一目的地的问答对，并对历史回答执行本机脱敏与截断。 */
internal fun deliveredConversation(
    session: JSONObject,
    destination: String,
    redactor: AssistantPrivacyRedactor = AssistantPrivacyRedactor(),
): List<Pair<String, String>> {
    if (destination.isBlank()) return emptyList()
    val turns = session.optJSONArray("turns") ?: return emptyList()
    return (turns.length() - 1 downTo 0).asSequence()
        .mapNotNull(turns::optJSONObject)
        .filter { it.optString("state") == "completed" && (it.opt("question") as? String)?.isNotBlank() == true }
        .take(MAX_HISTORY_TURNS)
        .filter {
            val receipt = it.optJSONObject("delivery")
            receipt?.opt("destinationId") == destination && receipt.opt("originalQuestionDelivered") == true
        }
        .map {
            val q = redactor.redactText(it.getString("question"))
            val a = redactor.redactText(it.optString("explanation", ""), maxLength = 320)
            q to a
        }
        .toList().asReversed()
}
