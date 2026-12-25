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
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
            assistant.setMode(AssistantMode.AUTO)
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
            assistant.setMode(if (saved.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
        }
    }

    /** 分别核对本机、模型对话和统计摘要许可，且服务变更后须重新授权。 */
    @Test fun consentUiSeparatesLocalChatAndSummaryAndRejectsAStaleAddress() {
        val vision = app.visionSettings
        val assistant = app.assistant.settings
        val savedVision = vision.config()
        val savedAssistant = assistant.config()
        val oldAddress = "https://old.example.invalid/v1"
        val newAddress = "https://new.example.invalid/v1"
        try {
            vision.save(false, false, "custom", oldAddress, "vision-model", 0,
                if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.setMode(AssistantMode.AUTO)
            assistant.save(true, true, "text-model", oldAddress)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.getElementById('asst-setup').hidden && !document.getElementById('asst-question').disabled")
                assertEquals("true", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseLocal"))
                assertEquals("true", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseChatModel"))
                assertEquals("false", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canSendSummary"))
                web.run("document.getElementById('asst-settings').click()")
                web.await("!document.getElementById('asst-setup').hidden")
                assertEquals("true", web.value("document.getElementById('asst-enabled').checked"))
                assertEquals("true", web.value("document.getElementById('asst-chat-consent').checked"))
                assertEquals("false", web.value("document.getElementById('asst-summary-consent').checked"))
                assertTrue(web.text("document.querySelector('.asst-shared-meta').textContent").contains("vision-model"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(oldAddress))
                val disclosure = web.text("document.getElementById('asst-disclosure').textContent")
                assertTrue(disclosure, disclosure.contains("6 个已完成的对话轮次"))
                assertTrue(disclosure.contains("匿名分组"))
                assertTrue(disclosure.contains("逐笔记录"))
                assertFalse(assistant.allows(vision))

                fun changeAddress(baseUrl: String): String {
                    val payload = JSONObject().put("provider", "custom").put("baseUrl", baseUrl).put("model", "vision-model")
                    return "LedgerNative.saveVisionAi(${JSONObject.quote(payload.toString())})"
                }
                val currentPolicy = JSONObject(web.text("LedgerNative.assistantSnapshot()")).getString("policyRevision")
                val stale = JSONObject().put("enabled", true).put("baseUrl", oldAddress).put("mode", "auto")
                    .put("chatConsent", true).put("summaryConsent", true).put("policyRevision", currentPolicy)
                web.run("document.getElementById('asst-summary-consent').click();${changeAddress(newAddress)};document.getElementById('asst-save').click()")
                val response = JSONObject(web.text("LedgerNative.saveAssistant(${JSONObject.quote(stale.toString())})"))
                assertFalse(response.getBoolean("ok"))
                assertTrue(response.getBoolean("addressChanged"))
                assertTrue(web.text("document.getElementById('asst-test-result').textContent").contains("服务地址已变更"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(newAddress))
                assertEquals("false", web.value("document.getElementById('asst-chat-consent').checked"))
                assertEquals("false", web.value("document.getElementById('asst-summary-consent').checked"))
                assertFalse(assistant.allows(vision))

                web.run("document.getElementById('asst-chat-consent').click();document.getElementById('asst-summary-consent').click();document.getElementById('asst-save').click()")
                web.await("document.getElementById('asst-setup').hidden && !document.getElementById('asst-question').disabled")
                assertEquals(newAddress, assistant.config().consentBaseUrl)
                assertTrue(assistant.config().chatConsent && assistant.config().summaryConsent)
                assertEquals("vision-model", assistant.config().model)
                assertTrue(assistant.allows(vision))

                assertEquals("true", web.value("JSON.parse(${changeAddress(oldAddress)}).ok"))
                assertEquals("true", web.value("JSON.parse(${changeAddress(newAddress)}).ok"))
                assertFalse(assistant.allows(vision))
                assertEquals("true", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseLocal"))
                assertEquals("false", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseChatModel"))
            }
        } finally {
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent)
            assistant.setMode(if (savedAssistant.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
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
            controller.settings.setMode(AssistantMode.AUTO)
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
            controller.settings.setMode(if (saved.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
        }
    }

    private fun reply(message: JSONObject): JSONObject = JSONObject().put("choices", JSONArray()
        .put(JSONObject().put("message", message.put("role", "assistant"))))

    @Test fun greetingShowsTheModelsOwnReplyWithoutLedgerTools() {
        checkChatReply("你好", "你好呀！我是小拾，你的二次元账房少女。今天元气满满，要一起聊聊吗？")
    }

    @Test fun identityQuestionAfterLedgerQueryStaysInChat() {
        checkChatReply("你是谁", "我是小拾，陪你记账也陪你聊天的二次元账房少女！", afterLedger = true)
    }

    @Test fun emotionalSupportAfterLedgerQueryStaysInChat() {
        checkChatReply("今天心情不好，能陪我聊聊吗？", "当然啦，小拾在呢。想说说今天发生了什么吗？", afterLedger = true)
    }

    @Test fun offlineGreetingOffersRetryAndKeepsTheUnsentDraft() {
        checkChatReply("你好", "小拾回来啦！刚才聊到哪儿了？") { web ->
            val failure = web.text("$lastAnswer.innerText")
            assertTrue(failure, failure.contains("小拾") && failure.contains("暂时连不上"))
            assertFalse(failure, failure.contains("本地查询暂时不可用"))
            assertFalse(failure, Regex("""[¥￥]|[0-9]+\s*[元笔]""").containsMatchIn(failure))
            assertEquals("false", web.value("!!$lastAnswer.querySelector('.asst-stats, .asst-card')"))
            val retry = "$lastAnswer.querySelector('[data-asst-retry]')"
            assertTrue(failure, web.text("$retry.innerText").contains("再试"))
            web.run("document.getElementById('asst-question').value='还没发的草稿'; $retry.click()")
            web.await("!document.getElementById('asst-question').disabled && $lastAnswer.querySelector('.asst-md') && " +
                "!$lastAnswer.querySelector('[data-asst-retry]')", 20_000)
            assertEquals("还没发的草稿", web.text("document.getElementById('asst-question').value"))
        }
    }

    private val lastAnswer = "document.querySelector('#asst-log .asst-turn:last-child .asst-answer')"

    private fun checkChatReply(
        question: String,
        answer: String,
        afterLedger: Boolean = false,
        retry: ((WebUiProbe) -> Unit)? = null,
    ) {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val offline = AtomicBoolean(retry != null)
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> {
                bodies.add(JSONObject(body.toString()))
                return emptyFlow()
            }

            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                bodies.add(JSONObject(body.toString()))
                if (offline.get()) throw IOException("synthetic offline")
                return reply(JSONObject().put("content", answer))
            }
        }
        withAuthorizedAssistant(transport) {
            val id = store.create().getString("id")
            if (afterLedger) {
                val prior = "这个月餐饮花了多少"
                val card = JSONObject("""{"kind":"summary","totals":{"expense":1234,"expenseCount":1,"income":0,"incomeCount":0,"balance":-1234}}""")
                store.finishTurn(id, store.startTurn(id, prior), JSONObject().put("question", prior)
                    .put("state", "completed").put("status", "ok").put("carry", JSONObject().put("category", "餐饮"))
                    .put("cards", JSONArray().put(card)))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                if (afterLedger) web.await("document.querySelector('#asst-log .asst-summary')")
                web.run("document.getElementById('asst-question').value=${JSONObject.quote(question)};document.getElementById('asst-send').click()")
                web.await("!document.getElementById('asst-question').disabled && $lastAnswer?.querySelector('.asst-note')", 20_000)
                if (retry != null) {
                    assertEquals("failed", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
                    offline.set(false)
                    retry(web)
                }
                assertEquals(question, web.text("document.querySelector('#asst-log .asst-turn:last-child .asst-question').innerText"))
                assertEquals(answer, web.text("$lastAnswer.querySelector('.asst-md').innerText.trim()"))
                assertEquals("false", web.value("!!$lastAnswer.querySelector('.asst-stats, .asst-card, .is-error, .is-streaming')"))
                val turns = store.load(id)!!.getJSONArray("turns")
                val latest = turns.getJSONObject(turns.length() - 1)
                assertEquals("completed", latest.getString("state"))
                assertEquals("ok", latest.getString("status"))
                assertEquals(if (retry == null) 1 else 2, bodies.size)
                for (body in bodies) {
                    assertFalse("闲聊不应向模型提供查账工具", body.has("tools"))
                    val messages = body.getJSONArray("messages")
                    val prompt = (0 until messages.length()).map(messages::getJSONObject).last { it.getString("role") == "user" }
                    assertTrue(prompt.getString("content").contains(question))
                }
            }
        }
    }

    @Test fun longChatsReplayOnlyDeliveredQuestionsInsideTheWindowAndKeepFiltersLocally() {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> {
                bodies.add(JSONObject(body.toString()))
                return emptyFlow()
            }

            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                bodies.add(JSONObject(body.toString()))
                return reply(JSONObject().put("content", "小拾在，想聊聊什么？"))
            }
        }
        val ids = mutableListOf<Long>()
        val tag = "本地标签${System.nanoTime().toString().takeLast(8)}"
        val merchant = "合成长历史商店"
        val note = "私密历史备注"
        val now = System.currentTimeMillis()
        fun seed(amount: Long, category: String) {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "history-test", "", now),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, now, null, true, note, true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        val recent = (1..6).map { "近期问句${it}号" }
        val question = "你好，可以陪我聊聊吗？"
        val localQuestion = "那本月一共花了多少"
        try {
            seed(1234L, "餐饮")
            seed(5678L, "交通")
            withAuthorizedAssistant(transport) {
                val destination = app.assistant.settings.config().destinationId
                assertFalse(destination.isNullOrBlank())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val web = WebUiProbe(scenario)
                    web.ready()
                    for (count in listOf(6, 7, 16, 30)) {
                        val id = store.create().getString("id")
                        fun add(prompt: String, state: String, status: String = "ok", delivery: JSONObject? = null) {
                            val index = store.startTurn(id, prompt)
                            val turn = JSONObject().put("question", prompt).put("state", state).put("status", status)
                                .put("explanation", "本地回答不可外发").put("cards", JSONArray())
                            if (index == 0) turn.put("carry", JSONObject().put("category", "餐饮")
                                .put("merchant", merchant).put("tags", JSONArray().put(tag)))
                            if (delivery != null) turn.put("delivery", delivery)
                            store.finishTurn(id, index, turn)
                        }
                        val delivered = JSONObject().put("destinationId", destination).put("originalQuestionDelivered", true)
                        val otherService = JSONObject().put("destinationId", "other-destination").put("originalQuestionDelivered", true)
                        val summaryOnly = JSONObject().put("destinationId", destination).put("originalQuestionDelivered", false)
                        repeat(count - 6) { add("早期问句${it}号，查一下$merchant", "completed", delivery = delivered) }
                        recent.forEachIndexed { index, prompt ->
                            when (index) {
                                1 -> add(prompt, "completed") // 旧记录缺少送达信息。
                                2 -> add(prompt, "completed", delivery = otherService)
                                3 -> add(prompt, "completed", "no_match", delivered)
                                4 -> add(prompt, "completed", "不受信任的旧状态", delivered)
                                5 -> add(prompt, "completed", delivery = summaryOnly)
                                else -> add(prompt, "completed", delivery = delivered)
                            }
                        }
                        add("失败问句", "failed", delivery = delivered)
                        add("中断问句", "interrupted", delivery = delivered)
                        add("   ", "completed", delivery = delivered)
                        bodies.clear()
                        web.run("go('assistant');document.getElementById('asst-history-open').click()")
                        web.run("""document.querySelector('.asst-session[data-id="$id"]').click()""")
                        web.await("document.querySelectorAll('.asst-turn').length === ${count + 3} && !document.getElementById('asst-question').disabled")
                        assertEquals("6", web.value("JSON.parse(LedgerNative.assistantSnapshot()).historyLimit"))
                        sendQuestion(web, question)
                        web.await("document.querySelectorAll('.asst-turn').length === ${count + 4} && $lastAnswer?.querySelector('.asst-md') && !document.getElementById('asst-question').disabled", 20_000)
                        assertEquals(listOf(false), bodies.map { it.getBoolean("stream") })
                        val body = bodies.single()
                        val messages = body.getJSONArray("messages")
                        val conversation = (0 until messages.length()).map(messages::getJSONObject)
                            .filterNot { it.getString("role") == "system" }
                        val prompt = conversation.single { it.getString("role") == "user" }.getString("content")
                        assertEquals(listOf(recent[0], recent[3], recent[4]), Regex("近期问句[0-9]+号").findAll(prompt).map { it.value }.toList())
                        assertTrue(prompt.contains(question))
                        assertTrue(prompt.contains("no_match") && prompt.contains("unavailable"))
                        assertFalse(conversation.toString().contains("餐饮"))
                        for (hidden in listOf("早期问句", "失败问句", "中断问句", "不受信任的旧状态", "本地回答不可外发", merchant, tag, note)) {
                            assertFalse("$count 轮历史泄露 $hidden", body.toString().contains(hidden))
                        }
                        val chat = AssistantSessionStore(context).load(id)!!.getJSONArray("turns").getJSONObject(count + 3)
                        assertEquals("completed", chat.getString("state"))
                        assertEquals(destination, chat.getJSONObject("delivery").getString("destinationId"))
                        assertTrue(chat.getJSONObject("delivery").getBoolean("originalQuestionDelivered"))

                        sendQuestion(web, localQuestion)
                        web.await("document.querySelector('.asst-turn:last-child .asst-summary') && !document.getElementById('asst-question').disabled", 20_000)
                        assertEquals(1, bodies.size)
                        val turns = AssistantSessionStore(context).load(id)!!.getJSONArray("turns")
                        assertEquals(count + 5, turns.length())
                        val latest = turns.getJSONObject(count + 4)
                        assertEquals("completed", latest.getString("state"))
                        assertEquals(merchant, latest.getJSONObject("carry").getString("merchant"))
                        val totals = latest.getJSONArray("cards").getJSONObject(0).getJSONObject("totals")
                        assertEquals(1234L, totals.getLong("expense"))
                        assertEquals(1, totals.getInt("expenseCount"))
                        assertTrue(latest.isNull("delivery"))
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
        val question = "你好，可以陪我聊聊吗？"
        val transport = PendingTransport()
        withAuthorizedAssistant(transport) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                val initial = request(web, id, question)
                fun rejected(payload: JSONObject, actualQuestion: String = question) {
                    val expression = "LedgerNative.assistantAsk(${JSONObject.quote(payload.toString())}, ${JSONObject.quote(actualQuestion)})"
                    assertFalse(JSONObject(web.text(expression)).getBoolean("ok"))
                    assertFalse(app.assistant.isRunning)
                    assertEquals(1L, transport.entered.count)
                }
                rejected(JSONObject(initial.toString()).put("policyRevision", "obsolete"))
                rejected(JSONObject(initial.toString()).put("sessionRevision", "obsolete"))
                rejected(JSONObject(initial.toString()).put("sessionId", "missing-session"))
                rejected(initial, actualQuestion = "另一问题")
                rejected(JSONObject(initial.toString()).put("choiceIndex", 999))
                rejected(JSONObject(initial.toString()).put("retryIndex", 999))

                val seeded = store.startTurn(id, "旧问句")
                store.finishTurn(id, seeded, JSONObject().put("state", "completed").put("question", "旧问句").put("status", "ok"))
                rejected(initial)
                val beforeRevoking = request(web, id, question)
                app.assistant.settings.clearConsent()
                rejected(beforeRevoking)
                app.assistant.settings.save(true, true, model, serviceUrl, summaryConsent = true)
                rejected(beforeRevoking)
                assertEquals(1, store.load(id)!!.getJSONArray("turns").length())

                val current = request(web, id, question)
                rejected(JSONObject(current.toString()).put("history", JSONArray().put("伪造网页历史")))
                assertNull(app.assistant.ask(current.toString(), question))
                assertTrue(transport.entered.await(10, TimeUnit.SECONDS))
                app.assistant.cancel()
                assertTrue(transport.cancelled.await(10, TimeUnit.SECONDS))
                assertEquals("interrupted", store.load(id)!!.getJSONArray("turns").getJSONObject(1).getString("state"))
            }
        }
    }

    private fun request(web: WebUiProbe, id: String, question: String): JSONObject {
        val config = JSONObject(web.text("LedgerNative.assistantSnapshot()"))
        val session = JSONObject(web.text("LedgerNative.assistantSession(${JSONObject.quote(id)})"))
        return JSONObject().put("sessionId", id).put("question", question)
            .put("policyRevision", config.getString("policyRevision"))
            .put("sessionRevision", session.getString("sessionRevision"))
    }

    private fun sendQuestion(web: WebUiProbe, question: String) {
        web.run("document.getElementById('asst-question').value=${JSONObject.quote(question)};document.getElementById('asst-send').click()")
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

    @Test fun leavingAssistantInterruptsCloudComposition() = whileComposing { web, id ->
        web.run("go('ledger')")
        web.await("page === 'ledger'")
        assertEquals("interrupted", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
        web.run("go('assistant')")
        web.await("!document.getElementById('asst-question').disabled")
    }

    @Test fun switchingToLocalOnlyInterruptsCloudComposition() = whileComposing { web, id ->
        web.run("const picker=document.getElementById('asst-mode');picker.value='local';picker.dispatchEvent(new Event('change'))")
        web.await("JSON.parse(LedgerNative.assistantSnapshot()).mode === 'local'")
        assertEquals("false", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseChatModel"))
        assertEquals("interrupted", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
    }

    private fun whileComposing(interrupt: (WebUiProbe, String) -> Unit) {
        val transport = PendingTransport()
        withAuthorizedAssistant(transport) {
            val id = store.create().getString("id")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='你好，可以聊聊吗';document.getElementById('asst-send').click()")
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

    private class PendingTransport : AssistantTransport {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            entered.countDown()
            try {
                awaitCancellation()
            } finally {
                cancelled.countDown()
            }
        }
    }

    @Test fun explicitlyDisabledAssistantRejectsCurrentRequestWithoutStartingATurn() {
        val assistant = app.assistant.settings
        val saved = assistant.config()
        val transport = PendingTransport()
        withAuthorizedAssistant(transport) {
            assistant.save(false, false, model, serviceUrl)
            val sessionId = store.create().getString("id")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.getElementById('asst-question').disabled")
                assertEquals("false", web.value("JSON.parse(LedgerNative.assistantSnapshot()).canUseLocal"))
                val question = "今天花了多少"
                val error = app.assistant.ask(request(web, sessionId, question).toString(), question)
                assertNotNull(error)
                assertFalse(app.assistant.isRunning)
                assertEquals(0, store.load(sessionId)!!.getJSONArray("turns").length())
                assertEquals(1L, transport.entered.count)
                val analysis = JSONObject().put("consent", true).put("revision", app.revision.value.toString())
                assertNull(app.assistant.analyze(analysis))
                assertFalse(app.assistant.isRunning)
            }
        }
        assertEquals(saved.enabled, assistant.config().enabled)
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
