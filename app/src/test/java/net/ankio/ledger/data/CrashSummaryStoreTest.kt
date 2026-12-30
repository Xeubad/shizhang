package net.ankio.ledger.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashSummaryStoreTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun capturesOnlyStructuralMetadataAndDropsThrowableMessages() {
        val rootCause = IllegalArgumentException("用户账单 瑞幸咖啡 ¥29.90 失败")
        val wrapped = IllegalStateException("敏感异常上下文 sk-secret-1234567890", rootCause)
        rootCause.stackTrace = Array(45) { idx ->
            StackTraceElement("net.ankio.ledger.Sample", "step$idx", "Sample.kt", idx + 1)
        }

        val summary = CrashSummary.capture(
            error = wrapped,
            threadName = "main\nthread",
            appVersion = "2.2.0",
            appVersionCode = 20200000,
            occurredAt = 1_800_000_000_000L,
        )

        val serialized = summary.toString()
        assertFalse("Crash summary must never include wrapped message", serialized.contains("sk-secret"))
        assertFalse("Crash summary must never include cause message", serialized.contains("瑞幸咖啡"))
        assertFalse("Crash summary must never include bill amount", serialized.contains("29.90"))
        assertEquals("java.lang.IllegalStateException", summary.getString("exceptionClass"))
        assertEquals("java.lang.IllegalArgumentException", summary.getString("causeClass"))
        assertEquals("main thread", summary.getString("thread"))
        assertEquals(CrashSummary.MAX_FRAMES, summary.getJSONArray("frames").length())
        assertEquals("net.ankio.ledger.Sample.step0(Sample.kt:1)", summary.getJSONArray("frames").getString(0))
    }

    @Test
    fun persistsReadsExpiresAndClearsCrashSummary() {
        var now = 1_800_000_000_000L
        val store = CrashSummaryStore(tempFolder.root) { now }
        assertNull(store.read())

        store.record(RuntimeException("do-not-store"), "worker-1", "2.2.0", 20200000)
        val saved = store.read()
        assertNotNull(saved)
        assertEquals("java.lang.RuntimeException", saved!!.getString("exceptionClass"))
        assertFalse(saved.toString().contains("do-not-store"))

        // Still valid right before 7-day TTL.
        now += CrashSummary.RETENTION_MS
        assertNotNull(store.read())

        // Expired 1 ms past 7-day TTL and deleted automatically.
        now += 1L
        assertNull(store.read())

        // Clear deletes active summary immediately.
        store.record(IllegalStateException("secret"), "main", "2.2.0", 20200000)
        assertNotNull(store.read())
        store.clear()
        assertNull(store.read())
    }

    @Test
    fun installDefaultHandlerRecordsAndDelegatesToPreviousHandler() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var delegatedThread: Thread? = null
        var delegatedError: Throwable? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                delegatedThread = thread
                delegatedError = throwable
            }
            val store = CrashSummaryStore(tempFolder.root) { 1_800_000_000_000L }
            store.installDefaultHandler("2.2.0", 20200000)

            val boom = IllegalStateException("private-text")
            val currentThread = Thread.currentThread()
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(currentThread, boom)

            assertSame(currentThread, delegatedThread)
            assertSame(boom, delegatedError)
            val saved = store.read()
            assertNotNull(saved)
            assertEquals("java.lang.IllegalStateException", saved!!.getString("exceptionClass"))
            assertFalse(saved.toString().contains("private-text"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
