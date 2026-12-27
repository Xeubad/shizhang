package net.ankio.ledger.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLedgerIntentTest {
    @Test fun everydayPhrasingPlansAnAnalysisWithoutDiscardingThePeriod() {
        val savings = LocalLedgerIntent.parse("帮我分析一下最近为什么存不下来钱")
        assertTrue(savings.toString(), savings is LocalIntent.Analysis)
        assertEquals("savings", (savings as LocalIntent.Analysis).goal)
        assertEquals(30, savings.arguments["days"])
        for (question in listOf("为什么这个月花这么多？", "这个月为什么花得多，哪里能省？", "本月为什么花费增加了")) {
            val result = query(question)
            assertEquals("attribution", result.arguments["kind"])
            assertEquals("this_month", result.arguments["period"])
        }
        assertTrue(LocalLedgerIntent.parse("为什么这个月花这么多，只算工作日？") is LocalIntent.Clarify)
    }

    @Test fun asksForTodaysSpending() {
        assertEquals(
            LocalIntent.Query("ledger_summary", mapOf("period" to "today", "direction" to "expense", "metric" to "amount")),
            LocalLedgerIntent.parse("今天花了多少？"),
        )
    }

    @Test fun preservesDateRangeCategoryAndAmountInQuery() {
        val result = query("从2026年12月1日到2026年12月5日，餐饮支出100元以上的明细")
        assertEquals("ledger_list", result.tool)
        assertEquals("2026-12-01", result.arguments["from"])
        assertEquals("2026-12-05", result.arguments["through"])
        assertEquals("餐饮", result.arguments["category"])
        assertEquals(10_000L, result.arguments["amountMin"])
    }

    @Test fun understandsNaturalAndRollingPeriods() {
        assertEquals(7, query("最近七天收入有几笔").arguments["days"])
        assertEquals(6, query("近半年按月看支出走势").arguments["months"])
        assertEquals("last_quarter", query("上季度支出多少").arguments["period"])
        assertEquals("05-01", query("5月1号支出多少").arguments["through"])
        assertEquals("2025-02-05", query("2025年2月1日到2月5日花了多少").arguments["through"])
        assertEquals("2025-12-28", query("12月28日到2026年1月2日花了多少").arguments["from"])
        assertEquals("2026-01-02", query("2025年12月28日到1月2日花了多少").arguments["through"])
    }

    @Test fun keepsRankingAndDetailSortingDistinct() {
        val ranking = query("本月餐饮排行")
        assertEquals("ledger_breakdown", ranking.tool)
        assertEquals("category", ranking.arguments["groupBy"])
        assertEquals("餐饮", ranking.arguments["category"])
        val largest = query("这个月支出最多的 3 笔")
        assertEquals("ledger_list", largest.tool)
        assertEquals("amount", largest.arguments["sort"])
        assertEquals(3, largest.arguments["limit"])
        assertEquals("latest", query("最近几笔").arguments["sort"])
    }

    @Test fun preservesExplicitMerchantAccountAndSubcategory() {
        assertEquals("江南餐厅", query("本月在江南餐厅花了多少").arguments["merchant"])
        assertEquals("交通/打车", query("上月交通/打车花了多少").arguments["category"])
        assertEquals("旅行卡", query("账户「旅行卡」本月支出多少").arguments["account"])
        assertEquals(LocalIntent.Account("旅行卡"), LocalLedgerIntent.parse("旅行卡账户现在还有多少？"))
    }

    @Test fun keepsComparisonsScoped() {
        val monthly = query("本月餐饮和上月同期比")
        assertEquals("ledger_compare", monthly.tool)
        assertEquals("this_month", monthly.arguments["period"])
        assertEquals("餐饮", monthly.arguments["category"])
        assertFalse("_basePeriod" in query("这个月和上个月比").arguments)
        assertEquals("last_month", query("这个月和整个上月比").arguments["_basePeriod"])
        val tagged = query("这个月标签「唯一标签」比前三个月同期花多了吗")
        assertEquals("recent_three_months", tagged.arguments["baseline"])
        assertEquals(listOf("唯一标签"), tagged.arguments["tags"])
        val ranges = query("2026-12-01到2026-12-05和2026-11-01到2026-11-05相比支出多少")
        assertEquals("ledger_compare", ranges.tool)
        assertEquals("2026-11-01", ranges.arguments["baseFrom"])
        assertEquals("2026-11-05", ranges.arguments["baseThrough"])
    }

    @Test fun supportsSevenKindsOfSpendingInsightAndTwoCombinedAnalyses() {
        val cases = mapOf(
            "这个月支出为什么变多了" to "attribution",
            "是买得多还是单次更贵" to "frequency",
            "本月预算还剩多少" to "budget",
            "预计月底会花多少钱" to "forecast",
            "最近30天有没有异常大额支出" to "anomaly",
            "看看有没有订阅扣费" to "recurring",
            "本月有重复记账吗" to "duplicate",
        )
        cases.forEach { (phrase, kind) ->
            val result = query(phrase)
            assertEquals(phrase, "ledger_insight", result.tool)
            assertEquals(phrase, kind, result.arguments["kind"])
        }
        assertEquals("savings", (LocalLedgerIntent.parse("最近为什么存不下钱") as LocalIntent.Analysis).goal)
        assertEquals("budget_outlook", (LocalLedgerIntent.parse("预算能撑到月底吗") as LocalIntent.Analysis).goal)
    }

    @Test fun checksBareSubjectsAndPaysAttentionToDirection() {
        assertEquals("海底捞", query("这个月海底捞花了多少").arguments["_subject"])
        assertEquals("比亚迪", query("本月比亚迪花了多少").arguments["_subject"])
        assertEquals("ledger_list", query("今天交通").tool)
        assertEquals("income", query("这个月收入多少").arguments["direction"])
        assertEquals("both", query("本月结余").arguments["metric"])
        assertEquals("火锅", query("这个月我吃了火锅吗").arguments["keyword"])
    }

    @Test fun onlyInheritsWhenQuestionRefersToLastScope() {
        val followUp = query("那上个月呢", hasScope = true)
        assertTrue(followUp.inherit)
        assertEquals("", followUp.tool)
        assertEquals("last_month", followUp.arguments["period"])
        assertEquals(LocalIntent.Unknown, LocalLedgerIntent.parse("那你帮我看看", hasScope = true))
        assertFalse(query("上个月餐饮明细", hasScope = true).inherit)
        val exclusion = query("排除交通", hasScope = true)
        assertTrue(exclusion.inherit)
        assertEquals(listOf("交通"), exclusion.arguments["exclude"])
        assertTrue(query("是买得多还是单次更贵", hasScope = true).inherit)
    }

    @Test fun doesNotRunUnrecognizedOrConflictingConstraints() {
        listOf(
            "本月和今天支出多少", "本月工作日下班后支出多少", "本月排除交通和餐饮花了多少",
            "本月支出最少的几笔", "上个月旅行卡账户余额多少", "还剩多少", "最近0天花了多少",
            "2026-02-30花了多少", "本月支出100元以下和200元以上的明细", "那上个月呢", "只看刚才第一项",
            "本月同比花了多少", "本月负100元以上的明细", "今天支出和收入多少", "本月100美元以上的明细",
            "本周一花了多少钱", "本月15号支出多少",
        ).forEach { assertTrue(it, LocalLedgerIntent.parse(it) is LocalIntent.Clarify) }
        assertEquals(LocalIntent.Unknown, LocalLedgerIntent.parse("最近压力大，总忍不住点外卖"))
        assertEquals(LocalIntent.Unknown, LocalLedgerIntent.parse("先不查了，陪我聊聊", hasScope = true))
    }

    private fun query(question: String, hasScope: Boolean = false): LocalIntent.Query {
        val intent = LocalLedgerIntent.parse(question, hasScope)
        assertTrue("$question → $intent", intent is LocalIntent.Query)
        return intent as LocalIntent.Query
    }
}
