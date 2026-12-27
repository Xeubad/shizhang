package net.ankio.ledger.capture

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CaptureProbeTest {
    @Test
    fun cancellableProbeAbortsTimedOutTraversalAndReleasesLock() = runBlocking {
        val probe = CaptureProbe()
        val sawCancel = AtomicBoolean(false)
        val workerExited = CountDownLatch(1)
        try {
            val first = probe.readResultCancellable(timeoutMillis = 80) { isCancelled ->
                try {
                    val deadline = System.currentTimeMillis() + 2_000
                    while (System.currentTimeMillis() < deadline) {
                        if (isCancelled()) {
                            sawCancel.set(true)
                            return@readResultCancellable null
                        }
                        Thread.sleep(10)
                    }
                    "late"
                } finally {
                    workerExited.countDown()
                }
            }
            assertEquals("query_timeout", first.outcome)
            assertTrue("Worker should exit promptly after cancellation", workerExited.await(500, TimeUnit.MILLISECONDS))
            assertTrue("Worker should observe isCancelled() == true", sawCancel.get())

            val second = probe.readResultCancellable(timeoutMillis = 500) { "recovered" }
            assertEquals("query_ok", second.outcome)
            assertEquals("recovered", second.value)
        } finally {
            probe.close()
        }
    }
}
