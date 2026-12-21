package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.capture.RecognitionTiming
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PaymentTimingAndSceneUiTest {
    @Test fun opensHistoryAndEditsOneBillWithoutChangingMerchantDefault() {
        val app = ApplicationProvider.getApplicationContext<LedgerApp>()
        requireDeviceQaTarget(app)
        val name = "合成食堂${UUID.randomUUID().toString().take(8)}"
        val key = requireNotNull(MerchantNames.key(name))
        val at = System.currentTimeMillis()
        val origin = "payment_auto:${PaymentApps.ALIPAY}"
        val record = (app.store.ingest(Capture(Source.OCR, origin, "合成样本", at),
            ParsedBill(1234, Direction.EXPENSE, name, "餐饮", at, UUID.randomUUID().toString(), true, "")) as IngestResult.Saved).record
        val task = app.tasks.create(Source.OCR, origin)
        try {
            assertTrue(app.tasks.update(task, "SUCCEEDED", "已记账", record.id))
            var clock = 1020L
            val timing = RecognitionTiming(1000, 1005) { clock }
            timing.enter(RecognitionTiming.Stage.INFERENCE)
            clock += 5170
            timing.enter(RecognitionTiming.Stage.FEEDBACK)
            clock += 10
            timing.visible()
            assertTrue(app.tasks.savePaymentTiming(task, timing.snapshot()))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('settings'); document.getElementById('timing-entry').click()")
                web.await("document.querySelector('[data-timing-id=\"$task\"]')?.textContent.includes('5.20 秒')")
                web.run("document.querySelector('[data-timing-id=\"$task\"] summary').click()")
                web.await("document.querySelector('.pt-detail[open] .pt-stage')?.offsetHeight > 0")
                web.run("closeSheet(false); openRecord(${record.id})")
                web.await("document.getElementById('payment-timing-detail').textContent.includes('5.20 秒')")
                web.run("setRecordCategory('EXPENSE','交通/打车',true); document.getElementById('record-remember-scene').click(); submitDraft()")
                web.await("document.getElementById('scene-keywords') && document.getElementById('sheet-content').textContent.includes('$name')")
                web.run("document.getElementById('scene-cancel').click()")
                assertEquals("交通/打车", app.store.get(record.id)?.bill?.category)
                assertEquals("餐饮", app.store.merchantCategory(key, Direction.EXPENSE))
                assertNull(app.store.merchantPreference(key, Direction.EXPENSE))
            }
        } finally {
            app.tasks.delete(task)
            app.store.delete(record.id)
            MerchantProfiles.delete(app.store.writableDatabase, key, Direction.EXPENSE)
            app.changed()
        }
    }
}
