package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MerchantSceneDbTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dbName = "merchant-scenes-${UUID.randomUUID()}.db"
    private val store = LedgerStore(context, dbName)
    private val name = "合成便利店(东门店)"
    private val key = requireNotNull(MerchantNames.key(name))
    private val expense = Direction.EXPENSE
    private var amount = 1000L

    @After fun close() {
        store.close()
        context.deleteDatabase(dbName)
    }

    private fun post(clue: String = "", merchant: String = name, review: Boolean = false): LedgerRecord {
        val capture = Capture(Source.OCR, PaymentApps.WECHAT, "付款成功\n广告：礼盒", System.currentTimeMillis())
        val bill = ParsedBill(++amount, expense, merchant, "其他支出", capture.receivedAt, UUID.randomUUID().toString(),
            true, "", sceneClues = listOf(clue).filter { it.isNotEmpty() })
        return (store.ingest(capture, bill, requireReview = review) as IngestResult.Saved).record
    }

    private fun action(type: String, path: String = "购物", id: String = "") = JSONObject()
        .put("key", key).put("direction", expense.name).put("opId", UUID.randomUUID().toString())
        .put("expectedRev", store.knowledge.snapshot().first).put("action", type).put("confirmed", true)
        .put("sceneId", id).put("path", path).put("keywords", JSONArray().put("礼盒"))

    @Test fun confirmedRulesOnlyAffectFutureMatchingPurchasesAndNeverTrainHistory() {
        val original = post("礼盒")
        val pick = ChoiceIntent("pick", original.uid, original.revision, Key(expense, "购物"), ChoiceOrigin.RESULT, true)
        store.updateBillCategory(original.id, pick, categoryOnce = true)
        val initial = requireNotNull(store.get(original.id))
        val save = action("SCENE_SAVE").put("recordId", initial.id).put("recordUid", initial.uid)
        val bad = JSONObject(save.toString()).put("recordUid", "stale")
        assertTrue(runCatching { store.knowledge.action(bad) }.isFailure)
        assertTrue(runCatching { store.knowledge.action(JSONObject(save.toString()).put("path", "餐饮")) }.isFailure)
        assertNull(store.merchantProfile(key, expense))
        val saved = store.knowledge.action(save)
        val data = saved.getJSONObject("data")
        assertEquals("", data.getString("path"))
        val id = data.rows("scenes").single().getString("id")
        assertEquals(saved.toString(), store.knowledge.action(save).toString())
        assertTrue(runCatching { store.knowledge.action(save.put("keywords", JSONArray().put("别的"))) }.isFailure)
        store.knowledge.action(action("SET", "餐饮"))
        val before = store.categoryHistory(name, expense)
        assertEquals("购物", post("新春礼盒", "合成便利店（东门店）").bill.category)
        assertEquals(before, store.categoryHistory(name, expense))
        assertEquals("餐饮", store.merchantPreference(key, expense)?.path)
        assertEquals("餐饮", post().bill.category)
        assertEquals("其他支出", post("礼盒", "合成便利店(西门店)").bill.category)
        assertEquals("购物", store.get(initial.id)?.bill?.category)
        store.knowledge.action(action("SCENE_SAVE", "交通/打车", id))
        assertEquals("交通/打车", store.saveEdited(post("礼盒", review = true)).bill.category)
        store.setCategoryDisabled(expense, "交通", true)
        assertEquals("餐饮", post("礼盒").bill.category)
        store.knowledge.action(action("SCENE_DELETE", id = id))
        assertTrue(store.knowledge.snapshot().second.getJSONObject(0).rows("scenes").isEmpty())
        store.knowledge.action(action("SCENE_SAVE"))
        store.knowledge.action(action("FORGET"))
        store.knowledge.action(action("SET", "餐饮"))
        assertEquals("餐饮", post("礼盒").bill.category)
    }

    @Test fun oneOffCardAndEditorDoNotReplaceExplicitDefaultOrContributeEvidence() {
        val original = post()
        assertTrue(store.updateBillCategory(original.id, original.uid, "餐饮"))
        val row = requireNotNull(store.get(original.id))
        val card = ChoiceIntent("once", row.uid, row.revision, Key(expense, "购物"), ChoiceOrigin.RESULT, true)
        val receipt = store.updateBillCategory(row.id, card, categoryOnce = true)
        assertFalse(receipt.learned)
        assertEquals(receipt, store.updateBillCategory(row.id, card, categoryOnce = true))
        assertTrue(runCatching { store.updateBillCategory(row.id, card) }.isFailure)
        assertEquals("购物", store.get(row.id)?.bill?.category)
        val next = post()
        val edit = ChoiceIntent("edit", next.uid, next.revision, Key(expense, "交通"), ChoiceOrigin.EDIT, true)
        val edited = next.copy(bill = next.bill.copy(category = "交通"))
        val result = store.saveWithRequest(edited, null, false, edit, edit.editRequest(edited, null, false), categoryOnce = true)
        assertEquals("交通", result.bill.category)
        assertTrue(store.categoryHistory(name, expense).isEmpty())
        assertEquals("餐饮", store.merchantPreference(key, expense)?.path)
    }
}
