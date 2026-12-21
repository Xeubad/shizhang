package net.ankio.ledger.capture

import kotlinx.coroutines.*
import net.ankio.ledger.capture.RecognitionTiming.Stage
import org.junit.Assert.*
import org.junit.Test

class RecognitionTimingTest {
    @Test fun retriesBelongToDetectionAndOnlyAFrameCompletesTheSample() {
        var now = 1_245L
        val timing = RecognitionTiming(1_000, 1_003) { now }
        timing.enter(Stage.SCREENSHOT)
        now += 7
        timing.enter(Stage.QUEUE)
        now += 25
        timing.enter(Stage.FEEDBACK)
        assertNull(timing.snapshot().endToEndMs)
        now += 16
        timing.visible()
        now += 200
        timing.visible()
        val sample = timing.snapshot()
        assertEquals(mapOf(Stage.FIRST_CHECK to 3L, Stage.DETECTION to 242L,
            Stage.PREFLIGHT to 0L, Stage.SCREENSHOT to 7L, Stage.QUEUE to 25L,
            Stage.FEEDBACK to 16L), sample.durationsMs)
        assertEquals(293L, sample.endToEndMs)
    }

    @Test fun nativeAcceptanceIsFinalEvenIfAnOverlayAppearsLater() {
        var now = 140L
        val timing = RecognitionTiming(100, 110) { now }
        timing.enter(Stage.FEEDBACK)
        now = 170
        timing.enter(Stage.NATIVE_ACCEPTED)
        now += 2_000
        timing.visible()
        timing.stop()
        val sample = timing.snapshot()
        assertEquals(Stage.NATIVE_ACCEPTED, sample.state)
        assertNull(sample.endToEndMs)
        assertEquals(70L, sample.durationsMs.values.sum())
    }

    @Test fun internalWakeupAndCancelledWorkCannotFabricateEndToEndTime() {
        val wake = RecognitionTiming(null, 10) { 15 }
        wake.enter(Stage.FEEDBACK)
        wake.visible()
        assertFalse(wake.snapshot().durationsMs.containsKey(Stage.FIRST_CHECK))
        assertNull(wake.snapshot().endToEndMs)
        val cancelled = RecognitionTiming(1, 2) { 12 }
        cancelled.enter(Stage.QUEUE)
        cancelled.stop()
        cancelled.visible()
        assertNull(cancelled.snapshot().endToEndMs)
        assertFalse(cancelled.snapshot().durationsMs.containsKey(Stage.INFERENCE))
    }

    @Test fun aCheckCannotBorrowTheTriggerFromAnotherAppOrWindow() {
        val event = RecognitionTiming.Trigger(120, "wechat", 4)
        assertEquals(120L, event.startFor("wechat", 4, attempt = 3))
        assertNull(event.startFor("alipay", 4, attempt = 0))
        assertNull(event.startFor("wechat", 7, attempt = 1))
        val global = RecognitionTiming.Trigger(125, null, -1)
        assertEquals(125L, global.startFor("alipay", 8, attempt = 0))
        assertNull(global.startFor("alipay", 8, attempt = 1))
    }

    @Test fun writesOnlyOneTerminalSnapshotWithSeparateNativeAndVisibleTotals() {
        for (terminal in listOf(Stage.VISIBLE, Stage.NATIVE_ACCEPTED, Stage.STOPPED)) {
            var now = 110L
            val timing = RecognitionTiming(100, 104) { now }
            val samples = mutableListOf<RecognitionTiming.Sample>()
            timing.onFinished { samples += it }
            timing.enter(Stage.FEEDBACK)
            assertTrue(samples.isEmpty())
            now = 129
            timing.enter(terminal)
            timing.stop()
            timing.visible()
            val row = samples.single().toJson()
            assertEquals(terminal.name, row.getString("state"))
            assertEquals(19L, row.getJSONObject("durationsMs").getLong("FEEDBACK"))
            if (terminal == Stage.VISIBLE) assertEquals(29L, row.getLong("endToEndMs"))
            else assertTrue(row.has("endToEndMs") && row.isNull("endToEndMs"))
            if (terminal == Stage.NATIVE_ACCEPTED) assertEquals(29L, row.getLong("nativeAcceptedMs"))
            else assertTrue(row.isNull("nativeAcceptedMs"))
        }
        val wake = RecognitionTiming(null, 10) { 15 }
        wake.enter(Stage.FEEDBACK)
        wake.enter(Stage.NATIVE_ACCEPTED)
        assertTrue(wake.snapshot().toJson().isNull("nativeAcceptedMs"))
    }

    @Test fun timingsFollowTheJobAcrossDispatchers() = runBlocking {
        var now = 25L
        val timing = RecognitionTiming(0, 0) { now }
        withContext(timing + Dispatchers.Default) {
            val active = currentCoroutineContext()[RecognitionTiming]!!
            active.enter(Stage.INITIALIZATION)
            now += 40
            active.enter(Stage.INFERENCE)
            now += 90
            active.enter(Stage.PARSE)
            now += 3
            active.enter(Stage.SAVE)
        }
        assertNull(currentCoroutineContext()[RecognitionTiming])
        val durations = timing.snapshot().durationsMs
        assertEquals(40L, durations[Stage.INITIALIZATION])
        assertEquals(90L, durations[Stage.INFERENCE])
        assertEquals(3L, durations[Stage.PARSE])
    }

    @Test fun reportsContentionOnlyAndRechecksPermissionBeforeRecognition() = runBlocking {
        val slot = RecognitionSlot()
        val events = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.run({ true }, { fail("空闲时不应排队") }) { release.await() }
        }
        var allowed = true
        val revoked = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.run({ allowed }, { events += "已排队" }) { fail("撤权后不得识别") }
        }
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.run({ true }, { events += "已排队" }) { events += "识别中" }
        }
        assertEquals(listOf("已排队", "已排队"), events)
        allowed = false
        release.complete(Unit)
        joinAll(first, revoked, next)
        assertTrue(revoked.isCancelled)
        assertEquals(listOf("已排队", "已排队", "识别中"), events)
    }
}
