package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ui.LedgerWebBridge
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class LifestyleWindowsDbTest {
    private fun JSONObject.rows(field: String) = getJSONArray(field).let { array ->
        List(array.length()) { array.getJSONObject(it) }
    }

    @Test fun thirtyDayDrillMatchesPositiveSmallExpensesWhileCalendarMonthsIgnoreReimbursement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "lifestyle-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            val view = LedgerReadView(store)
            val db = store.writableDatabase
            val today = LocalDate.of(2024, 3, 1)
            fun start(date: String) = LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val last = start("2024-03-02") - 1
            fun row(uid: String, cents: Long, at: Long = last, category: String = "餐饮/茶", required: Boolean = true,
                    state: String = "POSTED", direction: String = "EXPENSE") {
                db.execSQL("""INSERT INTO records(uid,source,origin,raw_text,received_at,amount,direction,merchant,category,
                    occurred_at,reliable,time_explicit,state,reason,note,requires_reimbursement)
                    VALUES(?,'MANUAL','manual','',?,?,?,'',?,?,1,1,?,'','',?)""",
                    arrayOf<Any>(uid, at, cents, direction, category, at, state, if (required) 1 else 0))
            }
            val asset = store.saveAccount(LedgerAccount(name = "钱包", amountCents = -25))
            val debt = store.saveAccount(LedgerAccount(name = "信用卡", amountCents = 1_234,
                type = AccountType.LIABILITY, includedInAssets = false))
            row("too-early", 10, start("2023-12-01") - 1)
            row("dec", 20, start("2023-12-01"))
            row("jan", 30, start("2024-02-01") - 1)
            row("first", 500, start("2024-02-01"))
            row("leap", 1, start("2024-02-29"))
            row("last", 200)
            row("parent", 90, category = "餐饮")
            row("not-required", 100, required = false)
            row("large", 501)
            row("zero", 0)
            row("negative", -100)
            row("income", 70, direction = "INCOME")
            row("review", 80, state = "REVIEW")
            row("deleted", 85)
            db.execSQL("INSERT INTO record_deletions SELECT id,9223372036854775807 FROM records WHERE uid='deleted'")
            row("tomorrow", 60, last + 1)

            val result = view.lifestyleWindows(today, 500, "required")
            fun JSONObject.summary(field: String) = rows(field).associate {
                (it.optString("month") + it.getString("name")) to (it.getLong("amount") to it.getInt("count"))
            }
            assertEquals(mapOf("餐饮/茶" to (701L to 3), "餐饮" to (90L to 1)), result.summary("latte"))
            assertEquals(mapOf("2023-12餐饮/茶" to (20L to 1), "2024-01餐饮/茶" to (30L to 1),
                "2024-02餐饮/茶" to (501L to 2), "2024-03餐饮/茶" to (801L to 3),
                "2024-03餐饮" to (90L to 1)), result.summary("months"))
            val other = view.lifestyleWindows(today, 500, "notRequired")
            assertEquals(mapOf("餐饮/茶" to (100L to 1)), other.summary("latte"))
            assertEquals(result.summary("months"), other.summary("months"))
            val accounts = result.rows("accounts").associateBy { it.getString("uid") }
            assertEquals("钱包", accounts.getValue(asset.uid).getString("name"))
            assertEquals("ASSET", accounts.getValue(asset.uid).getString("type"))
            assertEquals(-25L, accounts.getValue(asset.uid).getLong("amountCents"))
            assertTrue(accounts.getValue(asset.uid).getBoolean("includedInAssets"))
            assertEquals("LIABILITY", accounts.getValue(debt.uid).getString("type"))
            assertEquals(1_234L, accounts.getValue(debt.uid).getLong("amountCents"))
            assertFalse(accounts.getValue(debt.uid).getBoolean("includedInAssets"))

            val drill = StatisticsReadQuery.Drill("categorySmall", """["餐饮/茶",500]""")
            val query = StatisticsReadQuery("2024-02-01", "2024-03-01", "required", "EXPENSE", drill, null, "test")
            val records = view.statisticsDimensionRecords(query).rows("records")
            assertEquals(listOf("last", "leap", "first"), records.map { it.getString("uid") })
            assertEquals(701L, records.sumOf { it.getLong("statisticalAmountCents") })
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun bridgeRejectsInvalidInputsAndDoesNotReturnDataForAStaleRevision() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var bridge: LedgerWebBridge
            scenario.onActivity { bridge = LedgerWebBridge(it) }
            val today = LocalDate.now().toString()
            fun request(date: String = today, cents: Long = 1, filter: String = "", revision: String = bridge.statisticsRevision()) =
                JSONObject(bridge.lifestyleWindows(date, cents, filter, revision))
            assertFalse(request(date = "2024-02-30").getBoolean("ok"))
            assertFalse(request(date = LocalDate.now().minusDays(1).toString()).getBoolean("ok"))
            assertFalse(request(cents = 0).getBoolean("ok"))
            assertFalse(request(cents = 100_000_000).getBoolean("ok"))
            assertFalse(request(filter = "all").getBoolean("ok"))
            assertFalse(request(revision = "").getBoolean("ok"))
            val stale = request(revision = "0".repeat(32))
            assertTrue(stale.getBoolean("reset"))
            assertFalse(stale.has("months") || stale.has("accounts") || stale.has("latte"))
            val current = bridge.statisticsRevision()
            val valid = request(cents = 99_999_999, revision = current)
            assertTrue(valid.toString(), valid.getBoolean("ok"))
            assertEquals(current, valid.getString("revision"))
            assertTrue(valid.has("months") && valid.has("accounts") && valid.has("latte"))
        }
    }
}
