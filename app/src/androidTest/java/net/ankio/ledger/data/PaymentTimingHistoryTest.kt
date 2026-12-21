package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.capture.RecognitionTiming
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.Source
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PaymentTimingHistoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val namespace = "timing-${UUID.randomUUID()}"
    private val name = "$namespace-tasks.db"
    private val images = ScreenshotStore(context, namespace)
    private var tasks = RecognitionTasks(context, name, images)
    private val alipay = "payment_auto:${PaymentApps.ALIPAY}"
    private val wechat = "payment_auto:${PaymentApps.WECHAT}"

    @After fun close() {
        tasks.close()
        images.close()
        context.deleteDatabase(name)
        context.deleteDatabase("$namespace.db")
        File(context.filesDir, namespace).deleteRecursively()
        context.getSharedPreferences("${namespace}_policy", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun task(origin: String, record: Long?, status: String = "SUCCEEDED", message: String = "合成测试账单"): Long {
        val id = tasks.create(Source.OCR, origin)
        assertTrue(tasks.update(id, status, message, record))
        return id
    }

    @Test fun eachChannelHasItsOwnWindowAndOldBillsStillHaveDetail() {
        val old = task(wechat, 1)
        tasks.diagnose(old, "timing", "captured_age_ms=30")
        tasks.writableDatabase.execSQL("UPDATE tasks SET created_at=100 WHERE id=?", arrayOf(old))
        val first = task(alipay, 2)
        tasks.diagnose(first, "stage", "finished")
        val timer = RecognitionTiming(100, 112) { 132 }
        timer.enter(RecognitionTiming.Stage.FEEDBACK)
        timer.visible()
        tasks.savePaymentTiming(first, timer.snapshot())
        for (id in 3L..22L) task(alipay, id)
        task("shake:${PaymentApps.WECHAT}", 23)
        task("payment_auto:${PaymentApps.TAOBAO}", 24)
        task(wechat, 25, "FAILED")
        task(wechat, 1, "DUPLICATE")
        task(wechat, 2) // 重新关联的任务不能顶替原支付宝账单。
        task(wechat, 26, "REVIEW")
        task(wechat, 27, message = "已手动补录账单")
        task(wechat, null)
        tasks.close()
        tasks = RecognitionTasks(context, name, images)

        val history = tasks.paymentTimingHistory()
        val rows = (0 until history.length()).map { history.getJSONObject(it) }
        assertEquals((22L downTo 3L).toList(), rows.filter { it.getString("channel") == "alipay" }.map { it.getLong("recordId") })
        val legacy = rows.single { it.getString("channel") == "wechat" }
        assertEquals(old, legacy.getLong("id"))
        assertTrue(legacy.has("timing") && legacy.isNull("timing"))
        assertEquals(100L, legacy.getLong("createdAt"))
        assertFalse(history.toString().contains("合成测试账单"))
        val detail = tasks.paymentTimingForRecord(2)!!
        assertEquals(first, detail.getLong("id"))
        assertEquals(32L, detail.getJSONObject("timing").getLong("endToEndMs"))
        assertEquals("finished", tasks.metadataForRecords(setOf(2)).getJSONObject(0).getJSONObject("diagnostic").getString("stage"))
        assertNull(tasks.paymentTimingForRecord(23))
        assertNull(tasks.paymentTimingForRecord(27))
        tasks.deleteForRecord(2)
        assertNull(tasks.paymentTimingForRecord(2))
    }
}
