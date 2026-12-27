package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AssistantHarnessTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
    private val lastTurn = "document.querySelector('#asst-log .asst-turn:last-child')"
    private val questionInput = "document.getElementById('asst-question')"
    private val snapshot = "JSON.parse(LedgerNative.assistantSnapshot())"
    private val service = "https://harness.example.invalid/v1"
    private val model = "harness-test-model"

    @Test fun freshOfflineAssistantUsesRealRowsAndShowsLocalSource() = fixture(zeroConfiguration = true) { web, fixture ->
        val today = LocalDate.now()
        fixture.seed(today, 1234, "餐饮", "合成餐厅")
        fixture.seed(today, 560, "交通", "合成公交")
        fixture.seed(today.minusDays(1), 7800, "购物", "昨天的商户")
        val transport = RejectingAssistantTransport()
        app.assistant.transport = transport

        assertEquals("false", web.value("$snapshot.hasApiKey"))
        assertEquals("true", web.value("$snapshot.baseUrl === '' && $snapshot.canUseLocal"))
        assertEquals("false", web.value("$snapshot.canUseChatModel || $snapshot.canSendSummary || $snapshot.allowed"))
        assertEquals("true", web.value("document.getElementById('asst-setup').hidden"))
        val summary = send(web, fixture.id, "今天花了多少", 1)
        assertEquals("ok", summary.getString("status"))
        assertEquals("local", summary.getString("source"))
        val card = summary.getJSONArray("cards").getJSONObject(0)
        assertEquals("summary", card.getString("kind"))
        assertEquals(1794L, card.getJSONObject("totals").getLong("expense"))
        assertEquals(2, card.getJSONObject("totals").getInt("expenseCount"))
        assertEquals(today.toString(), card.getJSONObject("detail").getJSONObject("carry").getString("from"))
        assertEquals("本机计算", web.text("$lastTurn.querySelector('.asst-source').textContent"))
        assertEquals("false", web.value("$lastTurn.querySelector('.asst-stats-body').hidden"))
        web.run("$lastTurn.querySelector('.asst-stats-toggle').click()")
        assertEquals("true", web.value("$lastTurn.querySelector('.asst-stats-body').hidden"))
        web.run("$lastTurn.querySelector('.asst-stats-toggle').click()")
        assertEquals("false", web.value("$lastTurn.querySelector('.asst-stats-body').hidden"))
        assertTrue(web.text("$lastTurn.querySelector('.asst-summary').textContent").contains("17.94"))

        val ranking = send(web, fixture.id, "本月餐饮排行", 2)
        assertEquals("ok", ranking.getString("status"))
        val breakdown = ranking.getJSONArray("cards").getJSONObject(0)
        assertEquals("breakdown", breakdown.getString("kind"))
        val rows = breakdown.getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals(1234L, rows.getJSONObject(0).getLong("amount"))
        assertEquals(0, transport.calls.get())
    }

    @Test fun localModeKeepsItsTurnsPrivateAfterReturningToAuthorizedAuto() = fixture { web, fixture ->
        val marker = "本机问句保密标记"
        val merchant = "来去小店账本保密标记"
        val note = "逐笔账单备注保密标记"
        val transport = RecordingChatTransport()
        app.assistant.transport = transport
        fixture.seed(LocalDate.now(), 991, "餐饮", merchant, note)

        assertEquals("true", web.value("$snapshot.canUseChatModel && $snapshot.canSendSummary"))
        val firstQuestion = "你好，小拾，先聊聊日常"
        val first = send(web, fixture.id, firstQuestion, 1)
        val delivered = first.getJSONObject("delivery")
        assertTrue(delivered.getBoolean("originalQuestionDelivered"))
        assertEquals(1, transport.bodies.size)

        switchMode(web, "local")
        assertEquals("true", web.value("$snapshot.canUseLocal && $snapshot.hasApiKey"))
        assertEquals("false", web.value("$snapshot.canUseChatModel || $snapshot.canSendSummary || $snapshot.allowed"))
        val localChat = send(web, fixture.id, "你好，能陪我聊聊吗？$marker", 2)
        assertEquals("local", localChat.getString("source"))
        assertTrue(localChat.isNull("delivery"))
        val privateQuery = "今天商户「$merchant」的明细"
        val localList = send(web, fixture.id, privateQuery, 3)
        assertEquals("ok", localList.getString("status"))
        assertTrue(localList.isNull("delivery"))
        val pendingMarker = "待确认建议来源保密标记"
        val pending = send(web, fixture.id, "最近压力大，总忍不住点外卖。$pendingMarker", 4)
        assertTrue(pending.has("pendingAction"))
        assertEquals(1, transport.bodies.size)

        switchMode(web, "auto")
        val autoLocal = send(web, fixture.id, "今天花了多少", 5)
        assertEquals("summary", autoLocal.getJSONArray("cards").getJSONObject(0).getString("kind"))
        assertTrue(autoLocal.isNull("delivery"))
        assertEquals(1, transport.bodies.size)
        val currentQuestion = "今天心情不好，可以陪我聊聊吗？"
        val current = send(web, fixture.id, currentQuestion, 6)
        assertEquals(delivered.getString("destinationId"), current.getJSONObject("delivery").getString("destinationId"))
        assertEquals(2, transport.bodies.size)
        val chat = transport.bodies.last().toString()
        assertTrue(chat.contains(firstQuestion))
        assertTrue(chat.contains(currentQuestion))
        for (hidden in listOf(marker, merchant, note, privateQuery, pendingMarker, "今天花了多少", RecordingChatTransport.ANSWER)) {
            assertFalse("模型请求泄露 $hidden", chat.contains(hidden))
        }
    }

    @Test fun changingServiceAndRegrantingPermissionNeverReplaysTheOldDestination() = fixture { web, fixture ->
        val transport = RecordingChatTransport()
        app.assistant.transport = transport
        val original = "你好，聊聊旧服务的日常"
        val originalDestination = send(web, fixture.id, original, 1).getJSONObject("delivery").getString("destinationId")
        val changedAddress = "https://harness.example.invalid/other-path/v1"
        val vision = JSONObject().put("provider", "custom").put("model", model).put("baseUrl", changedAddress)
        assertEquals("true", web.value("JSON.parse(LedgerNative.saveVisionAi(${JSONObject.quote(vision.toString())})).ok"))
        web.await("$snapshot.baseUrl === '$changedAddress' && !$snapshot.canUseChatModel && $snapshot.canUseLocal")
        web.run("go('ledger');go('assistant')")
        val beforePermission = "你好，聊聊切换后的本机日常"
        val local = send(web, fixture.id, beforePermission, 2)
        assertTrue(local.isNull("delivery"))
        assertEquals(1, transport.bodies.size)

        web.run("document.getElementById('asst-settings').click()")
        web.await("!document.getElementById('asst-setup').hidden")
        web.run("document.getElementById('asst-chat-consent').click();document.getElementById('asst-save').click()")
        web.await("$snapshot.canUseChatModel && !$questionInput.disabled")
        val newQuestion = "你好，可以聊聊新服务上的日常吗？"
        val latest = send(web, fixture.id, newQuestion, 3)
        val newDestination = latest.getJSONObject("delivery").getString("destinationId")
        assertFalse(originalDestination == newDestination)
        assertEquals(listOf("$service/chat/completions", "$changedAddress/chat/completions"), transport.urls.toList())
        val outbound = transport.bodies.last().toString()
        assertTrue(outbound.contains(newQuestion))
        assertFalse(outbound.contains(original))
        assertFalse(outbound.contains(beforePermission))
    }

    @Test fun screenshotConsentAloneDoesNotPermitModelConversation() = fixture { web, fixture ->
        val transport = RejectingAssistantTransport()
        app.assistant.transport = transport
        app.visionSettings.save(true, true, "custom", service, model, 0, null)
        app.assistant.settings.clearConsent()
        web.run("go('ledger');go('assistant')")
        assertEquals("true", web.value("$snapshot.aiEnabled && $snapshot.canUseLocal && $snapshot.hasApiKey"))
        assertEquals("false", web.value("$snapshot.canUseChatModel || $snapshot.canSendSummary"))
        val reply = send(web, fixture.id, "你好，你是谁呀", 1)
        assertEquals("local", reply.getString("source"))
        assertTrue(reply.getString("explanation").contains("小拾"))
        assertEquals(0, transport.calls.get())
    }

    @Test fun anOldCombinedGrantRequiresIndependentConsent() = fixture { web, fixture ->
        val transport = RejectingAssistantTransport()
        app.assistant.transport = transport
        app.visionSettings.save(true, true, "custom", service, model, 0, null)
        // 合成升级夹具。旧版会写入两项布尔值而没有授权去向记录。
        assertTrue(app.getSharedPreferences("assistant", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("chatConsent", true).putBoolean("summaryConsent", true)
            .putString("consentBaseUrl", service).remove("destinationId").commit())
        web.run("go('ledger');go('assistant')")
        assertEquals("false", web.value("$snapshot.canUseChatModel || $snapshot.canSendSummary"))
        val result = send(web, fixture.id, "你好，陪我聊聊", 1)
        assertEquals("local", result.getString("source"))
        assertTrue(result.isNull("delivery"))
        assertEquals(0, transport.calls.get())
    }

    @Test fun takeoutOfferRequiresAcceptanceAndExpiresWhenItsContextChanges() = fixture { web, fixture ->
        switchMode(web, "local")
        val transport = RejectingAssistantTransport()
        app.assistant.transport = transport
        val today = LocalDate.now()
        fixture.seed(today, 5100, "餐饮", "合成外卖商户")
        fixture.seed(today.minusMonths(1).withDayOfMonth(1), 2100, "餐饮", "上月外卖商户")
        val offerQuestion = "最近压力大，总忍不住点外卖"
        val offer = send(web, fixture.id, offerQuestion, 1)
        assertEquals("ok", offer.getString("status"))
        assertEquals(0, offer.getJSONArray("cards").length())
        assertTrue(offer.isNull("carry"))
        val pending = offer.getJSONObject("pendingAction")
        val pendingButton = "$lastTurn.querySelector('[data-asst-pending]')"
        assertEquals(pending.getString("label"), web.text("$pendingButton.textContent"))
        assertEquals("那你帮我看看", pending.getString("question"))
        val originalApproval = request(web, fixture.id, pending.getString("question"))
        val pageSession = JSONObject(web.text("LedgerNative.assistantSession(${JSONObject.quote(fixture.id)})"))
        val pagePending = pageSession.getJSONArray("turns").getJSONObject(0).getJSONObject("pendingAction")
        assertEquals(setOf("label", "question"), pagePending.keys().asSequence().toSet())

        web.run("$pendingButton.click()")
        val obtained = finished(web, fixture.id, 2)
        assertEquals("ok", obtained.getString("status"))
        val card = obtained.getJSONArray("cards").getJSONObject(0)
        assertEquals("insight", card.getString("kind"))
        assertEquals(3000L, card.getJSONObject("summary").getLong("delta"))
        assertEquals("false", web.value("!!document.querySelector('[data-asst-pending]')"))
        assertFalse(ask(web, originalApproval).getBoolean("ok"))
        assertEquals(2, app.assistant.sessions.load(fixture.id)!!.getJSONArray("turns").length())

        send(web, fixture.id, offerQuestion, 3)
        val otherId = fixture.openNew(web)
        val otherSession = send(web, otherId, "那你帮我看看", 1)
        assertEquals("needs_clarification", otherSession.getString("status"))
        assertEquals(0, otherSession.getJSONArray("cards").length())

        openSession(web, fixture.id)
        val reset = send(web, fixture.id, "先不查了，陪我聊聊", 4)
        assertTrue(reset.getBoolean("resetScope"))
        assertEquals(0, reset.getJSONArray("cards").length())
        assertEquals("false", web.value("!!document.querySelector('[data-asst-pending]')"))
        val continueAfterReset = send(web, fixture.id, "继续", 5)
        assertEquals("needs_clarification", continueAfterReset.getString("status"))
        assertEquals(0, continueAfterReset.getJSONArray("cards").length())

        send(web, fixture.id, offerQuestion, 6)
        fixture.seed(today, 900, "餐饮", "补录外卖商户")
        app.changed()
        val afterUpdate = send(web, fixture.id, "那你帮我看看", 7)
        assertEquals("needs_clarification", afterUpdate.getString("status"))
        assertEquals(0, afterUpdate.getJSONArray("cards").length())
        assertEquals(0, transport.calls.get())
    }

    @Test fun ambiguousMerchantChoiceScopesTheRetryWithoutUsingTheModel() = fixture { web, fixture ->
        val transport = RejectingAssistantTransport()
        app.assistant.transport = transport
        val today = LocalDate.now()
        val candidate = "合成验收商户甲店"
        fixture.seed(today, 1730, "餐饮", candidate)
        fixture.seed(today, 9900, "购物", "合成验收商户乙店")
        val question = "本月商户「合成验收商户」支出多少"
        val first = send(web, fixture.id, question, 1)
        assertEquals("needs_clarification", first.getString("status"))
        assertEquals(0, first.getJSONArray("cards").length())
        val selector = "$lastTurn.querySelector('[data-choice-value=\"$candidate\"]')"
        assertEquals(candidate, web.text("$selector.dataset.choiceValue"))
        val choice = request(web, fixture.id, question).put("choiceIndex", 0)
        val encoded = JSONObject.quote(choice.toString())
        assertEquals("false", web.value("JSON.parse(LedgerNative.assistantChoose($encoded, 'merchant', '伪造候选商户')).ok"))
        assertEquals(1, app.assistant.sessions.load(fixture.id)!!.getJSONArray("turns").length())
        web.run("$selector.click()")
        val selected = finished(web, fixture.id, 2)
        assertEquals("ok", selected.getString("status"))
        assertEquals(candidate, selected.getJSONObject("carry").getString("merchant"))
        val card = selected.getJSONArray("cards").getJSONObject(0)
        assertEquals(1730L, card.getJSONObject("totals").getLong("expense"))
        assertEquals(0, transport.calls.get())
    }

    private fun fixture(zeroConfiguration: Boolean = false, body: (WebUiProbe, Fixture) -> Unit) {
        val fixture = Fixture(app)
        val assistant = app.assistant
        val previous = assistant.settings.config()
        val vision = app.visionSettings
        val previousVision = vision.config()
        val previousTransport = assistant.transport
        if (zeroConfiguration) assumeFalse("零配置场景需要隔离测试应用没有预存 API Key", previousVision.hasApiKey)
        try {
            assistant.transport = RejectingAssistantTransport()
            val address = if (zeroConfiguration) "" else service
            val modelName = if (zeroConfiguration) "" else model
            vision.save(false, false, "custom", address, modelName, 0,
                if (zeroConfiguration || previousVision.hasApiKey) null else "harness-synthetic-key")
            assistant.settings.setMode(AssistantMode.AUTO)
            assistant.settings.save(true, !zeroConfiguration, modelName, address, summaryConsent = !zeroConfiguration)
            fixture.id = assistant.sessions.create().getString("id").also(fixture.sessions::add)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                openSession(web, fixture.id)
                body(web, fixture)
            }
        } finally {
            assistant.cancel()
            assistant.transport = previousTransport
            fixture.cleanUp()
            vision.save(previousVision.enabled, previousVision.consent, previousVision.provider, previousVision.baseUrl,
                previousVision.model, previousVision.retries, null)
            if (!previousVision.hasApiKey && !zeroConfiguration) vision.clearApiKey()
            assistant.settings.save(previous.enabled, previous.chatConsent, previous.model,
                previous.consentBaseUrl, previous.summaryConsent)
            assistant.settings.setMode(if (previous.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
            app.changed()
        }
    }

    private fun openSession(web: WebUiProbe, id: String) {
        web.run("document.getElementById('asst-history-open').click()")
        val button = "document.querySelector('.asst-session[data-id=\"$id\"]')"
        web.await(button)
        web.run("$button.click()")
        web.await("!$questionInput.disabled")
    }

    private fun switchMode(web: WebUiProbe, mode: String) {
        web.run("const picker=document.getElementById('asst-mode');picker.value='$mode';picker.dispatchEvent(new Event('change'))")
        web.await("$snapshot.mode === '$mode' && !$questionInput.disabled")
    }

    private fun send(web: WebUiProbe, id: String, question: String, count: Int): JSONObject {
        web.run("$questionInput.value=${JSONObject.quote(question)};document.getElementById('asst-send').click()")
        return finished(web, id, count)
    }

    private fun finished(web: WebUiProbe, id: String, count: Int): JSONObject {
        web.await("document.querySelectorAll('#asst-log .asst-turn').length === $count && !$questionInput.disabled", 20_000)
        return app.assistant.sessions.load(id)!!.getJSONArray("turns").getJSONObject(count - 1).also {
            assertEquals("completed", it.getString("state"))
        }
    }

    private fun request(web: WebUiProbe, id: String, question: String): JSONObject {
        val policy = web.text("$snapshot.policyRevision")
        val session = JSONObject(web.text("LedgerNative.assistantSession(${JSONObject.quote(id)})"))
        return JSONObject().put("sessionId", id).put("question", question).put("policyRevision", policy)
            .put("sessionRevision", session.getString("sessionRevision"))
    }

    private fun ask(web: WebUiProbe, approval: JSONObject): JSONObject = JSONObject(web.text(
        "LedgerNative.assistantAsk(${JSONObject.quote(approval.toString())}, ${JSONObject.quote(approval.getString("question"))})",
    ))

    private class Fixture(private val app: LedgerApp) {
        lateinit var id: String
        val sessions = mutableListOf<String>()
        private val rows = mutableListOf<Long>()

        fun seed(date: LocalDate, amount: Long, category: String, merchant: String, note: String = "") {
            val at = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val record = LedgerRecord(
                capture = Capture(Source.MANUAL, "harness-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, at, null, true, note, true),
                state = RecordState.POSTED,
            )
            rows += app.store.saveEdited(record).id
        }

        fun openNew(web: WebUiProbe): String {
            val previousIds = app.assistant.sessions.sessions().map { it.getString("id") }.toSet()
            web.run("document.getElementById('asst-new').click()")
            web.await("document.querySelectorAll('#asst-log .asst-turn').length === 0")
            return app.assistant.sessions.sessions().map { it.getString("id") }.single { it !in previousIds }.also(sessions::add)
        }

        fun cleanUp() {
            sessions.forEach(app.assistant.sessions::delete)
            rows.forEach(app.store::delete)
        }
    }

    private class RecordingChatTransport : AssistantTransport {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val urls = CopyOnWriteArrayList<String>()
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            urls += url
            bodies += JSONObject(body.toString())
            return JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("role", "assistant").put("content", ANSWER))))
        }

        companion object {
            const val ANSWER = "小拾一直在这里听你说。"
        }
    }
}

/** 记录意外请求，即使应用把传输错误降级为本地回答，测试也会失败。 */
internal class RejectingAssistantTransport : AssistantTransport {
    val calls = AtomicInteger()

    override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> {
        calls.incrementAndGet()
        error("本机问答不应发出流式请求")
    }

    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
        calls.incrementAndGet()
        error("本机问答不应发出模型请求")
    }
}
