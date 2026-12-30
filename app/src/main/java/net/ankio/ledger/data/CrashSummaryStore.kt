package net.ankio.ledger.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仅在本机保存最近一次未捕获异常的脱敏结构摘要。
 * 严格丢弃 Throwable.message（避免异常文本里意外带入商户名、金额或路径），只保留类名与栈帧位置。
 */
object CrashSummary {
    const val MAX_FRAMES = 30
    const val RETENTION_MS = 7L * 86_400_000L

    fun capture(
        error: Throwable,
        threadName: String,
        appVersion: String,
        appVersionCode: Int,
        occurredAt: Long,
    ): JSONObject {
        val safeThread = threadName
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .trim()
            .take(64)
            .ifBlank { "unknown" }
        var root: Throwable = error
        var hops = 0
        while (root.cause != null && root.cause !== root && hops < 8) {
            root = root.cause!!
            hops++
        }
        val frameSource = if (root.stackTrace.isNotEmpty()) root else error
        val frames = JSONArray()
        frameSource.stackTrace.take(MAX_FRAMES).forEach { frame ->
            val file = frame.fileName?.take(80) ?: "unknown"
            val line = if (frame.lineNumber >= 0) ":${frame.lineNumber}" else ""
            frames.put("${frame.className.take(120)}.${frame.methodName.take(80)}($file$line)")
        }
        return JSONObject()
            .put("occurredAt", occurredAt)
            .put("appVersion", appVersion.take(64))
            .put("appVersionCode", appVersionCode)
            .put("thread", safeThread)
            .put("exceptionClass", error.javaClass.name.take(160))
            .apply {
                if (root !== error && root.javaClass.name != error.javaClass.name) {
                    put("causeClass", root.javaClass.name.take(160))
                }
            }
            .put("frames", frames)
    }
}

class CrashSummaryStore(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(context.filesDir)

    private val installed = AtomicBoolean(false)
    private val file: File get() = File(directory, FILE_NAME)

    @Synchronized
    fun record(error: Throwable, threadName: String, appVersion: String, appVersionCode: Int) {
        runCatching {
            directory.mkdirs()
            val summary = CrashSummary.capture(error, threadName, appVersion, appVersionCode, now())
            file.writeText(summary.toString(), Charsets.UTF_8)
        }
    }

    @Synchronized
    fun read(): JSONObject? {
        val target = file
        if (!target.exists()) return null
        val parsed = runCatching { JSONObject(target.readText(Charsets.UTF_8)) }.getOrNull()
        if (parsed == null) {
            runCatching { target.delete() }
            return null
        }
        val occurredAt = parsed.optLong("occurredAt", 0L)
        if (occurredAt <= 0L || now() - occurredAt > CrashSummary.RETENTION_MS) {
            runCatching { target.delete() }
            return null
        }
        return parsed
    }

    @Synchronized
    fun clear() {
        runCatching { file.delete() }
    }

    fun installDefaultHandler(appVersion: String, appVersionCode: Int) {
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                record(throwable, thread.name, appVersion, appVersionCode)
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    companion object {
        const val FILE_NAME = "crash-summary.json"
    }
}
