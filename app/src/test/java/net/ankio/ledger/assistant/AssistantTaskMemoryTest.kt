package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantTaskMemoryTest {
    @Test fun acceptingOnlyUsesTheLatestOfferFromThisProcessAndRevision() {
        val memory = AssistantTaskMemory()
        val plan = LocalQuery("ledger_insight", mapOf("kind" to "attribution", "keyword" to "外卖", "tags" to listOf("标签")))
        val offer = memory.remember(plan, 7L, "对比外卖支出", 100L)
        val turns = JSONArray().put(JSONObject().put("state", "completed").put("pendingAction", offer))
        val session = JSONObject().put("turns", turns)
        assertEquals(plan, memory.accepted(session, "那你帮我看看。", 7L, 101L))
        assertNull(memory.accepted(session, "不要查", 7L, 101L))
        assertNull(memory.accepted(session, "继续", 8L, 101L))
        assertNull(memory.accepted(session, "继续", 7L, 600_100L))
        assertNull(AssistantTaskMemory().accepted(session, "继续", 7L, 101L))
        turns.put(JSONObject().put("state", "running"))
        assertNull(memory.accepted(session, "继续", 7L, 101L))
    }

    @Test fun idleChatKeepsConfirmedScopeButExplicitResetStopsIt() {
        val carry = JSONObject().put("category", "餐饮")
        val turns = JSONArray().put(JSONObject().put("state", "completed").put("status", "ok").put("carry", carry))
            .put(JSONObject().put("state", "completed").put("status", "ok").put("question", "你好"))
        val session = JSONObject().put("turns", turns)
        assertEquals("餐饮", previousLedgerTask(session)?.getString("category"))
        turns.put(JSONObject().put("state", "completed").put("resetScope", true))
        turns.put(JSONObject().put("state", "failed"))
        assertNull(previousLedgerTask(session))
    }
}
