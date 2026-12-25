package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantHistoryPolicyTest {
    @Test fun windowIsTakenBeforeMatchingTheDestination() {
        val turns = JSONArray()
        for ((index, destination) in listOf("A", "A", "", "A", "B", "", "A", "").withIndex()) {
            turns.put(turn("q${index + 1}", destination).put("status", "status is local"))
        }
        val session = JSONObject().put("turns", turns)
        assertEquals(listOf("q4" to "unavailable", "q7" to "unavailable"), deliveredHistory(session, "A"))
        assertEquals(listOf("q5" to "unavailable"), deliveredHistory(session, "B"))
        assertEquals(emptyList<Pair<String, String>>(), deliveredHistory(session, "new-grant"))
    }

    @Test fun noLegacyOrUnconfirmedReceiptIsReplayed() {
        val session = JSONObject().put("turns", JSONArray()
            .put(turn("old", ""))
            .put(turn("timeout", "A").put("state", "failed"))
            .put(turn("interrupted", "A").put("state", "interrupted"))
            .put(turn("rewritten", "A", original = false))
            .put(turn("actual question", "A").put("cards", JSONObject().put("note", "private"))))
        assertEquals(listOf("actual question" to "ok"), deliveredHistory(session, "A"))
    }

    private fun turn(question: String, destination: String, original: Boolean = true): JSONObject = JSONObject()
        .put("state", "completed").put("question", question).apply {
            if (destination.isNotBlank()) put("delivery", JSONObject().put("destinationId", destination)
                .put("originalQuestionDelivered", original))
        }
}
