package net.ankio.ledger.data

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import net.ankio.ledger.core.Direction

class CategoryIntentTest {
    @Test fun usesChoiceSchema() {
        assertEquals(29, LedgerStore.DATABASE_VERSION)
    }

    private val intent = ChoiceIntent("op", "uid", 7, Key(Direction.EXPENSE, "交通"), ChoiceOrigin.RESULT, true)

    @Test fun stableRetryAndDistinctPayloads() {
        val original = intent.cardRequest(11)
        assertEquals(original, intent.copy().cardRequest(11))
        assertNotEquals(original.payloadHash, intent.cardRequest(12).payloadHash)
        assertNotEquals(original.payloadHash, intent.cardRequest(11, categoryOnce = true).payloadHash)
        for (other in listOf(intent.copy(recordUid = "another"), intent.copy(expectedRev = 8),
            intent.copy(key = Key(Direction.INCOME, "交通")), intent.copy(key = Key(Direction.EXPENSE, "餐饮")))) {
            assertNotEquals(original.payloadHash, other.cardRequest(11).payloadHash)
        }
    }

    @Test fun rejectsUnconfirmedOrStale() {
        intent.validate("uid", 7, Direction.EXPENSE, "交通")
        assertTrue(runCatching { intent.copy(confirmed = false).validate("uid", 7, Direction.EXPENSE, "交通") }.isFailure)
        assertTrue(runCatching { intent.validate("uid", 8, Direction.EXPENSE, "交通") }.isFailure)
        assertTrue(runCatching { intent.validate("uid", 7, Direction.INCOME, "交通") }.isFailure)
    }
}
