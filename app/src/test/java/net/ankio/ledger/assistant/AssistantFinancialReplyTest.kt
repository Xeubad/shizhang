package net.ankio.ledger.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantFinancialReplyTest {
    private fun summary(direction: String = "") = JSONObject("""{
        "kind":"summary", "filters":[{"label":"日期","value":"2026-12-01 至 2026-12-15"}],
        "totals":{"expense":1001,"expenseCount":2,"income":2900,"incomeCount":1},
        "detail":{"direction":"$direction"}
    }""")

    @Test fun chatKeepsEverydayNumbersButDropsUnsupportedMoneyAndWrites() {
        val intro = "元气满满！我爱二次元。今天是第一天。可以陪你聊5分钟。一起看看账单。"
        assertEquals(intro, AssistantNumbers.withoutUnverifiedClaims(intro + "上月花了９元。已帮你删除。上涨3%。"))
        assertEquals("", AssistantNumbers.withoutUnverifiedClaims("你有十笔收入。还剩￥８。已记好了。"))
    }

    @Test fun preservesPlayfulLanguageAndRejectsUnknownScopeDirectionAndActions() {
        val answer = AssistantNumbers.financialReply(
            "小拾把算盘拨得噼啪响啦！昨天收入 10.01 元。主要是打车。已删除。https://example.test/。别太苛责自己呀。",
            listOf(summary("EXPENSE")),
        )
        assertTrue(answer, answer.startsWith("小拾把算盘拨得噼啪响啦！"))
        assertTrue(answer, answer.endsWith("别太苛责自己呀。"))
        assertTrue(answer, "支出 10.01 元（2 笔）" in answer)
        assertFalse(answer, listOf("昨天", "收入", "打车", "删除", "http").any(answer::contains))
    }

    @Test fun incomeOnlyHasNoInventedTrendWhenComparisonFails() {
        val answer = AssistantNumbers.financialReply("支出翻倍了。收入增加 29 元。", listOf(summary("INCOME")), true)
        assertTrue(answer, "收入 29 元" in answer && "无法比较" in answer)
        assertFalse(answer, listOf("翻倍", "增加", "支出").any(answer::contains))
    }

    @Test fun reportUsesCategoryDeltaNotCategoryTotalOrUnverifiedCause() {
        val report = JSONObject("""{"kind":"report","current":71000,"base":12000,"delta":59000,
            "rows":[{"name":"餐饮","amount":48500,"delta":36500}]}""")
        val answer = AssistantNumbers.financialReply("小拾查好啦！支出减少 590 元。因为聚餐。", listOf(report))
        assertTrue(answer, "710.00 元" in answer && "增加 590.00 元" in answer && "餐饮" in answer && "365.00 元" in answer)
        assertFalse(answer, "聚餐" in answer || "减少" in answer)
    }

    @Test fun identityAndInvitationAreNotLedgerClaims() {
        val answer = "我是小拾，陪你一起看账单的二次元小管家！辛苦啦，先缓一缓。想聊聊，还是想一起看看外卖账单？"
        for (phrase in listOf(answer, "我是小拾，陪你一起看账单呀！", "我是你的账本小管家", "咱们一起聊聊今天的消费习惯吧", "我是小拾！元气满满的小管家来陪账本主人啦")) {
            assertEquals(phrase, AssistantNumbers.withoutUnverifiedClaims(phrase))
        }
        assertEquals("", AssistantNumbers.withoutUnverifiedClaims("本月还剩9999元。花了两百。"))
        val reply = AssistantNumbers.financialReply("今天也一起加油！支出 88 元。", listOf(summary()))
        assertTrue(reply, reply.startsWith("今天也一起加油！"))
    }

    @Test fun privateBudgetUsesOnlyLocalAmountsAndOneLocalSuggestion() {
        val budget = JSONObject("""{"kind":"insight","insightKind":"budget","explanation":"月预算 500 元，已用 4 元，剩余 496 元。"}""")
        val answer = AssistantNumbers.financialReply("你还剩999元。餐饮是主因。建议减少打车。", listOf(budget))
        assertTrue(answer, "剩余 496 元" in answer && "固定开销" in answer)
        assertFalse(answer, "999" in answer || "餐饮" in answer || "打车" in answer)
    }

    @Test fun namesFollowLocalRankingAndNoUnsupportedPurchaseSurvives() {
        val card = JSONObject("""{"kind":"breakdown","direction":"EXPENSE","groupBy":"merchant",
            "rows":[{"name":"书屋","amount":3500,"count":2}]}""")
        val answer = AssistantNumbers.financialReply("你去了小吃店。小吃店合计35元。", listOf(card))
        assertTrue(answer, "书屋" in answer && "35.00 元" in answer && "2 笔" in answer)
        assertFalse(answer, "小吃店" in answer)
    }

    @Test fun trendNamesTheHighestBucketAndUsesOnlyTheRequestedDirection() {
        val card = JSONObject("""{"kind":"trend","direction":"INCOME","series":[
            {"label":"11月","income":20000,"expense":5000},{"label":"12月","income":15000,"expense":8000}]}""")
        val answer = AssistantNumbers.financialReply("12月最高。", listOf(card))
        assertTrue(answer, "收入合计 350.00 元" in answer && "11月最高" in answer)
        assertFalse(answer, "支出" in answer || "12月最高" in answer)
    }

    @Test fun countComparisonCannotBecomeAnAmount() {
        val card = JSONObject("""{"kind":"compare","direction":"INCOME","metric":"count","current":4,"base":6,"delta":-2}""")
        val answer = AssistantNumbers.financialReply("支出增加 2 元。", listOf(card))
        assertTrue(answer, "收入 4 笔" in answer && "减少 2 笔" in answer)
        assertFalse(answer, "支出" in answer || "元" in answer)
    }

    @Test fun keepsSupportedSentenceAndSurroundingVoiceWhenRepairingItsNeighbor() {
        val answer = AssistantNumbers.financialReply(
            "别着急呀。你这期一共花了10.01元。收入是10.01元。咱们慢慢来！", listOf(summary()),
        )
        assertTrue(answer, answer.contains("别着急呀。"))
        assertTrue(answer, answer.contains("你这期一共花了10.01元。"))
        assertTrue(answer, answer.contains("收入 29.00 元（1 笔）"))
        assertFalse(answer, answer.contains("收入是10.01元"))
        assertTrue(answer, answer.contains("咱们慢慢来！"))
    }

    @Test fun keepsNonFinancialEmotionAndTimeBesideWrongFigures() {
        val answer = AssistantNumbers.financialReply("陪你聊 5 分钟也行呀！你支出 88 元。别因为这件事责怪自己。", listOf(summary("EXPENSE")))
        assertTrue(answer, "陪你聊 5 分钟也行呀！" in answer && "别因为这件事责怪自己。" in answer)
        assertTrue(answer, "10.01 元" in answer && "88 元" !in answer)
    }

    @Test fun normalQuestionsAboutCapabilityAreNotStatementsOfSpending() {
        for (text in listOf("我是小拾，可以帮你看预算有没有超支。", "小拾在呢，今天想聊什么？", "预算怎么做？先别急，我们慢慢来。")) {
            assertEquals(text, AssistantNumbers.withoutUnverifiedClaims(text))
        }
        assertEquals("", AssistantNumbers.withoutUnverifiedClaims("你本月预算已超支。"))
    }
}
