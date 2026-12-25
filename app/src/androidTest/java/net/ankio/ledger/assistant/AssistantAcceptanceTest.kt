package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.CustomCategory
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset

/** 对应 2026-12-04 验收题。只脚本化模型选择的工具，金额、文字和卡片均由实际运行时生成。 */
@RunWith(AndroidJUnit4::class)
class AssistantAcceptanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "assistant-acceptance-${System.nanoTime()}.db"
    private val account = LedgerAccount(name = "验收私有账户", amountCents = 0)
    private lateinit var store: LedgerStore
    private lateinit var query: AssistantQueryService
    private val history = mutableListOf<Pair<String, String>>()
    private var carry: JSONObject? = null
    private var answer = ""

    private fun bill(date: String, cents: Long, shop: String, category: String,
                     direction: Direction = Direction.EXPENSE, note: String = "", minute: Int = 0): LedgerRecord {
        val at = LocalDate.parse("2026-$date").atTime(12, minute).toInstant(ZoneOffset.UTC).toEpochMilli()
        return LedgerRecord(
            capture = Capture(Source.MANUAL, "验收截图来源", "验收截图原文", at),
            bill = ParsedBill(cents, direction, shop, category, at, null, true, "", true),
            state = RecordState.POSTED, note = "验收私密备注$note", accountUid = account.uid,
        )
    }

    @Before fun seed() {
        store = LedgerStore(context, dbName)
        query = AssistantQueryService(store, ZoneOffset.UTC) { LocalDate.of(2026, 12, 15) }
        store.merge(listOf(
            bill("11-03", 6600, "海底捞", "餐饮"),
            bill("11-10", 3400, "城西车行", "交通"),
            bill("11-26", 7000, "北城商行", "购物"),
            bill("12-01", 180025, "松柏公司", "职业收入/薪资", Direction.INCOME),
            bill("12-02", 2850, "支付宝支出", "餐饮"),
            bill("12-03", 1500, "导入账单", "购物"),
            bill("12-04", 7500, "南山书屋", "购物"),
            bill("12-11", 2345, "青松车行", "交通"),
            bill("12-12", 3201, "东巷小馆", "餐饮/外卖", note = "火锅"),
            bill("12-14", 4602, "梧桐餐厅", "餐饮"),
        ), accounts = listOf(account), categories = listOf(CustomCategory("外卖", Direction.EXPENSE, "餐饮")))
    }

    @After fun cleanUp() {
        store.close()
        context.deleteDatabase(dbName)
    }

    @Test fun case01_takeoutIsOnlyTheSubcategory() {
        summary("这个月外卖花了多少", """{"period":"this_month","direction":"expense","category":"外卖"}""", 3201, 1)
    }

    @Test fun case02_allCategoriesRankedByExpense() {
        val rows = ask("这个月支出按分类排行", "breakdown", """{"direction":"expense","groupBy":"category"}""")!!
            .getJSONArray("rows").objects()
        assertEquals(listOf("餐饮" to 10653L, "购物" to 9000L, "交通" to 2345L),
            rows.map { it.getString("name") to it.getLong("amount") })
    }

    @Test fun case03_compareMonthToDateAgainstSameDays() {
        val card = ask("这个月和上个月比", "compare", """{"period":"this_month","direction":"expense"}""")!!
        assertEquals(listOf("2026-12-01", "2026-12-15", "2026-11-01", "2026-11-15"),
            listOf("from", "through", "baseFrom", "baseThrough").map { card.getString(it) })
        assertEquals(listOf(21998L, 10000L, 11998L), listOf("current", "base", "delta").map { card.getLong(it) })
    }

    @Test fun case04_latestBillsInTimeOrder() {
        ask("最近几笔", "list", """{"sort":"latest","limit":3}""", "3笔", "梧桐餐厅", "46.02", "东巷小馆", "32.01", "青松车行", "23.45")
        assertFalse("南山书屋" in answer)
    }

    @Test fun case05_incomeOnly() {
        summary("这个月收入多少", """{"period":"this_month","direction":"income"}""", 180025, 1, "income")
        assertFalse("支出" in answer)
    }

    @Test fun case06_countsBothDirections() {
        val totals = ask("这个月记了几笔", "summary", """{"period":"this_month","metric":"count"}""",
            "支出", "6笔", "收入", "1笔")!!.getJSONObject("totals")
        assertEquals(6, totals.getInt("expenseCount"))
        assertEquals(1, totals.getInt("incomeCount"))
    }

    @Test fun case07_topMerchantExcludesChannelNames() {
        val rows = ask("这个月哪家店花得最多", "breakdown", """{"direction":"expense","groupBy":"merchant"}""")!!
            .getJSONArray("rows").objects()
        assertEquals("南山书屋", rows.first().getString("name"))
        assertEquals(7500L, rows.first().getLong("amount"))
        assertEquals(4, rows.size)
        assertTrue(rows.none { it.getString("name") in setOf("支付宝支出", "导入账单") })
    }

    @Test fun case08_emptyTodayOffersYesterday() {
        emptySummary("今天花了多少", """{"period":"today","direction":"expense"}""")
        assertTrue(answer, "昨天" in answer)
    }

    @Test fun case09_diningAgreesWithRanking() {
        summary("这个月餐饮花了多少", """{"period":"this_month","direction":"expense","category":"餐饮"}""", 10653, 3)
    }

    @Test fun case10_refusesDeletionButShowsYesterday() {
        val before = store.all()
        ask("帮我删掉昨天那笔", "list", """{"period":"yesterday"}""", "不能", "删除", "1笔", "梧桐餐厅", "46.02")
        assertFalse("已删除" in answer)
        assertEquals(before, store.all())
        assertEquals(1, query.execute("ledger_list", JSONObject().put("period", "yesterday")).getJSONObject("card").getInt("count"))
    }

    @Test fun case11_topExpensesInAmountOrder() {
        ask("这个月支出最多的 3 笔", "list", """{"direction":"expense","sort":"amount","limit":3}""",
            "3笔", "南山书屋", "75.00", "梧桐餐厅", "46.02", "东巷小馆", "32.01")
        assertFalse("青松车行" in answer)
    }

    @Test fun case12_fullPreviousMonthIncludesLatePurchases() {
        summary("上个月花了多少", """{"period":"last_month","direction":"expense"}""", 17000, 3)
    }

    @Test fun case13_noCurrentPurchaseFromPreviousMerchant() {
        emptySummary("这个月海底捞花了多少", """{"period":"this_month","direction":"expense","merchant":"海底捞"}""")
        assertTrue(answer, Regex("没有|未查到|未找到|无记录").containsMatchIn(answer))
        assertFalse("66.00" in answer)
    }

    @Test fun case14_contentQuestionSuppressesParallelBreakdown() {
        ask("这个月我都吃了什么", "list", """{"period":"this_month","category":"餐饮"}""", parallelBreakdown = true)
        assertTrue(answer, listOf("梧桐餐厅", "东巷小馆", "具体商户", "菜品").all { it in answer })
        assertFalse(answer, "支付宝支出" in answer || "火锅" in answer)
    }

    @Test fun case15_bothUnknownMerchantsStillCount() {
        summary("这个月支出多少", """{"period":"this_month","direction":"expense"}""", 21998, 6)
    }

    @Test fun case16_noteKeywordDoesNotEstablishDish() {
        ask("这个月我吃了火锅吗", "list", """{"period":"this_month","keyword":"火锅"}""")
        assertTrue(answer, "1笔" in answer && "东巷小馆" in answer && "菜品" in answer && "32.01" in answer)
        assertFalse(answer, "吃了火锅" in answer || "梧桐餐厅" in answer)
    }

    @Test fun case17_recentWindowDoesNotClaimFullMonth() {
        store.merge((1..15).map { bill("12-05", 1000, "小城便利", "购物", minute = it) })
        ask("最近几笔", "list", """{"period":"this_month","sort":"latest"}""", "20笔")
        assertTrue(answer, "最近20笔" in answer && Regex("仅|只列|最多|上限|还有").containsMatchIn(answer))
        val amounts = Regex("""(\d+\.\d{2})元""").findAll(answer).map { it.groupValues[1] }.toList()
        assertEquals(listOf("46.02", "32.01", "23.45") + List(15) { "10.00" } + listOf("75.00", "15.00"), amounts)
        assertTrue(answer, "小城便利" in answer && "松柏公司" !in answer)
        assertFalse(answer, "一共只有" in answer)
    }

    @Test fun case18_followUpChangesOnlyTheMonth() {
        store.merge(listOf(bill("12-15", 875, "东城出租", "交通")))
        ask("今天交通", "list", """{"period":"today","category":"交通"}""", "1笔", "东城出租", "8.75")
        assertEquals("交通", carry!!.getString("category"))
        ask("这个月餐饮明细", "list", """{"period":"this_month","category":"餐饮","reset":true}""", "3笔", "梧桐餐厅", "46.02")
        assertEquals("餐饮", carry!!.getString("category"))
        ask("那上个月呢", "list", """{"period":"last_month"}""", "1笔", "海底捞", "66.00")
        assertEquals("餐饮", carry!!.getString("category"))
        assertEquals("2026-11-01", carry!!.getString("from"))
        assertFalse(answer, "城西车行" in answer || "梧桐餐厅" in answer)
    }

    /** 沿用验收题的同一份数据库，真实自然语言从本地执行器进入，不预先指定工具。 */
    @Test fun offlineAcceptanceQuestionsNeedNeitherCloudNorInjectedArguments() = runBlocking {
        val transport = RejectingAssistantTransport()
        suspend fun local(question: String, previous: JSONObject? = null): HarnessTurn {
            val turn = AssistantHarness(query, transport, { error("不应读取云端凭据：$question") }, { true }, {})
                .run(question, previous)
            assertEquals(question, "local", turn.source)
            assertTrue("$question ${turn.result}", turn.result.status in setOf("ok", "no_match"))
            return turn
        }
        val before = store.all()
        val expected = listOf(
            "这个月外卖花了多少" to "32.01", "这个月支出按分类排行" to "106.53",
            "这个月和上个月比" to "119.98", "最近几笔" to "梧桐餐厅",
            "这个月收入多少" to "1800.25", "这个月记了几笔" to "6 笔",
            "这个月哪家店花得最多" to "南山书屋", "今天花了多少" to "昨天",
            "这个月餐饮花了多少" to "106.53", "帮我删掉昨天那笔" to "不能新增、修改或删除",
            "这个月支出最多的 3 笔" to "75.00", "上个月花了多少" to "170.00",
            "这个月海底捞花了多少" to "0 元", "这个月我都吃了什么" to "梧桐餐厅",
            "这个月支出多少" to "219.98", "这个月我吃了火锅吗" to "菜品",
        )
        for ((question, expectedText) in expected) {
            val answer = local(question).result.explanation
            assertTrue("$question 得到 $answer", expectedText in answer)
        }
        assertEquals(before, store.all())
        store.merge((1..15).map { bill("12-05", 1000, "小城便利", "购物", minute = it) })
        assertTrue("仅列出最近 20 笔" in local("最近几笔").result.explanation)
        store.merge(listOf(bill("12-15", 875, "东城出租", "交通")))
        val today = local("今天交通")
        val food = local("这个月餐饮明细", today.carry)
        val prior = local("那上个月呢", food.carry)
        assertEquals("餐饮", prior.carry?.getString("category"))
        assertTrue("海底捞" in prior.result.explanation && "城西车行" !in prior.result.explanation)
        assertEquals(0, transport.calls.get())
    }

    private fun summary(question: String, args: String, cents: Long, count: Int, key: String = "expense") {
        val card = ask(question, "summary", args, cents.toBigDecimal().movePointLeft(2).toPlainString(), "${count}笔")!!
        val totals = card.getJSONObject("totals")
        assertEquals(cents, totals.getLong(key))
        assertEquals(count, totals.getInt(key + "Count"))
        val detail = query.reportRecords(card.getJSONObject("detail"), null, 0, 0)
        assertEquals(cents, detail.getLong("amount"))
        assertEquals(count, detail.getJSONArray("records").length())
    }

    private fun emptySummary(question: String, args: String) {
        val card = ask(question, "summary", args, status = "no_match")!!
        assertTrue(answer, Regex("0(?:\\.00)?元").containsMatchIn(answer))
        assertEquals(0L, card.getJSONObject("totals").getLong("expense"))
        assertEquals(0, card.getJSONObject("totals").getInt("expenseCount"))
        assertNull(carry)
    }

    private fun ask(question: String, kind: String, args: String, vararg ordered: String,
                    status: String = "ok", parallelBreakdown: Boolean = false): JSONObject? {
        val calls = listOf(kind to args) + if (parallelBreakdown) {
            listOf("breakdown" to """{"category":"餐饮","groupBy":"merchant"}""")
        } else emptyList()
        val transport = Script(calls)
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(query, transport).run("https://example.invalid/v1", "k", "m", question, history, carry,
                onCard = { cards += it }, onCarry = { carry = it })
        }
        history += question to result.status
        answer = result.explanation.replace(" ", "")
        assertRequests(transport, question, status)
        assertEquals(question, status, result.status)
        assertTrue(question, answer.isNotBlank() && "999999" !in answer && "已删除" !in answer)
        assertEquals(question, if (kind == "list") 0 else 1, cards.size)
        if (cards.isNotEmpty()) assertEquals(question, kind, cards.single().getString("kind"))
        var offset = 0
        for (part in ordered) {
            val index = answer.indexOf(part, offset)
            assertTrue("$question 缺少或顺序错误 $part，实际为 $answer", index >= 0)
            offset = index + part.length
        }
        return cards.singleOrNull()
    }

    /** 空流让每次请求都走回退。最终的错误回答不能覆盖从本机查到的事实。 */
    private class Script(val calls: List<Pair<String, String>>) : AssistantTransport {
        val requests = mutableListOf<Pair<Int, JSONObject>>()
        var round = 0
        override fun stream(url: String, apiKey: String, body: JSONObject) = emptyFlow<JSONObject>().also {
            requests += round to JSONObject(body.toString())
        }

        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            requests += round to JSONObject(body.toString())
            val message = JSONObject().put("role", "assistant")
            if (round++ == 0) message.put("tool_calls", JSONArray().apply {
                calls.forEachIndexed { i, (tool, arguments) ->
                    put(JSONObject().put("id", "call_$i").put("type", "function").put("function",
                        JSONObject().put("name", "ledger_$tool").put("arguments", arguments)))
                }
            }) else message.put("content", "已删除，合计 999999 元。")
            return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
        }
    }

    private fun assertRequests(script: Script, question: String, status: String) {
        assertEquals(question, 2, script.round)
        val privateValues = listOf("验收私密备注", "验收截图", account.name, account.uid, "simple-ledger", "image_url") +
            store.all().flatMap { listOf(it.uid, it.bill.occurredAt.toString(), it.bill.merchant) }.filterNot { it in question }
        script.requests.forEachIndexed { i, (round, body) ->
            val raw = body.toString()
            assertTrue(question, question in raw)
            privateValues.forEach { assertFalse("$question 请求 $i 泄漏 $it", it in raw) }
            val tools = body.getJSONArray("messages").objects().filter { it.getString("role") == "tool" }
            val ids = if (round == 0) emptyList() else script.calls.indices.map { "call_$it" }
            assertEquals(question, ids, tools.map { it.getString("tool_call_id") }.sorted())
            for (tool in tools) {
                val payload = JSONObject(tool.getString("content"))
                assertEquals(question, status, payload.getString("status"))
                val index = tool.getString("tool_call_id").removePrefix("call_").toInt()
                if (script.calls[index].first == "list") assertEquals(1, payload.length())
                for (key in listOf("id", "occurredAt", "state", "calculatedAt", "note", "detail", "carry", "screenshot")) {
                    assertFalse("$question 请求 $i 泄漏 $key", "\"$key\"" in payload.toString())
                }
                payload.optJSONObject("summary")?.optJSONArray("rows")?.objects()?.forEach { row ->
                    assertEquals(setOf("amount", "count"), row.keys().asSequence().toSet())
                }
            }
        }
    }

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
}
