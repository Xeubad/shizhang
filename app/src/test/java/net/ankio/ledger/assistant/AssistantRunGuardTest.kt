package net.ankio.ledger.assistant

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AssistantRunGuardTest {
    @Test fun sixCompleteQuestionsOnly() {
        for (count in listOf(0, 6, 7, 16, 30)) {
            val prompts = (1..count).map { "[旧问$it]" to "ok" }
            val sent = replayQuestions(prompts, "本期呢")
            assertTrue(sent.endsWith("本期呢"))
            prompts.forEachIndexed { i, pair -> assertEquals(i >= count - 6, sent.contains(pair.first)) }
        }
        val long = replayQuestions(List(6) { "过长".repeat(3000) to "ok" }, "完整问题")
        assertEquals("完整问题", long)
        assertFalse(replayQuestions(listOf("追问" to "私密状态"), "本期呢").contains("私密状态"))
    }

    @Test fun realAttemptsAreBoundedIncludingFallback() {
        val guard = AssistantRunGuard()
        repeat(16) { assertTrue(guard.beforeModelRequest()) }
        assertFalse(guard.beforeModelRequest())
    }

    @Test fun duplicateParallelActionsAreExecutedOnlyOnceAndStopOnSecondRepeat() = runBlocking {
        var calls = 0
        val guard = AssistantRunGuard()
        val args = mapOf("period" to "this_month", "exclude" to listOf("退款"))
        val tasks = listOf(args, args.toList().reversed().toMap()).map { fields -> async {
            guard.execute("ledger_summary", fields) { delay(5); calls++; mapOf("status" to "ok") }
        } }
        assertEquals(listOf("ok", "ok"), tasks.awaitAll().map { (it as Map<*, *>)["status"] })
        assertEquals(1, calls)
        assertTrue(guard.beforeModelRequest())
        guard.execute("ledger_summary", args) { error("should use cache") }
        assertFalse(guard.beforeModelRequest())
    }

    @Test fun filtersAndLimitsArePartOfTheKeyAndToolBudgetCountsAttempts() = runBlocking {
        var calls = 0
        val guard = AssistantRunGuard()
        repeat(16) { i ->
            guard.execute("ledger_list", mapOf("limit" to (i / 2 + 1), "reset" to (i % 2 == 0))) {
                calls++; mapOf("status" to "ok")
            }
        }
        assertEquals(15, calls)
        assertFalse(guard.beforeModelRequest())
    }

    @Test fun autonomousAgentCanExploreAlternativeQueriesAfterNoMatch() = runBlocking {
        val guard = AssistantRunGuard()
        val first = guard.execute("ledger_summary", mapOf("category" to "外卖", "period" to "this_month")) {
            mapOf("status" to "no_match")
        }
        assertEquals(mapOf("status" to "no_match"), first)
        val second = guard.execute("ledger_breakdown", mapOf("groupBy" to "category", "period" to "this_month")) {
            mapOf("status" to "ok")
        }
        assertEquals(mapOf("status" to "ok"), second)
        assertTrue(guard.beforeModelRequest())
    }

    @Test fun oneKeywordCorrectionCanPreserveTheOriginalScope() = runBlocking {
        val guard = AssistantRunGuard()
        guard.execute("ledger_summary", mapOf("category" to "外卖", "period" to "today")) { mapOf("status" to "invalid_filter") }
        val result = guard.execute("ledger_summary", mapOf("keyword" to "外卖", "period" to "today")) { mapOf("status" to "ok") }
        assertEquals(mapOf("status" to "ok"), result)
        assertTrue(guard.beforeModelRequest())
    }
}
