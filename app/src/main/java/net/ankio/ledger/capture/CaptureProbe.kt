package net.ankio.ledger.capture

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Binder root queries can block. Keep them off the UI thread, without an unbounded queue. */
internal data class CaptureProbeResult<T>(val value:T?,val outcome:String)

internal class CaptureProbe : AutoCloseable {
    private val occupied=AtomicBoolean(false)
    private val worker=Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable,"ledger-window-probe").apply { isDaemon=true }
    }
    suspend fun <T:Any> read(timeoutMillis:Long=700,query:()->T?):T?=readResult(timeoutMillis,query=query).value
    suspend fun <T:Any> readResult(timeoutMillis:Long=700, onLateResult:(()->Unit)?=null, query:()->T?):CaptureProbeResult<T> =
        readResultCancellable(timeoutMillis, onLateResult) { query() }

    suspend fun <T:Any> readResultCancellable(
        timeoutMillis:Long=700,
        onLateResult:(()->Unit)?=null,
        query:(isCancelled:()->Boolean)->T?,
    ):CaptureProbeResult<T> {
        if(!occupied.compareAndSet(false,true))return CaptureProbeResult(null,"query_busy")
        val cancelled=AtomicBoolean(false)
        var submitted=false
        try {
            val result=withTimeoutOrNull(timeoutMillis) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { cancelled.set(true) }
                    try {
                        submitted=true
                        worker.execute {
                            val outcome=try {
                                if(cancelled.get())CaptureProbeResult<T>(null,"query_cancelled")
                                else {
                                    val value=query { cancelled.get() }
                                    if(cancelled.get())CaptureProbeResult<T>(null,"query_cancelled")
                                    else CaptureProbeResult(value,if(value==null)"query_empty" else "query_ok")
                                }
                            } catch(_:Exception) {
                                CaptureProbeResult<T>(null,"query_error")
                            } finally {
                                occupied.set(false)
                            }
                            if(continuation.isActive && !cancelled.get())continuation.resume(outcome)
                            else if(!cancelled.get() && outcome.value!=null)runCatching { onLateResult?.invoke() }
                        }
                    } catch(_:Exception) {
                        submitted=false;occupied.set(false)
                        if(continuation.isActive)continuation.resume(CaptureProbeResult<T>(null,"query_closed"))
                    }
                }
            }
            if(result==null) {
                cancelled.set(true)
                return CaptureProbeResult(null,"query_timeout")
            }
            return result
        } finally {
            if(!submitted)occupied.set(false)
        }
    }
    override fun close() { worker.shutdownNow() }
}
