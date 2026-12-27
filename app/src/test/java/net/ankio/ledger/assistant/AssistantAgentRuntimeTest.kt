package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AssistantAgentRuntimeTest {
    @Test fun toolDeclarationsIncludeSevenReadOnlyToolsIncludingAccounts() {
        val names = AssistantTools.declarations().map { it.name }
        assertEquals(
            listOf(
                "ledger_summary",
                "ledger_breakdown",
                "ledger_compare",
                "ledger_trend",
                "ledger_list",
                "ledger_insight",
                "ledger_accounts",
            ),
            names,
        )
        assertTrue(validToolArguments("ledger_accounts", emptyMap()))
        assertTrue(validToolArguments("ledger_accounts", mapOf("account" to "微信零钱")))
        assertFalse(validToolArguments("ledger_accounts", mapOf("unknown" to "x")))
    }

    @Test fun outboundToolPayloadsPreserveFinancialDetailsAndRedactRealPersonNames() {
        val redactor = AssistantPrivacyRedactor()

        val breakdown = JSONObject()
            .put("kind", "breakdown")
            .put("from", "2026-12-01").put("through", "2026-12-27")
            .put("direction", "EXPENSE").put("groupBy", "merchant")
            .put(
                "rows",
                JSONArray()
                    .put(JSONObject().put("name", "瑞幸咖啡").put("amount", 12800L).put("count", 6))
                    .put(JSONObject().put("name", "微信转账-张三").put("amount", 50000L).put("count", 2)),
            )
        val breakdownOut = AssistantOutbound.toolPayload("ledger_breakdown", "ok", breakdown, redactor)
        val breakdownJson = JSONObject(breakdownOut).toString()
        assertTrue(breakdownJson.contains("瑞幸咖啡"))
        assertTrue(breakdownJson.contains("128.00"))
        assertTrue(breakdownJson.contains("微信转账-个人联系人#1"))
        assertFalse(breakdownJson.contains("张三"))

        val listCard = JSONObject()
            .put("kind", "list").put("from", "2026-12-01").put("through", "2026-12-27").put("hasMore", false)
            .put(
                "rows",
                JSONArray().put(
                    JSONObject()
                        .put("merchant", "转账给张三")
                        .put("category", "人情往来")
                        .put("note", "还李四饭钱 13812345678")
                        .put("amount", 8850L)
                        .put("direction", "EXPENSE")
                        .put("occurredAt", 1798243200000L)
                        .put("state", "POSTED"),
                ),
            )
        val listOut = AssistantOutbound.toolPayload("ledger_list", "ok", listCard, redactor)
        val listJson = JSONObject(listOut).toString()
        assertTrue(listJson.contains("人情往来"))
        assertTrue(listJson.contains("88.50"))
        assertTrue(listJson.contains("转账给个人联系人#1"))
        assertTrue(listJson.contains("还个人联系人#2饭钱"))
        assertTrue(listJson.contains("[手机号]"))
        assertFalse(listJson.contains("张三"))
        assertFalse(listJson.contains("李四"))
        assertFalse(listJson.contains("13812345678"))

        val accountsCard = JSONObject()
            .put("kind", "accounts")
            .put("totalAssets", 1500000L)
            .put("totalLiabilities", 200000L)
            .put("netWorth", 1300000L)
            .put(
                "accounts",
                JSONArray().put(
                    JSONObject()
                        .put("name", "招商银行6222021234567890123")
                        .put("type", "ASSET")
                        .put("amountCents", 1500000L)
                        .put("includedInAssets", true),
                ),
            )
        val accountsOut = AssistantOutbound.toolPayload("ledger_accounts", "ok", accountsCard, redactor)
        val accountsJson = JSONObject(accountsOut).toString()
        assertTrue(accountsJson.contains("13000.00"))
        assertTrue(accountsJson.contains("招商银行[银行卡号]"))
        assertFalse(accountsJson.contains("6222021234567890123"))

        val budgetCard = JSONObject()
            .put("kind", "insight").put("insightKind", "budget").put("title", "月度预算")
            .put("from", "2026-12-01").put("through", "2026-12-27")
            .put("explanation", "本月已花 2100.00 元，预算剩余 900.00 元。")
            .put(
                "sections",
                JSONArray().put(
                    JSONObject().put("title", "预算执行").put(
                        "rows",
                        JSONArray().put(JSONObject().put("label", "剩余预算").put("value", "900.00 元")),
                    ),
                ),
            )
        val budgetOut = AssistantOutbound.toolPayload("ledger_insight", "ok", budgetCard, redactor)
        val budgetJson = JSONObject(budgetOut).toString()
        assertTrue(budgetJson.contains("2100.00"))
        assertTrue(budgetJson.contains("900.00"))
    }

    @Test fun agentInstructionIncludesDateAndSupportsBothToolAndChatModes() {
        val withTools = AssistantPrompt.agentInstruction(LocalDate.of(2026, 12, 27), allowDataTools = true)
        assertTrue(withTools.contains("2026-12-27"))
        assertTrue(withTools.contains("ledger_accounts"))
        assertTrue(withTools.contains("ledger_breakdown"))

        val chatOnly = AssistantPrompt.agentInstruction(LocalDate.of(2026, 12, 27), allowDataTools = false)
        assertTrue(chatOnly.contains("2026-12-27"))
        assertTrue(chatOnly.contains("AI 中心"))
        assertFalse(chatOnly.contains("ledger_accounts"))
    }

    @Test fun assistantModelSendsToolsAndParsesFreeFormAnalysisWithoutLocalOverwrite() = runBlocking {
        val capturedBodies = mutableListOf<JSONObject>()
        val transport = object : AssistantTransport {
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                capturedBodies += body
                return JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject()
                                .put("role", "assistant")
                                .put(
                                    "content",
                                    "### 本月消费体检\n\n- **总支出**：¥1,850.00\n- **主要建议**：咖啡与外卖占比偏高，下周可以试着自己做两顿晚餐哦~",
                                ),
                        ),
                    ),
                )
            }
        }
        val model = AssistantModel(
            transport = transport,
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "deepseek-chat",
            declarations = AssistantTools.declarations(),
        )
        val request = LlmRequest(
            model = model,
            contents = listOf(Content(role = "user", parts = listOf(Part(text = "我最近花钱是不是太冲动了？")))),
            config = GenerateContentConfig(
                systemInstruction = Content(
                    role = "system",
                    parts = listOf(Part(text = AssistantPrompt.agentInstruction(LocalDate.of(2026, 12, 27), true))),
                ),
            ),
        )
        val responses = model.generateContent(request, stream = false).toList()
        assertEquals(1, responses.size)
        val replyText = responses.single().content?.parts?.firstOrNull()?.text.orEmpty()
        assertTrue(replyText.contains("### 本月消费体检"))
        assertTrue(replyText.contains("咖啡与外卖占比偏高"))
        assertEquals(7, capturedBodies.single().getJSONArray("tools").length())
    }

    @Test fun deliveredConversationRedactsHistoryForMultiTurnContext() {
        val session = JSONObject().put(
            "turns",
            JSONArray().put(
                JSONObject()
                    .put("state", "completed")
                    .put("question", "我给张三转了多少")
                    .put("explanation", "本月向张三转账 500 元，联系 13812345678。")
                    .put(
                        "delivery",
                        JSONObject().put("destinationId", "dest-1").put("originalQuestionDelivered", true),
                    ),
            ),
        )
        val redactor = AssistantPrivacyRedactor()
        val conv = deliveredConversation(session, "dest-1", redactor)
        assertEquals(1, conv.size)
        val prompt = replayConversation(conv, "帮我看看有没有必要减少这类支出")
        assertFalse(prompt.contains("张三"))
        assertFalse(prompt.contains("13812345678"))
        assertTrue(prompt.contains("个人联系人#1"))
        assertTrue(prompt.contains("[手机号]"))
        assertTrue(prompt.endsWith("帮我看看有没有必要减少这类支出"))
    }
}
