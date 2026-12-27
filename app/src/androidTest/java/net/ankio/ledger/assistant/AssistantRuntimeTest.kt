package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/**
 * 用合成账本与假传输核对出站字段、文字答案和本地选卡。
 */
@RunWith(AndroidJUnit4::class)
class AssistantRuntimeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun row(day: String, amount: Long, merchant: String, note: String = "", category: String = "餐饮",
                    direction: Direction = Direction.EXPENSE) = LedgerRecord(
        capture = Capture(Source.MANUAL, "runtime-test", "", at(day)),
        bill = ParsedBill(amount, direction, merchant, category, at(day), null, true, "", true),
        state = RecordState.POSTED,
        note = note,
    )

    /** 记录每次请求并按脚本返回响应。 */
    private class FakeTransport(private val script: List<JSONObject>) : AssistantTransport {
        val requests = mutableListOf<JSONObject>()
        private var index = 0
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            requests += JSONObject(body.toString())
            return script.getOrElse(index++) { text("已完成") }
        }

        companion object {
            fun toolCall(name: String, arguments: String, id: String = "call_1") = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().put(JSONObject()
                        .put("id", id).put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", arguments))))))
            )
            fun text(content: String) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", content)))
            )
            /** 一次响应里并行请求多个工具，ADK 会把结果合并进同一条消息。 */
            fun toolCalls(vararg calls: Pair<String, String>) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().apply {
                        calls.forEachIndexed { index, (name, arguments) ->
                            put(JSONObject().put("id", "call_$index").put("type", "function")
                                .put("function", JSONObject().put("name", name).put("arguments", arguments)))
                        }
                    })))
            )
            fun error(message: String) = JSONObject().put("error", JSONObject().put("message", message))
        }
    }

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "runtime-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    /** 明细用本地文字回答，模型只收到固定状态。 */
    @Test
    fun ledgerDetailsStayLocalAndToolReturnsOnlyStatus() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 123456, "秘密商户", "私密备注")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("请查看本地查询结果"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "这个月花了多少",
                onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        // 明细类查询只用文字回答，不再弹卡片。
        assertTrue(cards.isEmpty())
        assertEquals(2, transport.requests.size)

        // 第一次请求：只有用户问句与工具声明。
        val first = transport.requests[0].toString()
        assertTrue("first=$first", first.contains("这个月花了多少"))
        // 人设放在 config.systemInstruction，出站时必须补成 system 消息，否则模型没有规则可用。
        assertTrue("first=$first", first.contains("你是「小拾」"))
        assertFalse("first=$first", first.contains("秘密商户"))
        assertFalse("first=$first", first.contains("私密备注"))
        assertFalse("first=$first", first.contains("123456"))

        val second = transport.requests[1]
        assertFalse(second.toString().contains("123456"))
        assertFalse(second.toString().contains("秘密商户"))
        assertFalse(second.toString().contains("私密备注"))
        val messages = second.getJSONArray("messages")
        val toolContent = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }
            .getString("content")
        assertEquals("{\"status\":\"ok\"}", toolContent)
        assertTrue(result.explanation.contains("秘密商户"))
        assertFalse(result.explanation.contains("私密备注"))
    }

    /** 当查账明细条目较多时，本机应当自动归纳商户，而不是直接列举所有明细。 */
    @Test
    fun ledgerDetailsAreSummarizedWhenTooManyRows() = withStore { store ->
        // 准备 10 笔不同商户的账单，强制触发归纳逻辑
        val records = (1..10).map { i ->
            row("2026-11-02", 1000L * i, "商户$i", category = "餐饮")
        }
        store.merge(records)

        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("请查看查询结果"),
        ))

        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "这个月我吃了什么", // 触发 isContentQuestion
                onCard = {},
            )
        }

        assertEquals("ok", result.status)
        // 验证：结论必须包含归纳逻辑，而不是商户 1 到 10 的简单列表
        // listAnswer 改良后会返回按金额排序的前 3 家商户
        val explanation = result.explanation
        assertTrue("结论未包含归纳提示: $explanation", explanation.contains("商户10") && explanation.contains("主要花在"))
        assertTrue("结论应当包含数量提示: $explanation", explanation.contains("10 笔"))
    }

    /** 工具失败时仅回传固定提示，查询词可能来自本地澄清或继承的条件。 */
    @Test
    fun missingCategoryReturnsHintToModel() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖", category = "餐饮")))
        // 账本里没有「外卖」分类，模型照用户原话传了 category=外卖。
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","category":"外卖"}"""),
            FakeTransport.text("账本里没有外卖分类，改查餐饮"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月外卖花了多少", onCard = {},
            )
        }
        val messages = transport.requests.last().getJSONArray("messages")
        val toolContent = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }
            .getString("content")
        val payload = JSONObject(toolContent)
        assertEquals("invalid_filter", payload.getString("status"))
        assertTrue(payload.getString("message").contains("查询条件"))
        assertFalse(toolContent.contains("外卖"))
        assertFalse(toolContent.contains("合成外卖"))
    }

    /** 内容类问题即使模型调了统计工具，也不向页面交卡片（实测模型会为归纳商户改调 breakdown）。 */
    @Test
    fun contentQuestionSuppressesCards() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "小馆")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"from":"2026-11-01","through":"2026-11-30","groupBy":"merchant"}"""),
            FakeTransport.text("这个月吃了小馆"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月我都吃了什么", onCard = { cards += it },
            )
        }
        assertTrue("cards=$cards", cards.isEmpty())
    }

    /** 花费比较问句包含内容动词时仍展示报告；纯内容问法仍收起卡片。 */
    @Test
    fun spendingComparisonWithContentVerbStillEmitsReport() = withStore { store ->
        store.merge(listOf(
            row("2026-08-02", 1000, "小馆"), row("2026-09-02", 1000, "小馆"),
            row("2026-10-02", 1000, "小馆"), row("2026-11-02", 1500, "小馆"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", """{"period":"this_month","baseline":"recent_three_months"}"""),
            FakeTransport.text("这个月吃饭比以前多\n[[cards:report]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-11-30") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月吃饭花多了吗", onCard = { cards += it },
            )
        }
        assertEquals(1, cards.size)
        assertEquals("report", cards.single().getString("kind"))
    }

    /** 具体金额按本地查询生成，仍保留追问条件。 */
    @Test
    fun amountQuestionUsesLocalSummaryAndKeepsCarry() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖", category = "餐饮/外卖"),
            row("2026-11-02", 2000, "合成咖啡", category = "餐饮/咖啡")))
        assertTrue(store.addCategory(net.ankio.ledger.data.CustomCategory("外卖", Direction.EXPENSE, "餐饮")))
        val args = """{"from":"2026-11-01","through":"2026-11-30","category":"外卖"}"""
        val action = FakeTransport.toolCall("ledger_summary", args).apply {
            getJSONArray("choices").getJSONObject(0).getJSONObject("message").put("content", "马上查查")
        }
        val transport = FakeTransport(listOf(action, FakeTransport.text("这个月外卖花了 10.00 元\n[[cards:trend]]")))
        val cards = mutableListOf<JSONObject>()
        var carry: JSONObject? = null
        val query = AssistantQueryService(store, zone)
        val result = runBlocking {
            AssistantRuntime(query, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月外卖花了多少", onCard = { cards += it }, onCarry = { carry = it },
            )
        }
        assertTrue(result.explanation.contains("支出 10.00 元"))
        assertTrue(result.explanation.contains("餐饮/外卖"))
        assertTrue(cards.single().getBoolean("localFallback"))
        assertEquals("餐饮/外卖", carry?.getString("category"))
        val messages = transport.requests.last().getJSONArray("messages")
        val sent = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
        assertEquals(1000L, sent.getJSONObject("summary").getJSONObject("totals").getLong("expense"))
        val parent = query.execute("ledger_summary", JSONObject(args).put("category", "餐饮"), null)
        assertEquals(3000L, parent.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    @Test fun invalidNumbersRestoreLocalCardEvenWhenModelHidesIt() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成支出"),
            row("2026-11-03", 500, "合成收入甲", direction = Direction.INCOME),
            row("2026-11-04", 501, "合成收入乙", direction = Direction.INCOME),
        ))
        val args = """{"from":"2026-11-01","through":"2026-11-30"}"""
        for (claim in listOf("本期支出 10.01 元，共 2 笔", "上期支出 10.00 元", "支出 999.99",
            "收入 １０００", "支出十万元", "上涨 1%")) {
            val transport = FakeTransport(listOf(FakeTransport.toolCall("ledger_summary", args),
                FakeTransport.text("$claim\n[[cards:none]]")))
            val cards = mutableListOf<JSONObject>()
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    "https://example.invalid/v1", "k", "m", "本月支出", onCard = { cards += it })
            }
            assertFalse(result.explanation.contains(claim))
            assertTrue(result.explanation.contains("支出 10.00 元（1 笔）"))
            assertTrue(result.explanation.contains("收入 10.01 元（2 笔）"))
            assertEquals(1000L, cards.single().getJSONObject("totals").getLong("expense"))
        }
    }

    @Test fun suggestionsUseAlignedLocalExpensesAndExactSources() = withStore { store ->
        store.merge(listOf(
            row("2024-02-12", 300, "合成店", category = "餐饮/早餐"),
            row("2024-03-12", 850, "合成店", category = "餐饮/午餐"),
            row("2024-03-13", 900, "微信支付", category = "交通/公交"),
            row("2024-03-30", 3000, "对齐范围外"),
        ))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2024-03-30") }
        val transport = FakeTransport(emptyList())
        val runtime = AssistantRuntime(query, transport)
        fun slice(month: String, day: Int, amount: Long, count: Int) = JSONObject()
            .put("from", "$month-01").put("through", "$month-$day").put("amountCents", amount).put("count", count)
        val input = JSONObject().put("metric", "expense").put("period", "month").put("reimbursement", "")
            .put("range", slice("2024-03", 30, 4750, 3)).put("current", slice("2024-03", 29, 1750, 2))
            .put("previous", slice("2024-02", 29, 300, 1))
        val result = runtime.localSuggestions(input, 5000)
        assertEquals(5000L, result.getLong("budgetCents"))
        for ((kind, name) in mapOf("merchant" to "合成店", "category" to "交通")) {
            val change = result.getJSONObject(kind)
            assertEquals(name, change.getString("name"))
            for (side in listOf("current", "previous")) {
                val source = change.getJSONObject(side)
                val records = query.reportRecords(source.getJSONObject("detail"), name.takeIf { kind == "category" }, 0, 0)
                assertEquals(source.getLong("amount"), records.getLong("amount"))
                assertEquals(source.getInt("count"), records.getInt("count"))
            }
        }
        input.getJSONObject("current").put("amountCents", 1751)
        assertTrue(runCatching { runtime.localSuggestions(input, 5000) }.isFailure)
        input.getJSONObject("current").put("amountCents", 1750).put("count", 1)
        assertTrue(runCatching { runtime.localSuggestions(input, 5000) }.isFailure)
        assertTrue(transport.requests.isEmpty())
    }

    @Test fun analysisOnlySendsTheApprovedComparison() = withStore { store ->
        val input = JSONObject("""{"consent":true,"metric":"expense","revision":"secret","history":"secret",
            "current":{"from":"2024-03-01","through":"2024-03-29","amountCents":1250,"count":3,"merchant":"secret"},
            "previous":{"from":"2024-02-01","through":"2024-02-29","amountCents":1000,"count":2}}""")
        val answer = """{"currentCents":1250,"previousCents":1000,"currentCount":3,"previousCount":2,"changePercent":25,"focus":"category"}"""
        val transport = FakeTransport(listOf(FakeTransport.text(answer)))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).analyze(
                "https://example.invalid/v1", "k", "m", input)
        }
        assertEquals("category", result.getString("focus"))
        val request = transport.requests.single()
        assertFalse(request.has("tools"))
        assertFalse(request.toString().contains("secret"))
        assertEquals(2, request.getJSONArray("messages").length())
        assertTrue(request.toString().contains("1250"))
    }

    /** 商户有多个匹配时，运行层把候选交给页面，不自己挑一个。 */
    @Test
    fun ambiguousMerchantSurfacesChoice() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "美团外卖"), row("2026-11-03", 2000, "美团酒店")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","merchant":"美团"}"""),
            FakeTransport.text("你要查美团外卖还是美团酒店？"),
        ))
        val choices = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "美团花了多少", onCard = {}, onChoice = { choices += it },
            )
        }
        assertEquals(1, choices.size)
        assertEquals("merchant", choices[0].getString("field"))
        assertEquals(2, choices[0].getJSONArray("candidates").length())
        assertFalse(transport.requests.last().toString().contains("美团外卖"))
        assertFalse(transport.requests.last().toString().contains("美团酒店"))
    }

    /** 历史回放只带问句与状态，不带上一轮的卡片数字。 */
    @Test
    fun replayHistoryExcludesLedgerNumbers() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 987654, "秘密商户")))
        val transport = FakeTransport(listOf(FakeTransport.text("好的")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "那上个月呢",
                history = listOf("这个月花了多少" to "ok"),
                onCard = {},
            )
        }
        val sent = transport.requests.single().toString()
        assertTrue(sent.contains("这个月花了多少"))
        assertTrue(sent.contains("那上个月呢"))
        assertFalse(sent.contains("987654"))
    }

    @Test
    fun confirmationCanRecoverFromAnEmptyComparison() = withStore { store ->
        store.merge(listOf(
            row("2026-12-02", 39900, "合成 AI 订阅"),
            row("2026-12-03", 40000, "合成 AI 服务"),
            row("2026-12-04", 90000, "其他商户"),
        ))
        val carry = JSONObject("""{"from":"2026-12-01","through":"2026-12-20","keyword":"AI","direction":"expense"}""")
        val compare = FakeTransport.toolCall(
            "ledger_compare", """{"baseFrom":"2026-11-01","baseThrough":"2026-11-20"}""",
        )
        val transport = FakeTransport(listOf(
            compare,
            FakeTransport.toolCall("ledger_summary", "{}", id = "call_2"),
            FakeTransport.text("是的，12 月已记账的 AI 支出合计 799 元。\n[[cards:summary]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "所以说我12已经花了快800在ai上？",
                history = listOf("12 月 AI 支出有多少" to "ok"), previous = carry,
                onCard = { cards += it },
            )
        }
        val afterCompare = transport.requests[1].getJSONArray("messages")
        val compareResult = JSONObject(afterCompare.getJSONObject(afterCompare.length() - 1).getString("content"))
        assertEquals("no_match", compareResult.getString("status"))
        assertEquals("ok", result.status)
        assertTrue(result.explanation.contains("799 元"))
        assertTrue(result.explanation.contains("无法比较"))
        assertEquals(79900L, cards.single().getJSONObject("totals").getLong("expense"))
    }

    /** 解释生成失败时，已产出的卡片仍然可用。 */
    @Test
    fun explanationFailureKeepsCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 4500, "商户A")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.error("rate limited"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = { cards += it },
            )
        }
        assertEquals("failed", result.status)
        assertEquals(1, cards.size)
        assertEquals(4500L, cards[0].getJSONObject("totals").getLong("expense"))
    }

    /** 模型尝试写账本时，工具拒绝且账本不变。 */
    @Test
    fun writeAttemptIsRejected() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "商户A")))
        val before = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("没有找到可修改的账单"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "帮我删掉昨天那笔", onCard = {},
            )
        }
        val after = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(before, after)
        // 第一次请求里只有已声明的只读工具，没有写入工具。
        val tools = transport.requests[0].getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(setOf("ledger_summary", "ledger_breakdown", "ledger_compare", "ledger_trend", "ledger_list", "ledger_insight"), names.toSet())
    }

    /** 并行工具调用必须逐个回 tool 消息，缺一条真实模型会认为没查到而反复重试。 */
    @Test
    fun parallelToolCallsEachGetResultMessage() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 6600, "秘密商户")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCalls(
                "ledger_summary" to """{"from":"2026-11-01","through":"2026-11-30"}""",
                "ledger_breakdown" to """{"from":"2026-11-01","through":"2026-11-30","groupBy":"category"}""",
            ),
            FakeTransport.text("已为你查到，结果见下方卡片"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = {},
            )
        }
        val second = transport.requests[1]
        val messages = second.getJSONArray("messages")
        val toolMessages = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        assertEquals(2, toolMessages.size)
        assertEquals(setOf("call_0", "call_1"), toolMessages.map { it.getString("tool_call_id") }.toSet())
        val results = toolMessages.associate { it.getString("tool_call_id") to JSONObject(it.getString("content")) }
        assertTrue(results.values.all { it.getString("status") == "ok" })
        val summary = results.getValue("call_0").getJSONObject("summary")
        assertEquals(6600L, summary.getJSONObject("totals").getLong("expense"))
        val breakdown = results.getValue("call_1").getJSONObject("summary")
        assertEquals("category", breakdown.getString("groupBy"))
        assertEquals(setOf("amount", "count"), breakdown.getJSONArray("rows").getJSONObject(0).keys().asSequence().toSet())
        assertFalse(results.toString().contains("秘密商户"))
        assertFalse(results.toString().contains("餐饮"))
        assertFalse(results.toString().contains("detail"))
    }
    @Test fun duplicateQueriesStopAndPreserveOneEvidenceCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 4500L, "合成商户")))
        val args = """{"from":"2026-11-01","through":"2026-11-30"}"""
        val transport = FakeTransport((1..4).map { FakeTransport.toolCall("ledger_summary", args, "id$it") })
        val cards = mutableListOf<JSONObject>()
        val steps = mutableListOf<AssistantProgress>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.invalid/v1", "k", "m", "本月花了多少", onCard = { cards += it }, onProgress = { steps += it })
        }
        assertEquals(3, transport.requests.size)
        assertEquals(1, cards.size)
        assertEquals(1, steps.count { it.stage == "querying" })
        assertTrue(result.error.contains("重复"))
    }

    @Test fun privateInsightReturnsLocalEvidenceOnly() = withStore { store ->
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_insight", """{"kind":"budget","period":"this_month"}"""),
            FakeTransport.text("你还剩 999999 元。")))
        val query = AssistantQueryService(store, zone).apply {
            budgetSnapshot = { JSONObject().put("monthlyBudgetCents", 1234567).put("alertThreshold", 80).put("categories", JSONObject()) }
        }
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(query, transport).run("https://example.invalid/v1", "k", "m", "这个月预算还剩多少", onCard = { cards += it })
        }
        assertEquals("budget", cards.single().getString("insightKind"))
        assertTrue(result.explanation, cards.single().getString("explanation") in result.explanation)
        assertTrue(result.explanation, "小拾" in result.explanation)
        assertFalse(result.explanation.contains("999999"))
        assertTrue(transport.requests.none { it.toString().contains("1234567") })
    }

    @Test fun selectedCategoryCannotOverrideTheSavedScopeOrLeakItsName() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "甲店"), row("2026-12-02", 3000, "甲店"),
            row("2026-11-03", 2000, "乙店", category = "交通"), row("2026-12-03", 2400, "乙店", category = "交通")))
        val service = AssistantQueryService(store, zone)
        val args = """{"kind":"attribution","from":"2026-12-01","through":"2026-12-15","baseFrom":"2026-11-01","baseThrough":"2026-11-15"}"""
        val card = service.execute("ledger_insight", JSONObject(args)).getJSONObject("card")
        val session = JSONObject().put("turns", org.json.JSONArray().put(JSONObject().put("state", "completed")
            .put("status", "ok").put("cards", org.json.JSONArray().put(card))))
        val input = JSONObject("""{"turnIndex":0,"cardIndex":0,"sectionIndex":1,"rowIndex":0,"action":"exclude"}""")
        fun pick(action: String, question: String) = resolveInsightSelection(session, input.put("action", action), question)
        assertEquals(null, pick("exclude", "只看这个分类"))
        assertEquals(400L, requireNotNull(pick("exclude", "排除这项再算")).run(service)
            .getJSONObject("card").getJSONObject("summary").getLong("delta"))
        val only = requireNotNull(pick("only", "只看这个分类"))
        assertEquals(2000L, only.run(service).getJSONObject("card").getJSONObject("summary").getLong("delta"))
        input.put("category", "交通")
        assertEquals(null, pick("only", "只看这个分类"))
        store.merge(listOf(row("2026-12-04", 5000, "甲店")))
        assertEquals("unavailable", only.run(service).getString("status"))
    }

    @Test fun fabricatedNumbersWithoutAnyQueryAreNeverPresentedAsVerified() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("本月预算还剩 ９９９９ 元，共 2 笔。")))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.invalid/v1", "k", "m", "还剩多少钱", onCard = { error("no evidence") })
        }
        assertTrue(result.explanation.contains("未查到"))
        assertFalse(result.explanation.contains("９９９９"))
    }

    @Test fun differentCategoryBudgetsAreSeparateAndUnsetIsNotMarkedComplete() = withStore { store ->
        store.merge(listOf(row("2026-12-03", 100L, "合成地铁", category = "交通"), row("2026-12-03", 400L, "合成饭店")))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-15") }
        service.budgetSnapshot = { JSONObject().put("categories", JSONObject().put("餐饮", 50000L)) }
        val transport = FakeTransport(listOf(FakeTransport.toolCalls(
            "ledger_insight" to """{"kind":"budget","category":"餐饮"}""",
            "ledger_insight" to """{"kind":"budget","category":"交通"}""",
        ), FakeTransport.text("我查好了")))
        val cards = mutableListOf<JSONObject>()
        val steps = mutableListOf<AssistantProgress>()
        val result = runBlocking {
            AssistantRuntime(service, transport).run("https://example.invalid/v1", "k", "m", "餐饮和交通预算分别还剩多少？",
                onCard = { cards += it }, onProgress = { steps += it })
        }
        assertEquals(2, cards.size)
        assertTrue(result.explanation.contains("496 元"))
        assertTrue(result.explanation.contains("未设置交通月预算"))
        assertTrue(steps.any { "checking" in it.unavailable })
        assertFalse(transport.requests.last().toString().contains("50000"))
    }

    @Test fun greetingAndIdentitySurviveEvenAfterLedgerQuestions() = withStore { store ->
        val prompts = listOf(
            "你好" to "你好呀！我是小拾，你的二次元账房少女。今天元气满满，要一起聊聊吗？",
            "你是谁" to "我是小拾，陪你一起看账单的二次元小管家！",
            "最近压力大，总忍不住点外卖" to "辛苦啦，先缓一缓。想聊聊，还是想一起看看外卖账单？",
            "陪我聊会儿" to "小拾在呢！陪你聊 5 分钟，还是慢慢聊到困？",
        )
        for ((question, answer) in prompts) {
            val transport = FakeTransport(listOf(FakeTransport.text(answer)))
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run("https://example.invalid/v1", "k", "m",
                    question, history = listOf("餐饮花多少" to "ok"), previous = JSONObject().put("category", "私人分类"),
                    onCard = { error("闲聊不出卡") }, onProgress = { error("闲聊不查账") })
            }
            assertEquals(question, answer, result.explanation)
            assertEquals("ok", result.status)
            val request = transport.requests.single()
            assertFalse(request.has("tools"))
            assertFalse(request.toString().contains("私人分类"))
            assertTrue(request.getJSONArray("messages").getJSONObject(0).getString("content").contains("小拾"))
        }
    }

    @Test fun greetingDropsFabricatedAmountButKeepsPersonality() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("主人你好，小拾在呢！你本月还剩 ９９９９ 元。今天想聊什么？")))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run("https://example.invalid/v1", "k", "m",
                "小拾，你好！", onCard = { error("闲聊不出卡") })
        }
        assertEquals("主人你好，小拾在呢！今天想聊什么？", result.explanation)
    }

    @Test fun noToolGreetingIgnoresUnexpectedToolCall() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.toolCall("ledger_summary", "{}")))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run("https://example.invalid/v1", "k", "m",
                "你好", onCard = { error("不查账") }, onProgress = { error("不可执行工具") })
        }
        assertTrue(result.explanation.contains("小拾"))
        assertEquals(1, transport.requests.size)
    }

    @Test fun greetingWithExplicitQueryAndEllipticFollowupStillUseTools() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1200, "合成书屋")))
        for (question in listOf("你好，帮我查一下上月花了多少", "那上个月呢", "最近压力大，帮我查外卖支出")) {
            val transport = FakeTransport(listOf(FakeTransport.toolCall("ledger_summary", """{"period":"last_month","direction":"expense"}"""),
                FakeTransport.text("小拾查好啦！你花了 666 元。别太苛责自己呀。")))
            val cards = mutableListOf<JSONObject>()
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.of(2026, 12, 15) }, transport).run(
                    "https://example.invalid/v1", "k", "m", question, history = listOf("这个月支出" to "ok"),
                    previous = JSONObject().put("direction", "expense"), onCard = { cards += it })
            }
            assertEquals(1200L, cards.single().getJSONObject("totals").getLong("expense"))
            assertTrue(result.explanation, "小拾查好啦" in result.explanation && "别太苛责自己呀" in result.explanation)
            assertFalse("666" in result.explanation)
        }
    }
}
