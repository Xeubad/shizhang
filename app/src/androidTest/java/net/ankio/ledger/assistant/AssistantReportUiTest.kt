package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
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
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AssistantReportUiTest {
    @Test
    fun reportOpensExactCategoryAndAllRecordsInWebView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "助手验收${System.nanoTime().toString().takeLast(8)}"
        val transport = RejectingAssistantTransport()
        val comparison = "这个月标签「$tag」比前三个月同期花多了吗"

        fun seed(date: LocalDate, amount: Long, category: String, merchant: String) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val record = LedgerRecord(
                capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, at, null, true, "备注测试原文", true),
                state = RecordState.POSTED,
                tags = listOf(tag),
            )
            ids += app.store.saveEdited(record).id
        }
        fun shot(web: WebUiProbe, name: String, sheetOpen: Boolean = false) {
            if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
            // 账单节点先于弹层动画就绪，等变形结束再抓屏才能看到完整内容。
            web.await("document.getElementById('sheet').open === $sheetOpen && " +
                "!document.querySelector('#sheet.fluid-pending, #sheet.fluid-active') && " +
                "!document.querySelector('.asst-turn:last-child')?.getAnimations().some(a => a.playState === 'running')")
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            // uiAutomation.takeScreenshot 会漏掉 WebView 的独立合成层（弹层标题整块缺失），
            // 改走 SurfaceFlinger 的 screencap 取真实合成画面。
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screencap -p").use { pfd ->
                    app.openFileOutput("$name.png", 0).use { out ->
                        java.io.FileInputStream(pfd.fileDescriptor).copyTo(out)
                    }
                }
        }

        try {
            for (offset in 1L..3L) seed(month.minusMonths(offset), 12000, "餐饮", "合成历史账单")
            seed(month, 48500, "餐饮/外卖", "合成餐厅")
            seed(month, 16300, "购物", "合成商店")
            seed(month, 6200, "交通", "合成交通")
            seed(month.minusMonths(1), 9500, "交通", "合成上月交通")
            assistant.transport = transport
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.setMode(AssistantMode.AUTO)
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true)
            // 原生仍拒绝缺少策略和会话版本的旧调用。
            assertTrue(assistant.ask(sessionId, "缺少发送快照") != null)
            assertEquals(0, transport.calls.get())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                // 走用户的输入和发送入口，让报告经过正常的保存与轮询链路。
                sendQuestion(web, comparison)
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                val logText = web.text("document.getElementById('asst-log').textContent")
                assertTrue(logText, logText.contains("较前三个月同期月均增加"))
                assertTrue(web.text("document.querySelector('.asst-answer .asst-note').textContent").isNotBlank())
                val explanation = web.text("document.querySelector('.asst-turn:last-child .asst-answer .asst-md').innerText")
                assertTrue(explanation, Regex("""(?<![0-9])710(?:\.00)?\s*元""").containsMatchIn(explanation))
                assertEquals("", web.text("document.getElementById('asst-question').value"))
                assertFalse(logText, logText.contains("[[cards:"))
                val answerOrder = web.value("(() => { const turn=document.querySelector('.asst-turn:last-child'); const answer=turn.querySelector('.asst-answer'); const note=answer.querySelector('.asst-note'); const report=answer.querySelector('.asst-report'); return Boolean(note && report && (note.compareDocumentPosition(report) & Node.DOCUMENT_POSITION_FOLLOWING)) })()")
                assertEquals("说明顺序状态：$answerOrder", "true", answerOrder)
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                assertFalse(web.text("document.querySelector('.asst-report').textContent").contains("超预算"))
                assertEquals("3", web.value("document.querySelectorAll('.asst-report-row').length"))
                web.run("document.getElementById('asst-log').scrollTop=0")
                shot(web, "assistant-report")
                web.run("document.querySelector('.asst-report-row').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===1")
                assertEquals("合成餐厅", web.text("document.querySelector('[data-category-record] b').textContent"))
                assertEquals(true, web.text("document.querySelector('[data-category-record] strong').textContent").contains("485"))
                shot(web, "assistant-report-category", sheetOpen = true)
                web.run("document.querySelector('[data-category-record]').click()")
                web.await("recordPanelOpen")
                web.run("cancelEditor()")
                web.await("!recordPanelOpen && document.querySelectorAll('[data-category-record]').length===1")
                // 旧报告继续保留快照；再次打开明细时汇总应按现时账本重查。
                seed(month, 2000, "餐饮/外卖", "后补合成账单")
                web.run("closeSheet(false);document.querySelector('.asst-report-open').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===4")
                val summaryText = web.text("document.querySelector('#sheet-content .sheet-copy').textContent")
                assertTrue(summaryText, summaryText.contains("4 笔 · ¥ 730"))
                web.await("document.querySelector('#sheet-content .asst-report-update')?.textContent.includes('账本已更新')")
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                val headingCheck = "(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()"
                web.await(headingCheck)
                val headingVisible = web.value(headingCheck)
                val headingMetrics = web.text("""(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("heading=$headingMetrics", headingVisible == "true")
                val closeVisible = web.value("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()""")
                val closeMetrics = web.text("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("close=$closeMetrics", closeVisible == "true")
                shot(web, "assistant-report-all", sheetOpen = true)
                web.run("""document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]').click()""")
                web.await("!document.getElementById('sheet').open")
                assertEquals(0, transport.calls.get())

                // 用户转入闲聊时，模型只收到新问题，不继承本地报告或筛选。
                val chatRequests = CopyOnWriteArrayList<JSONObject>()
                assistant.transport = object : AssistantTransport {
                    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                        chatRequests += JSONObject(body.toString())
                        return chatReply("小拾在呢，慢慢聊。")
                    }
                }
                sendQuestion(web, "谢谢，可以陪我聊聊吗？")
                web.await("document.querySelectorAll('.asst-turn').length===2 && " +
                    "!document.getElementById('asst-question').disabled && " +
                    "document.getElementById('asst-log').textContent.includes('小拾在呢，慢慢聊。')", 20_000)
                val chatBody = chatRequests.single().toString()
                for (hidden in listOf(comparison, tag, "合成餐厅", "合成历史账单", "后补合成账单", "备注测试原文")) {
                    assertFalse("聊天请求泄露本地报告信息 $hidden", chatBody.contains(hidden))
                }
                assertEquals("0", web.value("document.querySelectorAll('.asst-turn:last-child .asst-report').length"))
                assertFalse(web.text("document.getElementById('asst-log').textContent").contains("[[cards:"))
                shot(web, "assistant-report-text")

                // 让下一轮停在传输层，确认点击停止会取消请求并保留刚完成的报告。
                val entered = CountDownLatch(1)
                val cancelled = CountDownLatch(1)
                assistant.transport = object : AssistantTransport {
                    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                        entered.countDown()
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.countDown()
                        }
                    }
                }
                web.run("closeSheet(false)")
                val stoppedQuestion = "你好，可以陪我说说话吗？"
                sendQuestion(web, stoppedQuestion)
                assertTrue("第三轮应进入可控传输", entered.await(10, TimeUnit.SECONDS))
                assertEquals(sessionId, assistant.runningSession)
                web.await("!document.getElementById('asst-stop').hidden && document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-stop').click()")
                assertTrue("停止应取消传输", cancelled.await(10, TimeUnit.SECONDS))
                web.await("!document.getElementById('asst-question').disabled && " +
                    "document.getElementById('asst-log').textContent.includes('本轮已停止')")
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                assertEquals("interrupted", assistant.sessions.load(sessionId)!!.getJSONArray("turns").getJSONObject(2).getString("state"))
                web.run("go('ledger');go('assistant')")
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                assertEquals("true", web.value("JSON.parse(LedgerNative.assistantSnapshot()).progress == null && !document.querySelector('.asst-progress')"))
                // 模拟服务端在版本变化后才返回，旧回答不得成为可追问的历史。
                assistant.transport = object : AssistantTransport {
                    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                        chatRequests += JSONObject(body.toString())
                        app.changed()
                        return chatReply("迟到的旧结论")
                    }
                }
                val lateQuestion = "今天心情不好，想跟你聊聊"
                sendQuestion(web, lateQuestion)
                web.await("document.querySelectorAll('.asst-turn').length===4 && !document.getElementById('asst-question').disabled")
                assertEquals(2, chatRequests.size)
                assertTrue(chatRequests.last().toString().contains(lateQuestion))
                assertFalse(chatRequests.last().toString().contains(stoppedQuestion))
                assertFalse(web.text("document.getElementById('asst-log').textContent").contains("迟到的旧结论"))
                assertEquals("true", web.value("JSON.parse(LedgerNative.assistantSnapshot()).progress == null && !document.querySelector('.asst-progress')"))
                assertEquals("interrupted", assistant.sessions.load(sessionId)!!.getJSONArray("turns").getJSONObject(3).getString("state"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent)
            assistant.settings.setMode(if (priorAssistant.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
            app.changed()
        }
    }

    /** 差额不足一分时页面必须显示涨跌，不能因为取整为 0 就写「持平」。 */
    @Test
    fun subCentDropIsShownAsDecreaseInsteadOfFlat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "微额验收${System.nanoTime().toString().takeLast(8)}"
        val comparison = "这个月标签「$tag」比前三个月同期花多了吗"

        fun seed(date: LocalDate, amount: Long) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                    bill = ParsedBill(amount, Direction.EXPENSE, "微额商户", "餐饮", at, null, true, "", true),
                    state = RecordState.POSTED,
                    tags = listOf(tag),
                )
            ).id
        }

        try {
            // 前三个月合计 4 分，本期 1 分：月均 1.33 分，差额取整为 0，但实际下降 25%。
            for ((offset, amount) in listOf(3L to 1L, 2L to 1L, 1L to 2L)) seed(month.minusMonths(offset), amount)
            seed(month, 1)
            val transport = RejectingAssistantTransport()
            assistant.transport = transport
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.setMode(AssistantMode.AUTO)
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                sendQuestion(web, comparison)
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                val compare = web.text("document.querySelector('.asst-report-compare').textContent")
                assertTrue(compare, compare.contains("减少"))
                assertFalse(compare, compare.contains("持平"))
                assertTrue(compare, compare.contains("25.0%"))
                assertEquals(0, transport.calls.get())
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent)
            assistant.settings.setMode(if (priorAssistant.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
            app.changed()
        }
    }

    /** 账单较多时回答按金额归纳商户，而不是罗列全部流水；截图供人工确认。 */
    @Test
    fun listAnswerSummarizesMerchantsWhenManyRows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "归纳验收${System.nanoTime().toString().takeLast(8)}"

        fun seed(amount: Long, merchant: String) {
            val at = month.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                    bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                    state = RecordState.POSTED,
                    tags = listOf(tag),
                )
            ).id
        }
        fun shot(web: WebUiProbe, name: String) {
            // 该用例专用于人工确认归纳效果，每次运行都留一张图。
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            // 以 shell 身份直接写 /sdcard，宿主机 adb pull 才能取到；应用私有目录对 adb 不可见。
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screencap -p /sdcard/$name.png").close()
        }

        try {
            // 金额从 10 元递增到 100 元，归纳结果应按金额从高到低排列。
            listOf("合成面馆", "合成烧烤", "合成火锅", "合成奶茶", "合成咖啡",
                "合成甜品", "合成水果", "合成早餐", "合成晚饭", "合成夜宵")
                .forEachIndexed { i, merchant -> seed(1000L * (i + 1), merchant) }
            val transport = RejectingAssistantTransport()
            assistant.transport = transport
            assistant.settings.setMode(AssistantMode.LOCAL_ONLY)
            assistant.settings.save(true, false, "", "")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                sendQuestion(web, "这个月标签「$tag」我吃了什么")
                web.await("document.getElementById('asst-log').textContent.includes('主要花在') && " +
                    "!document.getElementById('asst-question').disabled", 20_000)
                val text = web.text("document.getElementById('asst-log').textContent")
                assertTrue(text, text.contains("共查到 10 笔账单"))
                assertTrue(text, text.contains("合计 550.00 元"))
                // 金额最高的三家必须排在最前，不能按流水顺序列举。
                val top = text.substringAfter("主要花在：")
                assertTrue("top=$top", top.startsWith("合成夜宵(100.00元)"))
                assertEquals(0, transport.calls.get())
                shot(web, "assistant-summary")
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent)
            assistant.settings.setMode(if (priorAssistant.localOnly) AssistantMode.LOCAL_ONLY else AssistantMode.AUTO)
            app.changed()
        }
    }

    private fun sendQuestion(web: WebUiProbe, question: String) {
        web.run("document.getElementById('asst-question').value=${JSONObject.quote(question)};document.getElementById('asst-send').click()")
    }

    private fun chatReply(text: String): JSONObject = JSONObject().put("choices", JSONArray().put(
        JSONObject().put("message", JSONObject().put("role", "assistant").put("content", text)),
    ))
}
