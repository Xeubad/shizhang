package net.ankio.ledger.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LifestyleReadQueryTest {
    private fun parse(key: String, direction: String = "EXPENSE") = StatisticsReadQuery.parse(JSONObject()
        .put("from", "2024-02-01").put("through", "2024-03-01").put("reimbursement", "required")
        .put("direction", direction).put("expectedRevision", "123")
        .put("drill", JSONObject().put("type", "categorySmall").put("key", key)))

    @Test fun acceptsExactPathWithEscapesAndInclusiveThresholds() {
        for (key in listOf("""["餐饮/茶,\"水\"_%",1]""", """["餐饮",99999999]""")) {
            assertEquals(key, parse(key).drill!!.key)
        }
    }

    @Test fun smallExpensesCannotRequestIncomeOrAllDirections() {
        for (direction in listOf("", "INCOME")) {
            assertThrows(IllegalArgumentException::class.java) { parse("""["餐饮",500]""", direction) }
        }
    }

    @Test fun rejectsMalformedTuplesAndCoercedOrOutOfRangeCents() {
        val invalid = listOf("[]", "{}", "[1,50]", "[null,50]", "['茶',50]", """["茶",50,1]""", """["茶",50]x""") +
            listOf("0", "-1", "100000000", "1.5", "1.0", "1e2", "\"42\"", "true", "null").map { """["茶",$it]""" }
        for (key in invalid) assertThrows(key, IllegalArgumentException::class.java) { parse(key) }
    }
}
