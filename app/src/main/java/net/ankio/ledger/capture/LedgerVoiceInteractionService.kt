package net.ankio.ledger.capture

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import net.ankio.ledger.ocr.RecognitionException
import org.json.JSONObject

/**
 * Zero-accessibility, zero-keepalive system Digital Assistant entry.
 * When set as the device's default digital assistant, invoking the assistant gesture delivers
 * the current foreground screenshot directly from Android without Accessibility or gallery permission.
 */
class LedgerVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        connected = true
    }

    override fun onShutdown() {
        connected = false
        super.onShutdown()
    }

    companion object {
        @Volatile var connected: Boolean = false
            private set
        @Volatile internal var captureCount: Long = 0L
        @Volatile internal var lastOutcome: String = ""

        fun isDefaultAssistant(context: Context): Boolean {
            val resolver = context.contentResolver
            val assistant = runCatching { Settings.Secure.getString(resolver, "assistant") }.getOrNull().orEmpty()
            val voiceService = runCatching { Settings.Secure.getString(resolver, "voice_interaction_service") }.getOrNull().orEmpty()
            val target = ComponentName(context, LedgerVoiceInteractionService::class.java)
            return listOf(assistant, voiceService).any { raw ->
                val parsed = ComponentName.unflattenFromString(raw.trim())
                parsed == target || parsed?.packageName == context.packageName
            }
        }

        fun diagnostics(context: Context): JSONObject = JSONObject()
            .put("isDefaultAssistant", isDefaultAssistant(context))
            .put("connected", connected)
            .put("captureCount", captureCount)
            .put("lastOutcome", lastOutcome)
    }
}

class LedgerVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        LedgerVoiceInteractionSession(this)
}

internal class LedgerVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private var handled = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val timeoutClose = Runnable {
        if (!handled) {
            handled = true
            LedgerVoiceInteractionService.lastOutcome = "screenshot_timeout"
            CaptureFeedbackNotifier.notifyMessage(
                context.applicationContext,
                "未获取到当前屏幕截图",
                "请在系统「默认数字助理」设置中开启「使用屏幕截图」，或使用截屏自动记账",
            )
            finish()
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        handled = false
        mainHandler.removeCallbacks(timeoutClose)
        mainHandler.postDelayed(timeoutClose, 1_500L)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(timeoutClose)
        super.onDestroy()
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (handled) return
        handled = true
        mainHandler.removeCallbacks(timeoutClose)
        val appContext = context.applicationContext
        val app = appContext.ledger
        if (screenshot == null || screenshot.isRecycled) {
            LedgerVoiceInteractionService.lastOutcome = "no_screenshot"
            CaptureFeedbackNotifier.notifyMessage(
                appContext,
                "未获取到当前屏幕截图",
                "请在系统「默认数字助理」设置中开启「使用屏幕截图」，或确认当前非安全受限页面",
            )
            finish()
            return
        }
        // Copy pixels immediately because the system recycles the callback bitmap after finish().
        val copy = runCatching {
            screenshot.copy(Bitmap.Config.ARGB_8888, false)
        }.getOrNull()
        finish()
        if (copy == null) {
            LedgerVoiceInteractionService.lastOutcome = "copy_failed"
            return
        }
        LedgerVoiceInteractionService.captureCount++
        val sessionGen = app.recognitionSession.generation
        app.scope.launch {
            var taskId: Long? = null
            try {
                val prepared = withContext(Dispatchers.Default) {
                    try {
                        app.recognizer.prepareScreenshot(copy, maxDimension = 1440)
                    } finally {
                        copy.recycle()
                    }
                }
                taskId = app.tasks.create(Source.OCR, "assistant:screen")
                app.tasks.diagnose(taskId, "trigger", "voice_assistant")
                app.tasks.diagnose(taskId, "stage", "screenshot")
                app.changed()
                val result = CaptureProcessor(app).processAssistantScreen(
                    image = prepared,
                    taskId = taskId,
                    allowed = { app.ledgerReady && app.recognitionSession.generation == sessionGen },
                )
                when (result) {
                    is IngestResult.Saved -> {
                        LedgerVoiceInteractionService.lastOutcome = "saved"
                        if (result.record.state == RecordState.POSTED) {
                            app.captureHealth.successful(result.record.id, "assistant")
                        }
                        CaptureFeedbackNotifier.notifySaved(
                            context = appContext,
                            record = result.record,
                            automatic = false,
                            sourceLabel = "助手识屏",
                        )
                    }
                    IngestResult.DuplicateSkipped -> {
                        LedgerVoiceInteractionService.lastOutcome = "duplicate"
                        val linked = taskId.let(app.tasks::recordId)?.let(app.store::get)
                        if (linked != null) {
                            CaptureFeedbackNotifier.notifySaved(appContext, linked, automatic = false, sourceLabel = "助手识屏")
                        } else {
                            CaptureFeedbackNotifier.notifyMessage(appContext, "已跳过重复账单")
                        }
                    }
                    is IngestResult.Skipped -> {
                        LedgerVoiceInteractionService.lastOutcome = "skipped"
                        CaptureFeedbackNotifier.notifyMessage(appContext, result.message)
                    }
                    IngestResult.Ignored -> {
                        LedgerVoiceInteractionService.lastOutcome = "no_bill"
                        CaptureFeedbackNotifier.notifyMessage(
                            appContext,
                            "未识别到单笔账单",
                            "请在支付成功页或账单详情页呼出拾账识屏",
                        )
                    }
                }
            } catch (error: Exception) {
                if (!copy.isRecycled) copy.recycle()
                val message = (error as? RecognitionException)?.userMessage ?: "助手识屏失败，请重试"
                LedgerVoiceInteractionService.lastOutcome = "error:${error.javaClass.simpleName}"
                app.executionLog.recordRing(
                    "voice_assistant",
                    "capture",
                    "failed",
                    JSONObject().put("errorType", error.javaClass.simpleName),
                )
                taskId?.let { app.tasks.update(it, "FAILED", message); app.changed() }
                CaptureFeedbackNotifier.notifyMessage(appContext, message)
            }
        }
    }
}
