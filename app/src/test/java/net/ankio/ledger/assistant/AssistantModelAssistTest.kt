package net.ankio.ledger.assistant

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AssistantModelAssistTest {
    private val access = AssistantModelAccess("https://assistant.invalid/v1/", "private-key", "test-model", true)

    @Test fun `interpret accepts only a complete validated proposal`() = runBlocking {
        val valid = """{"kind":"intent","tool":"ledger_summary","arguments":{"period":"today","direction":"expense"}}"""
        val invalid = listOf(
            "```json\n$valid\n```",
            "$valid {}",
            valid.replace("\"kind\":", "\"kind\":\"clarify\",\"kind\":"),
            valid.replace("\"period\":", "\"period\":\"yesterday\",\"period\":"),
            valid.replace("\"today\"", "null"),
            valid.replace("\"today\"", "'today'"),
            valid.replace("\"direction\":\"expense\"", "\"days\":2"),
            valid.replace("\"direction\":\"expense\"", "\"accountUid\":\"secret\""),
            valid.replace("\"direction\":\"expense\"", "\"days\":2.0"),
            valid.replace("ledger_summary", "ledger_write"),
            """{"kind":"intent","tool":"ledger_summary","arguments":{}}""",
            """{"kind":"intent","tool":"ledger_summary","arguments":{"from":"2026-12-01"}}""",
        )
        var response = valid
        val assist = model { response }
        assertEquals(ModelProposal.Query("ledger_summary", mapOf("period" to "today", "direction" to "expense")),
            assist.interpret(access, "今天出去的款项合起来有多少？"))
        for (rejected in invalid) {
            response = rejected
            assertNull(rejected, assist.interpret(access, "今天出去的款项合起来有多少？"))
        }
    }

    @Test fun `interpret preserves safe chat and clarification`() = runBlocking {
        var response = """{"kind":"chat","text":"小拾是二次元账房少女。你今天花了99元。"}"""
        val assist = model { response }
        assertEquals(ModelProposal.Chat("小拾是二次元账房少女。"), assist.interpret(access, "你是谁？"))
        response = """{"kind":"clarify","message":"你想看哪段时间？"}"""
        assertEquals(ModelProposal.Clarify("你想看哪段时间？"), assist.interpret(access, "帮我看一眼？"))
    }

    @Test fun `explanation projects anonymous evidence and renders only verified claims`() = runBlocking {
        val assist = model { body ->
            val outbound = body.toString()
            for (privateValue in listOf("PRIVATE_CATEGORY", "PRIVATE_ACCOUNT", "PRIVATE_NOTE", "PRIVATE_RECORD")) {
                assertFalse(outbound, privateValue in outbound)
            }
            val facts = facts(body)
            val change = reference(facts, "expense_change")
            val category = reference(facts, "category_change")
            reply(
                JSONObject().put("type", "voice").put("text", "小拾陪你一起看看。这个月多花999元。都是因为油价上涨。"),
                fact(change, "expense_change"), fact(category, "category_change"),
                JSONObject().put("type", "suggestion").put("basedOn", category).put("action", "review_group"),
            )
        }
        val reply = requireNotNull(assist.explain(access, "请仔细解读这个月的变化。", listOf(report())))
        assertTrue(reply, "小拾陪你一起看看。" in reply)
        assertTrue(reply, "2026-12-01 至 2026-12-07" in reply)
        assertTrue(reply, "250 元" in reply)
        assertTrue(reply, "PRIVATE_CATEGORY" in reply && "180 元" in reply)
        assertTrue(reply, "增加的支出集中在哪几天" in reply)
        assertFalse(reply, "999" in reply || "油价" in reply)
    }

    @Test fun `explanation rejects stale references wrong renderings and unsupported suggestions`() = runBlocking {
        var previous = ""
        var index = 0
        val assist = model { body ->
            val change = reference(facts(body), "expense_change")
            val category = reference(facts(body), "category_change")
            when (index++) {
                0 -> { previous = change; reply(fact(change, "expense_change")) }
                1 -> { assertNotEquals(previous, change); reply(fact(previous, "expense_change")) }
                2 -> reply(fact(change, "income_change"))
                3 -> reply(fact(category, "category_change"))
                4 -> reply(fact(change, "expense_change"), fact(change, "expense_change"))
                5 -> reply(fact(change, "expense_change"), JSONObject().put("type", "suggestion")
                    .put("basedOn", category).put("action", "review_group"))
                else -> reply(fact(change, "expense_change"), fact(category, "category_change"),
                    JSONObject().put("type", "suggestion").put("basedOn", category).put("action", "cancel_payment"))
            }
        }
        val cards = listOf(report())
        assertTrue(requireNotNull(assist.explain(access, "请解读这个月的支出变化。", cards)).contains("250 元"))
        repeat(6) { assertNull(assist.explain(access, "请解读这个月的支出变化。", cards)) }
    }

    @Test fun `explanation keeps group references with their own comparison period`() = runBlocking {
        val first = report()
        val second = report().apply {
            put("from", "2026-11-15").put("through", "2026-11-21")
            getJSONObject("detail").put("from", "2026-11-15").put("through", "2026-11-21")
        }
        val assist = model { body ->
            val facts = facts(body)
            reply(fact(facts.getJSONObject(0).getString("ref"), "expense_change"),
                fact(facts.getJSONObject(2).getString("ref"), "expense_change"),
                fact(facts.getJSONObject(1).getString("ref"), "category_change"))
        }
        assertNull(assist.explain(access, "请解释两段时间的变化。", listOf(first, second)))
    }

    @Test fun `explanation sends nothing without permission or eligible evidence`() = runBlocking {
        val assist = model { error("unexpected request") }
        assertNull(assist.explain(access.copy(canSendSummary = false), "请解读。", listOf(report())))
        assertNull(assist.explain(access, "请解读。", listOf(JSONObject().put("kind", "list"))))
        val inconsistent = report().apply { getJSONObject("detail").put("direction", "INCOME") }
        assertNull(assist.explain(access, "请解读。", listOf(inconsistent)))
    }

    @Test fun `interpret propagates transport failure`() = runBlocking {
        val expected = IOException("disconnected")
        val assist = model { throw expected }
        val failure = runCatching { assist.interpret(access, "可以帮我查账吗？") }.exceptionOrNull()
        assertTrue(failure === expected)
    }

    private fun model(complete: (JSONObject) -> String) = AssistantModelAssist(object : AssistantTransport {
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            assertEquals("https://assistant.invalid/v1/chat/completions", url)
            assertEquals("private-key", apiKey)
            assertEquals("test-model", body.getString("model"))
            assertFalse(body.getBoolean("stream"))
            assertFalse(body.has("tools"))
            assertFalse("private-key" in body.toString())
            return JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("role", "assistant").put("content", complete(body)))))
        }
    })

    private fun report() = JSONObject("""{
        "kind":"report", "direction":"EXPENSE", "from":"2026-12-01", "through":"2026-12-07",
        "current":125000, "base":100000, "delta":25000,
        "basePeriods":[{"from":"2026-11-01","through":"2026-11-07"},
                       {"from":"2026-10-01","through":"2026-10-07"},
                       {"from":"2026-09-01","through":"2026-09-07"}],
        "filters":[{"label":"账户","value":"PRIVATE_ACCOUNT"}],
        "detail":{"from":"2026-12-01","through":"2026-12-07","direction":"EXPENSE",
                  "note":"PRIVATE_NOTE", "accountUid":"PRIVATE_ACCOUNT"},
        "rows":[{"name":"PRIVATE_CATEGORY","amount":48000,"count":4,"delta":18000,"uid":"PRIVATE_RECORD"}]
    }""")

    private fun facts(body: JSONObject): JSONArray = JSONObject(body.getJSONArray("messages").getJSONObject(1)
        .getString("content")).getJSONArray("facts")

    private fun reference(facts: JSONArray, render: String): String = (0 until facts.length())
        .map(facts::getJSONObject).single { it.getString("render") == render }.getString("ref")

    private fun fact(ref: String, render: String) = JSONObject().put("type", "fact").put("ref", ref).put("render", render)

    private fun reply(vararg segments: JSONObject) = JSONObject().put("kind", "reply")
        .put("segments", JSONArray(segments.toList())).toString()
}
