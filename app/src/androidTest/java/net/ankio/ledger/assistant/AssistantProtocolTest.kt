package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantProtocolTest {
    private fun tool(args: Any?, id: String? = "call_1", name: String = "ledger_summary", index: Int = 0) =
        JSONObject().put("index", index).put("id", id).put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args))

    private fun response(stream: Boolean, vararg calls: JSONObject): JSONObject {
        val message = JSONObject().put("tool_calls", JSONArray(calls.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put(if (stream) "delta" else "message", message)))
    }

    private fun decode(stream: Boolean, vararg calls: JSONObject) = if (stream) {
        val drafts = mutableMapOf<Int, AssistantOutbound.FunctionCallDraft>()
        AssistantOutbound.accumulate(response(true, *calls), drafts)
        AssistantOutbound.response("", drafts.values.map { it.toCall() })
    } else AssistantOutbound.response(response(false, *calls))

    @Test fun malformedArgumentsNeverBecomeAnEmptyQuery() {
        for (stream in listOf(false, true)) {
            val empty = decode(stream, tool("{}")).content!!.parts.single().functionCall!!
            assertTrue(empty.args.isEmpty())
            for (bad in listOf(null, JSONObject.NULL, JSONObject(), "", "{", "[]", "{}{}", "{days:1}", """{"days":1,"days":2}""")) {
                val invalid = decode(stream, tool(bad)).content!!.parts.single().functionCall!!
                assertEquals("call_1", invalid.id)
                assertFalse("stream=$stream bad=$bad", invalid.args.isEmpty())
                assertFalse(validToolArguments(invalid.name, invalid.args))
            }
        }
    }

    @Test fun missingAndConflictingIdsAbortTheEntireBatch() {
        for (stream in listOf(false, true)) {
            for (id in listOf(null, "", " ", "call_1")) {
                val error = runCatching { decode(stream, tool("{}"), tool("{}", id, index = 1)) }.exceptionOrNull()
                assertTrue("stream=$stream id=$id", error is AssistantProtocolException)
            }
        }
    }

    @Test fun splitArgumentsKeepTheirTypesAndCannotChangeCallId() {
        val drafts = mutableMapOf<Int, AssistantOutbound.FunctionCallDraft>()
        AssistantOutbound.accumulate(response(true, tool("{\"exclude\":[\"交")), drafts)
        AssistantOutbound.accumulate(response(true, tool("通\"],\"days\":7}", id = null)), drafts)
        val call = drafts.getValue(0).toCall()
        assertEquals(listOf("交通"), call.args["exclude"])
        assertEquals(7L, call.args["days"])
        assertTrue(validToolArguments(call.name, call.args))
        val conflict = runCatching { AssistantOutbound.accumulate(response(true, tool("{}", "call_2")), drafts) }
        assertTrue(conflict.exceptionOrNull() is AssistantProtocolException)
    }

    @Test fun invalidFieldsDatesAndUnsupportedKindsAreRejectedBeforeQuery() {
        for (stream in listOf(false, true)) {
            val unknown = decode(stream, tool("{}", name = "ledger_write")).content!!.parts.single().functionCall!!
            assertEquals("call_1", unknown.id)
            assertFalse(validToolArguments(unknown.name, unknown.args))
        }
        for (invalid in listOf(
            mapOf("period" to "bogus"), mapOf("direction" to "other"), mapOf("metric" to "invalid"),
            mapOf("from" to "2026-01-01"), mapOf("from" to "2026-02-30", "through" to "2026-03-01"),
            mapOf("from" to "2026-03-01", "through" to "2026-01-01"), mapOf("period" to "today", "days" to 2),
            mapOf("months" to 0), mapOf("days" to "7"), mapOf("amountMin" to 3L, "amountMax" to 2L),
            mapOf("amountMin" to 100_000_000_000L),
            mapOf("tags" to listOf("真实", null)), mapOf("exclude" to true), mapOf("sql" to "SELECT 1"),
        )) assertFalse(invalid.toString(), validToolArguments("ledger_summary", invalid))
        assertTrue(validToolArguments("ledger_summary", emptyMap()))
        assertFalse(validToolArguments("ledger_insight", emptyMap()))
        assertFalse(validToolArguments("ledger_insight", mapOf("kind" to "other")))
        assertFalse(validToolArguments("ledger_insight", mapOf("kind" to "budget", "account" to "A")))
        assertFalse(validToolArguments("ledger_insight", mapOf("kind" to "duplicate", "baseline" to "previous_period")))
        assertFalse(validToolArguments("ledger_insight", mapOf("kind" to "frequency", "baseFrom" to "2026-01-01")))
        assertTrue(validToolArguments("ledger_insight", mapOf("kind" to "frequency", "baseline" to "previous_period")))
        assertFalse(validToolArguments("ledger_compare", mapOf("baseline" to "recent_three_months",
            "baseFrom" to "2026-01-01", "baseThrough" to "2026-02-01")))
    }

    @Test fun emptyStreamFallbackReservesASecondRequestBeforeSending() = runBlocking {
        val events = mutableListOf<String>()
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject) = emptyFlow<JSONObject>().also { events += "stream" }
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                events += "complete"
                return response(false, tool("{}"))
            }
        }
        val model = AssistantModel(transport, "https://example.test", "key", "model", emptyList(), beforeRequest = { events += "reserve" })
        model.generateContent(LlmRequest(), true).single()
        assertEquals(listOf("reserve", "stream", "reserve", "complete"), events)
        events.clear()
        model.generateContent(LlmRequest(), false).single()
        assertEquals(listOf("reserve", "complete"), events)
        events.clear()
        val capped = AssistantModel(transport, "https://example.test", "key", "model", emptyList(), beforeRequest = { check(events.isEmpty()) })
        val blocked = runCatching { capped.generateContent(LlmRequest(), true).single() }
        assertTrue(blocked.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf("stream"), events)
    }

    @Test fun serviceErrorsAreNeverTreatedAsEmptyStreams() = runBlocking {
        var attempts = 0
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject) = flowOf(JSONObject().put("error", "unauthorized"))
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject = error("不应重试")
        }
        val model = AssistantModel(transport, "https://example.test", "key", "model", emptyList(), beforeRequest = { attempts++ })
        val failure = runCatching { model.generateContent(LlmRequest(), true).single() }
        assertTrue(failure.exceptionOrNull() is AssistantServiceException)
        assertEquals(1, attempts)
    }

    @Test fun insightSchemaRequiresOneOfTheSupportedKinds() {
        val declaration = AssistantTools.declarations().single { it.name == "ledger_insight" }
        val schema = AssistantOutbound.function(declaration).getJSONObject("parameters")
        assertEquals("kind", schema.getJSONArray("required").getString(0))
        val kinds = schema.getJSONObject("properties").getJSONObject("kind").getJSONArray("enum")
        assertEquals(setOf("attribution", "frequency", "budget", "forecast", "anomaly", "recurring", "duplicate"),
            (0 until kinds.length()).map { kinds.getString(it) }.toSet())
    }

    private fun replay(payload: Map<String, Any>): JSONObject {
        val part = Part(functionResponse = FunctionResponse(name = "ledger_insight", id = "call_1", response = payload))
        val request = LlmRequest(contents = listOf(Content(role = "function", parts = listOf(part))))
        val body = AssistantOutbound.request("model", request, emptyList())
        val message = body.getJSONArray("messages").getJSONObject(0)
        assertEquals("call_1", message.getString("tool_call_id"))
        return JSONObject(message.getString("content"))
    }

    @Test fun onlyAnonymousInsightTotalsSurviveBothProjections() {
        val rows = JSONArray().apply {
            repeat(4) { put(JSONObject().put("amount", 123 + it).put("name", "秘密商户").put("account", "秘密账户")) }
        }
        val summary = JSONObject().put("kind", "report").put("rows", rows).put("current", 450).put("budget", 85632)
            .put("from", "2026-12-01").put("through", "秘密备注").put("detail", "秘密明细")
        val card = JSONObject().put("kind", "insight").put("summary", summary).put("sections", "秘密证据")
        for (kind in listOf("attribution", "frequency")) {
            card.put("insightKind", kind)
            val payload = AssistantOutbound.toolPayload("ledger_insight", "ok", card)
            val first = JSONObject(payload)
            assertEquals(payload, AssistantOutbound.toolPayload("ledger_insight", "ok", first.getJSONObject("summary")))
            val second = replay(payload)
            for (body in listOf(first, second)) {
                assertFalse(body.toString().contains("秘密"))
                assertFalse(body.toString().contains("85632"))
                val totals = body.getJSONObject("summary").getJSONObject("summary")
                assertEquals(450, totals.getInt("current"))
                assertEquals("2026-12-01", totals.getString("from"))
                assertEquals(3, totals.getJSONArray("rows").length())
                assertEquals(123, totals.getJSONArray("rows").getJSONObject(0).getInt("amount"))
            }
        }
        for (kind in listOf("budget", "forecast", "anomaly", "recurring", "duplicate", "other")) {
            card.put("insightKind", kind)
            assertEquals(mapOf("status" to "ok"), AssistantOutbound.toolPayload("ledger_insight", "ok", card))
            val forged = mapOf("status" to "ok", "summary" to mapOf("kind" to "insight", "insightKind" to kind,
                "summary" to mapOf("kind" to "report", "current" to 85632)))
            assertEquals("""{"status":"ok"}""", replay(forged).toString())
        }
    }
}
