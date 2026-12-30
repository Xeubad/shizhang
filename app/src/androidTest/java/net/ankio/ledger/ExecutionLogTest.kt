package net.ankio.ledger

import android.app.Notification
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.*
import net.ankio.ledger.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ExecutionLogTest {
    private val app get()=ApplicationProvider.getApplicationContext<LedgerApp>()
    private fun logTest(clockStep:Long=0,body:(ExecutionLog,(Long)->Unit)->Unit) {
        val name="execution-test-${UUID.randomUUID()}.db";var clock=1_800_000_000_000L
        val log=ExecutionLog(app,name) { clock.also { clock+=clockStep } }
        try { body(log) { clock+=it } } finally { log.close();app.deleteDatabase(name) }
    }
    /** 识别失败事件由 CaptureProcessor 在协程里落盘，慢机器上可能晚于 processPrepared 返回；
     *  直接读一次快照会偶发漏读（CI 上红过一次），这里给 3 秒余量再断言。 */
    private fun awaitEvent(timeoutMs:Long=3_000,predicate:(JSONObject)->Boolean):JSONObject? {
        val deadline=SystemClock.elapsedRealtime()+timeoutMs
        while(true) {
            val events=app.executionLog.snapshot().getJSONArray("events")
            for(index in 0 until events.length()) {
                val event=events.getJSONObject(index)
                if(predicate(event))return event
            }
            if(SystemClock.elapsedRealtime()>=deadline)return null
            Thread.sleep(50)
        }
    }
    @Test fun automaticWechatDiagnosticsNeverInterruptPaymentCapture()=logTest { log,_ ->
        log.start()
        log.event("payment_auto","page_probe","matched",JSONObject().put("textCount",8))
        assertTrue(log.snapshot().toString().contains("payment_auto"))
    }
    @Test fun activeDiagnosticsPreserveRecognitionFailureAndFinishTheTask()=runBlocking {
        val id=app.tasks.create(Source.IMAGE,"synthetic failure")
        val failure=net.ankio.ledger.ocr.RecognitionException("图片无法识别")
        val client=net.ankio.ledger.ocr.OcrClient(app,
            net.ankio.ledger.ocr.RecognitionBackend { _,_,_,_,_,_ -> throw failure })
        try {
            app.executionLog.start()
            val actual=runCatching {
                net.ankio.ledger.capture.CaptureProcessor(app,client)
                    .processPrepared(byteArrayOf(1),Source.IMAGE,"synthetic failure",id) { true }
            }.exceptionOrNull()
            assertSame("Diagnostics must preserve the original recognition error",failure,actual)
            assertEquals("FAILED",app.tasks.status(id))
            assertEquals(failure.userMessage,app.tasks.message(id))
            assertNotNull("Diagnostics must record the failed local model stage",
                awaitEvent { event ->
                    event.getString("channel")=="model" && event.getString("stage")=="local" && event.getString("outcome")=="failed"
                })
        } finally { app.tasks.delete(id);app.executionLog.clear() }
    }
    @Test fun diagnosticsRecordEventsWhenClockAdvancesBetweenReads()=logTest(clockStep=1) { log,_ ->
        log.start()
        assertTrue("Diagnostics must start when consecutive clock reads differ by 1 ms",log.active())
        log.event("model","local","failed")

        val snapshot=log.snapshot()
        assertEquals(ExecutionLog.DURATION,snapshot.getLong("until")-snapshot.getLong("startedAt"))
        val events=snapshot.getJSONArray("events")
        assertEquals(2,events.length())
        val failure=events.getJSONObject(1)
        assertEquals("model",failure.getString("channel"))
        assertEquals("local",failure.getString("stage"))
        assertEquals("failed",failure.getString("outcome"))
    }
    @Test fun loggingIsOptInExpiresAfter15MinutesAndCanBeCleared()=logTest { log,advance ->
        log.event("system","test","disabled");assertEquals(0,log.snapshot().getJSONArray("events").length())
        log.start()
        advance(-1);assertFalse(log.active())
        advance(1);assertTrue(log.active());log.event("payment_auto","test","received")
        advance(ExecutionLog.DURATION-1);assertTrue(log.active())
        advance(1);assertFalse(log.active())
        val count=log.snapshot().getJSONArray("events").length();log.event("payment_auto","test","expired")
        assertEquals(count,log.snapshot().getJSONArray("events").length())
        advance(86_400_001);assertEquals(0,log.snapshot().getJSONArray("events").length())
        log.start();log.clear();assertFalse(log.active());assertEquals(0,log.snapshot().getJSONArray("events").length())
    }
    @Test fun logIsBoundedAndSurvivesReopening()=logTest { log,_ ->
        log.start();repeat(ExecutionLog.MAX_EVENTS+20) { log.event("payment_auto","received","synthetic-$it") }
        val snapshot=log.snapshot();assertEquals(ExecutionLog.MAX_EVENTS,snapshot.getJSONArray("events").length())
        assertFalse(snapshot.toString().contains("synthetic-0\""));assertTrue(snapshot.toString().contains("synthetic-319"))
        val reopened=ExecutionLog(app,java.io.File(log.readableDatabase.path).name)
        try { assertEquals(ExecutionLog.MAX_EVENTS,reopened.snapshot().getJSONArray("events").length()) } finally { reopened.close() }
    }
    @Test fun ringBufferRecordsAlwaysIsBoundedExpiresAndClears()=logTest { log,advance ->
        assertFalse(log.active())
        repeat(ExecutionLog.MAX_RING_EVENTS + 15) {
            log.recordRing("model","queue","failed-$it",JSONObject().put("idx",it))
        }
        // Inactive debug session keeps events empty while ringBuffer holds the bounded tail.
        assertEquals(0,log.snapshot().getJSONArray("events").length())
        val ring=log.ringSnapshot().getJSONArray("events")
        assertEquals(ExecutionLog.MAX_RING_EVENTS,ring.length())
        assertFalse(ring.toString().contains("failed-0\""))
        assertTrue(ring.toString().contains("failed-${ExecutionLog.MAX_RING_EVENTS + 14}"))

        // When debug session is active, recordRing also mirrors into events.
        log.start()
        log.recordRing("assistant","turn","failed",JSONObject().put("errorType","IOException"))
        assertTrue(log.snapshot().getJSONArray("events").toString().contains("IOException"))

        // Expires after 24h and clears cleanly.
        advance(ExecutionLog.RETENTION_MS + 1)
        assertEquals(0,log.ringSnapshot().getJSONArray("events").length())
        log.recordRing("system","capture_service","runtime_restore_failed")
        assertEquals(1,log.ringSnapshot().getJSONArray("events").length())
        log.clear()
        assertEquals(0,log.ringSnapshot().getJSONArray("events").length())
    }
    @Test fun reportContainsPermissionTruthAndNoApiKey() {

        try {
            val report=JSONObject(RecognitionDiagnostics.encode(app));assertEquals(3,report.getInt("version"))
            assertTrue(report.has("appVersionCode"))
            assertTrue(report.has("execution"));assertTrue(report.has("ringBuffer"))
            assertTrue(report.has("crashSummary"));assertTrue(report.has("sanitization"))
            val sanitization=report.getJSONObject("sanitization")
            assertEquals("strict",sanitization.getString("level"))
            assertFalse(sanitization.getBoolean("containsScreenshots"))
            assertFalse(sanitization.getBoolean("containsBills"))
            assertFalse(sanitization.getBoolean("containsCredentials"))
            val permissions=report.getJSONObject("permissions")
            assertFalse(permissions.has("receiveSms"));assertFalse(permissions.has("notificationListenerConnected"))
            assertFalse(permissions.getJSONArray("requestedPermissions").toString().contains("android.permission.RECEIVE_SMS"))
            assertEquals("battery_system_detected_oem_user_confirmed",permissions.getJSONObject("backgroundConfirmations").getString("verification"))
            assertFalse(report.toString().contains("synthetic-never-export-key"))
        } finally { app.recognitionSession.invalidate() }
    }
}
