package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.WebUiProbe
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 会话持久化、中断恢复与对话授权边界。 */
@RunWith(AndroidJUnit4::class)
class AssistantSessionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as LedgerApp
    private lateinit var store: AssistantSessionStore
    private val created = mutableListOf<String>()

    @Before fun setUp() {
        store = app.assistant.sessions
        // 记下已有会话，结束后只清理本次新建的。
        store.sessions().forEach { created += it.getString("id") }
    }

    @After fun tearDown() {
        val keep = created.toSet()
        store.sessions().forEach { if (it.getString("id") !in keep) store.delete(it.getString("id")) }
    }

    @Test fun turnLifecycleAndRecovery() {
        val session = store.create()
        val id = session.getString("id")
        val index = store.startTurn(id, "这个月外卖花了多少")
        assertEquals(0, index)
        // 运行中未完成，重启后应恢复为已中断。
        val restarted = AssistantSessionStore(context)
        restarted.recoverInterrupted()
        restarted.streamTurn(id, index, "迟到的回答")
        restarted.cardsTurn(id, index, JSONArray().put(JSONObject().put("kind", "summary")))
        val recovered = AssistantSessionStore(context).load(id)!!
        val turn = recovered.getJSONArray("turns").getJSONObject(0)
        assertEquals("interrupted", turn.getString("state"))
        // 标题取首条问题，便于识别会话。
        assertEquals("这个月外卖花了多少", recovered.getString("title"))

        assertFalse(turn.has("explanation"))
        assertFalse(turn.has("cards"))
        assertFalse(turn.has("progress"))

        val next = restarted.startTurn(id, "再查一次")
        restarted.finishTurn(id, next, JSONObject()
            .put("question", "再查一次").put("state", "completed").put("status", "ok")
            .put("cards", JSONArray()).put("createdAt", System.currentTimeMillis()))
        val turns = AssistantSessionStore(context).load(id)!!.getJSONArray("turns")
        assertEquals("interrupted", turns.getJSONObject(0).getString("state"))
        assertEquals("completed", turns.getJSONObject(1).getString("state"))
    }

    /** 手动改名覆盖自动标题，并同步出现在会话列表里。 */
    @Test fun renameReplacesAutoTitle() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "这个月外卖花了多少")
        assertTrue(store.rename(id, "外卖排查"))
        assertEquals("外卖排查", store.load(id)!!.getString("title"))
        assertEquals("外卖排查", store.sessions().first { it.getString("id") == id }.getString("title"))
        // 标题按抽屉宽度截断，未知会话不新增文件。
        assertTrue(store.rename(id, "长".repeat(40)))
        assertEquals(24, store.load(id)!!.getString("title").length)
        assertFalse(store.rename("missing-id", "x"))
    }

    @Test fun deleteRemovesSessionFile() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "hello")
        store.delete(id)
        assertNull(store.load(id))
        assertFalse(store.sessions().any { it.getString("id") == id })
    }

    @Test fun clearRemovesEverything() {
        val session = store.create()
        store.startTurn(session.getString("id"), "hello")
        store.clear()
        assertTrue(store.sessions().isEmpty())
        created.clear()
    }

    /** 旧版本或不认识的会话文件按不存在处理，不误读半份结构。 */
    @Test fun unknownVersionIsIgnored() {
        val session = store.create()
        val id = session.getString("id")
        val file = java.io.File(java.io.File(context.filesDir, "assistant"), "$id.json")
        file.writeText(JSONObject(session.toString()).put("version", 99).toString())
        // 新实例没有缓存，才真正读到磁盘上的旧版本文件。
        assertNull(AssistantSessionStore(context).load(id))
        file.delete()
    }

    /** 旧调用不升级授权，验权必须使用本轮实际要发送的快照。 */
    @Test fun consentIsBoundToDestination() {
        val assistant = app.assistant.settings
        val saved = assistant.config()
        val address = "https://old.example.invalid/v1"
        try {
            assistant.save(true, true, "text-model", address)
            val legacy = assistant.config()
            assertTrue(legacy.chatConsent)
            assertFalse(legacy.summaryConsent)
            assertFalse(assistant.allows(legacy, address, "synthetic-key"))

            assistant.save(true, true, "text-model", address, summaryConsent = true)
            val approved = assistant.config()
            assertTrue(assistant.allows(approved, address, "synthetic-key"))
            assertFalse(assistant.allows(approved, "https://new.example.invalid/v1", "synthetic-key"))
            assertFalse(assistant.allows(approved, address, null))
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent)
        }
    }

    /** 用合成地址和设置验证页面；不提交任何查账问题，也不访问模型服务。 */
    @Test fun consentUiRequiresSummaryAndRejectsAStaleAddress() {
        val vision = app.visionSettings
        val assistant = app.assistant.settings
        val savedVision = vision.config()
        val savedAssistant = assistant.config()
        val oldAddress = "https://old.example.invalid/v1"
        val newAddress = "https://new.example.invalid/v1"
        try {
            vision.save(false, false, "custom", oldAddress, "vision-model", 0,
                if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.save(true, true, "text-model", oldAddress)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-setup').hidden")
                // 旧授权只同意对话，合并授权框不能替用户勾选。
                assertEquals("true", web.value("document.getElementById('asst-enabled').checked"))
                assertEquals("false", web.value("document.getElementById('asst-consent').checked"))
                assertTrue(web.text("document.querySelector('.asst-shared-meta').textContent").contains("vision-model"))
                assertEquals("true", web.value("document.getElementById('asst-question').disabled"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(oldAddress))
                val disclosure = web.text("document.getElementById('asst-disclosure').textContent")
                assertTrue(disclosure, disclosure.contains("6 轮"))
                assertTrue(disclosure.contains("匿名分组"))
                assertTrue(disclosure.contains("逐笔记录"))
                web.run("document.getElementById('asst-save').click()")
                assertTrue(web.text("document.getElementById('asst-test-result').textContent").contains("同意"))
                assertFalse(assistant.allows(vision))
                // 桥仍须拒绝只带聊天许可的旧客户端。
                val partial = JSONObject().put("enabled", true).put("baseUrl", oldAddress).put("chatConsent", true)
                val response = JSONObject(web.text("LedgerNative.saveAssistant(${JSONObject.quote(partial.toString())})"))
                assertFalse(response.getBoolean("ok"))
                assertTrue(response.getString("error").contains("统计摘要"))

                // 通过原生桥换地址，保留当前页面中用户看到的旧地址和未提交的勾选。
                web.run("document.getElementById('asst-consent').click()")
                fun changeAddress(baseUrl: String) {
                    val payload = JSONObject().put("provider", "custom").put("baseUrl", baseUrl).put("model", "vision-model")
                    assertEquals("true", web.value("JSON.parse(LedgerNative.saveVisionAi(${JSONObject.quote(payload.toString())})).ok"))
                }
                changeAddress(newAddress)
                web.run("document.getElementById('asst-save').click()")
                assertTrue(web.text("document.getElementById('asst-test-result').textContent").contains("服务地址已变更"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(newAddress))
                assertEquals("false", web.value("document.getElementById('asst-consent').checked"))
                assertFalse(assistant.allows(vision))

                web.run("document.getElementById('asst-consent').click();document.getElementById('asst-save').click()")
                web.await("document.getElementById('asst-setup').hidden && !document.getElementById('asst-question').disabled")
                assertEquals(newAddress, assistant.config().consentBaseUrl)
                assertTrue(assistant.config().chatConsent && assistant.config().summaryConsent)
                assertEquals("vision-model", assistant.config().model)
                assertTrue(assistant.allows(vision))

                web.run("document.getElementById('asst-settings').click()")
                web.await("!document.getElementById('asst-setup').hidden")
                changeAddress(oldAddress)
                changeAddress(newAddress)
                assertFalse(assistant.allows(vision))
            }
        } finally {
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent)
        }
    }

    private val serviceUrl = "https://assistant.example.invalid/v1"
    private val model = "synthetic-model"

    private fun withAuthorizedAssistant(transport: AssistantTransport, block: () -> Unit) {
        val controller = app.assistant
        val savedTransport = controller.transport
        val vision = app.visionSettings
        val savedVision = vision.config()
        val saved = controller.settings.config()
        try {
            controller.transport = transport
            vision.save(false, false, "custom", serviceUrl, model, 0, if (savedVision.hasApiKey) null else "synthetic-key")
            controller.settings.save(true, true, model, serviceUrl, summaryConsent = true)
            assertTrue(controller.settings.allows(vision))
            block()
        } finally {
            controller.cancel()
            controller.transport = savedTransport
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            controller.settings.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent)
        }
    }

    private fun reply(message: JSONObject): JSONObject = JSONObject().put("choices", JSONArray()
        .put(JSONObject().put("message", message.put("role", "assistant"))))

    private fun summaryCall(): JSONObject {
        val function = JSONObject().put("name", "ledger_summary").put("arguments", """{"period":"this_month"}""")
        val call = JSONObject().put("id", "history-summary").put("type", "function").put("function", function)
        return reply(JSONObject().put("tool_calls", JSONArray().put(call)))
    }

    /** 真实 WebView 生成发送快照，原生验权，ADK 先请求工具再收尾。两次空流都回退到普通请求。 */
    @Test fun longChatsSendOnlySixCompletedQuestionsAndKeepOlderFiltersLocally() {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> {
                bodies.add(JSONObject(body.toString()))
                return emptyFlow()
            }

            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                bodies.add(JSONObject(body.toString()))
                return if (bodies.size == 2) summaryCall()
                else reply(JSONObject().put("content", "已核对本月账单。\n[[cards:summary]]"))
            }
        }
        val ids = mutableListOf<Long>()
        val tag = "本地标签${System.nanoTime().toString().takeLast(8)}"
        val merchant = "合成长历史商店"
        val now = System.currentTimeMillis()
        fun seed(amount: Long, category: String) {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "history-test", "", now),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, now, null, true, "私密历史备注", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        val recent = (1..6).map { "近期问句${it}号" }
        val question = "那本月一共花了多少"
        try {
            seed(1234L, "餐饮")
            seed(5678L, "交通")
            withAuthorizedAssistant(transport) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val web = WebUiProbe(scenario)
                    web.ready()
                    for (count in listOf(6, 7, 16, 30)) {
                        val id = store.create().getString("id")
                        fun add(prompt: String, state: String, status: String = "ok") {
                            val index = store.startTurn(id, prompt)
                            val turn = JSONObject().put("question", prompt).put("state", state).put("status", status)
                                .put("explanation", "本地回答不可外发").put("cards", JSONArray())
                            if (index == 0) turn.put("carry", JSONObject().put("category", "餐饮")
                                .put("merchant", merchant).put("tags", JSONArray().put(tag)))
                            store.finishTurn(id, index, turn)
                        }
                        repeat(count - 6) { add("早期问句${it}号，查一下$merchant", "completed") }
                        recent.forEachIndexed { index, prompt ->
                            val status = when (index) {
                                3 -> "no_match"
                                4 -> "不受信任的旧状态"
                                else -> "ok"
                            }
                            add(prompt, "completed", status)
                        }
                        add("失败问句", "failed")
                        add("中断问句", "interrupted")
                        add("   ", "completed")
                        bodies.clear()
                        web.run("go('assistant');document.getElementById('asst-history-open').click()")
                        web.run("""document.querySelector('.asst-session[data-id="$id"]').click()""")
                        web.await("document.querySelectorAll('.asst-turn').length === ${count + 3} && !document.getElementById('asst-question').disabled")
                        assertEquals("6", web.value("JSON.parse(LedgerNative.assistantSnapshot()).historyLimit"))
                        web.run("document.getElementById('asst-question').value='$question';document.getElementById('asst-send').click()")
                        web.await("document.querySelector('.asst-turn:last-child .asst-summary') && !document.getElementById('asst-question').disabled", 20_000)
                        assertEquals(listOf(true, false, true, false), bodies.map { it.getBoolean("stream") })
                        for (body in bodies) {
                            val messages = body.getJSONArray("messages")
                            val conversation = (0 until messages.length()).map { messages.getJSONObject(it) }
                                .filterNot { it.getString("role") == "system" }
                            val prompt = conversation.single { it.getString("role") == "user" }.getString("content")
                            assertEquals(recent + question, Regex("近期问句[0-9]+号|$question").findAll(prompt).map { it.value }.toList())
                            assertTrue(prompt.contains("no_match") && prompt.contains("unavailable"))
                            // 系统指令可出现内置分类名，工具请求中不能额外带入继承的分类。
                            assertFalse(conversation.toString().contains("餐饮"))
                            val payload = body.toString()
                            for (hidden in listOf("早期问句", "失败问句", "中断问句", "不受信任的旧状态", "本地回答不可外发", merchant, tag, "私密历史备注")) {
                                assertFalse("$count 轮历史泄露 $hidden", payload.contains(hidden))
                            }
                        }
                        val turns = AssistantSessionStore(context).load(id)!!.getJSONArray("turns")
                        assertEquals(count + 4, turns.length())
                        val latest = turns.getJSONObject(count + 3)
                        assertEquals("completed", latest.getString("state"))
                        assertEquals(merchant, latest.getJSONObject("carry").getString("merchant"))
                        val totals = latest.getJSONArray("cards").getJSONObject(0).getJSONObject("totals")
                        assertEquals(1234L, totals.getLong("expense"))
                        assertEquals(1, totals.getInt("expenseCount"))
                        web.run("go('ledger')")
                    }
                }
            }
        } finally {
            ids.forEach(app.store::delete)
            app.changed()
        }
    }

    @Test fun staleApprovalNeverStartsATurnOrCallsTheModel() {
        val id = store.create().getString("id")
        val question = "上月呢"
        val history = JSONArray()
        for ((prompt, status) in listOf("查本月" to "ok", "再查昨天" to "no_match")) {
            val index = store.startTurn(id, prompt)
            store.finishTurn(id, index, JSONObject().put("state", "completed").put("question", prompt).put("status", status))
            history.put(JSONArray().put(prompt).put(status))
        }
        val approval = JSONObject().put("sessionId", id).put("question", question).put("consent", true)
            .put("model", model).put("baseUrl", serviceUrl).put("history", history)
        val transport = PendingTransport()
        withAuthorizedAssistant(transport) {
            fun rejected(key: String, value: Any) {
                val changed = JSONObject(approval.toString()).put(key, value)
                assertNotNull("旧快照不应通过 $key", app.assistant.ask(changed.toString(), question))
                assertFalse(app.assistant.isRunning)
            }
            rejected("baseUrl", "https://old.example.invalid/v1")
            rejected("model", "obsolete-model")
            rejected("consent", false)
            rejected("question", "另一问题")
            rejected("history", JSONArray().put(history.get(0)))
            rejected("history", JSONArray().put(history.get(1)).put(history.get(0)))
            rejected("history", JSONArray().put(history.get(0)).put(JSONArray().put("再查昨天").put("ok")))
            rejected("history", JSONArray().put(history.get(0)).put(JSONArray().put("已改写").put("no_match")))
            app.assistant.settings.clearConsent()
            assertNotNull(app.assistant.ask(approval.toString(), question))
            assertFalse(app.assistant.isRunning)
            assertEquals(2, store.load(id)!!.getJSONArray("turns").length())
            assertEquals(1L, transport.entered.count)

            // 同一份有效快照在重新授权后应能启动，排除夹具本身不可用造成的误通过。
            app.assistant.settings.save(true, true, model, serviceUrl, summaryConsent = true)
            assertNull(app.assistant.ask(approval.toString(), question))
            assertTrue(transport.entered.await(10, TimeUnit.SECONDS))
            app.assistant.cancel()
            assertTrue(transport.cancelled.await(10, TimeUnit.SECONDS))
            assertEquals("interrupted", store.load(id)!!.getJSONArray("turns").getJSONObject(2).getString("state"))
        }
    }

    @Test fun deletingTheRunningSessionCancelsCompositionAndClearsProgress() = whileComposing { web, id ->
        assertEquals("true", web.value("JSON.parse(LedgerNative.assistantDelete('$id')).ok"))
        assertNull(store.load(id))
    }

    @Test fun switchingServiceInterruptsCompositionAndClearsProgress() = whileComposing { web, id ->
        val change = JSONObject().put("provider", "custom").put("model", model)
            .put("baseUrl", "https://new.example.invalid/v1").put("enabled", false)
        assertEquals("true", web.value("JSON.parse(LedgerNative.saveVisionAi(${JSONObject.quote(change.toString())})).ok"))
        assertFalse(app.assistant.settings.allows(app.visionSettings))
        assertEquals("interrupted", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
    }

    private fun whileComposing(interrupt: (WebUiProbe, String) -> Unit) {
        val transport = PendingTransport(summaryCall())
        withAuthorizedAssistant(transport) {
            val id = store.create().getString("id")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='本月支出是多少';document.getElementById('asst-send').click()")
                assertTrue(transport.entered.await(10, TimeUnit.SECONDS))
                web.await("document.querySelector('.asst-progress')?.textContent.includes('整理说明')")
                val progress = JSONObject(web.text("LedgerNative.assistantSnapshot()")).getJSONObject("progress")
                assertEquals(id, progress.getString("sessionId"))
                assertEquals(0, progress.getInt("turnIndex"))
                assertEquals("composing", progress.getString("stage"))
                assertFalse(store.load(id)!!.getJSONArray("turns").getJSONObject(0).has("progress"))
                interrupt(web, id)
                assertTrue(transport.cancelled.await(10, TimeUnit.SECONDS))
                assertFalse(app.assistant.isRunning)
                assertNull(app.assistant.runningSession)
                web.await("JSON.parse(LedgerNative.assistantSnapshot()).progress == null && !document.querySelector('.asst-progress')")
            }
        }
    }

    private class PendingTransport(private var first: JSONObject? = null) : AssistantTransport {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            first?.let { first = null; return it }
            entered.countDown()
            try {
                awaitCancellation()
            } finally {
                cancelled.countDown()
            }
        }
    }

    /** 未授权时 ask 直接返回错误，不会构造任何出站请求。 */
    @Test fun askRejectedWithoutConsent() {
        val assistant = AssistantSettings(context)
        val saved = assistant.config()
        try {
            assistant.save(false, false, "text-model", "")
            val session = store.create()
            val error = requireNotNull(app.assistant.ask(session.getString("id"), "这个月花了多少"))
            assertTrue(error, error.contains("设置") && error.contains("同意"))
            val analysis = JSONObject().put("consent", true).put("revision", app.revision.value.toString())
            assertNull(app.assistant.analyze(analysis))
            assertFalse(app.assistant.isRunning)
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent)
        }
    }

    @Test fun reportButtonRecomputesLocallyWithNoModelRequests() {
        val ids = mutableListOf<Long>()
        val tag = "复盘${System.nanoTime().toString().takeLast(8)}"
        fun add(day: String, category: String, amount: Long) {
            val at = java.time.LocalDate.parse(day).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "insight-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, "合成复盘商户", category, at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        val transport = PendingTransport()
        try {
            add("2026-11-02", "餐饮", 1000)
            add("2026-12-02", "餐饮", 3000)
            add("2026-11-03", "交通", 1000)
            add("2026-12-03", "交通", 1700)
            withAuthorizedAssistant(transport) {
                val id = store.create().getString("id")
                val args = JSONObject("""{"kind":"attribution","from":"2026-12-01","through":"2026-12-15","baseFrom":"2026-11-01","baseThrough":"2026-11-15"}""")
                    .put("tags", JSONArray().put(tag))
                val card = AssistantQueryService(app.store).execute("ledger_insight", args).getJSONObject("card")
                val question = "本月支出增加在哪儿"
                store.finishTurn(id, store.startTurn(id, question), JSONObject().put("question", question)
                    .put("state", "completed").put("status", "ok").put("cards", JSONArray().put(card)))
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val web = WebUiProbe(scenario)
                    web.ready()
                    web.run("go('assistant')")
                    web.await("document.querySelector('[data-insight-selection]') && !document.getElementById('asst-question').disabled")
                    web.run("Array.from(document.querySelectorAll('[data-insight-selection]')).find(b => b.textContent.trim()==='排除这项再算').click()")
                    web.await("document.querySelectorAll('.asst-insight').length === 2 && !document.getElementById('asst-question').disabled")
                    val turn = store.load(id)!!.getJSONArray("turns").getJSONObject(1)
                    assertEquals("排除这项再算", turn.getString("question"))
                    assertEquals("餐饮", turn.getJSONObject("carry").getString("excludedCategory"))
                    assertEquals(700L, turn.getJSONArray("cards").getJSONObject(0).getJSONObject("summary").getLong("delta"))
                    assertEquals(1L, transport.entered.count)
                }
            }
        } finally {
            ids.forEach(app.store::delete)
        }
    }
}
