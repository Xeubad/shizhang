package net.ankio.ledger.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.engine.OCREngine
import com.paddle.ocr.util.OpenCVUtils
import net.ankio.ledger.capture.RecognitionTiming
import net.ankio.ledger.capture.RecognitionTiming.Stage
import java.io.Closeable
import kotlin.math.roundToInt

/** V6 Tiny, the same pinned model/configuration used in the offline comparison.
 * Synchronous native inference retains the input until it actually returns, including cancellation.
 * Reuses a shared engine across consecutive recognitions and releases it after an idle window so
 * repeated Alipay/WeChat captures skip cold model loading without retaining memory indefinitely.
 */
class LocalOcr(context: Context) : Closeable {
    private val context = context.applicationContext
    private var closed = false

    fun recognize(bitmap: Bitmap): LocalOcrResult = recognize(bitmap, null)

    @Synchronized internal fun recognize(bitmap: Bitmap, timing: RecognitionTiming?): LocalOcrResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "本地识别必须在后台线程运行" }
        check(!closed) { "本地识别已关闭" }
        val started = SystemClock.elapsedRealtime()
        return synchronized(engineLock) {
            cancelIdleRelease()
            val active = sharedEngine ?: run {
                timing?.enter(Stage.INITIALIZATION)
                if (!openCvReady) {
                    check(OpenCVUtils.init(context)) { "本地识别组件加载失败" }
                    openCvReady = true
                }
                OCREngine(
                    context,
                    PaddleOCRConfig(),
                    EngineConfig(numThreads = 4),
                    "models/v6/det/inference.onnx",
                    "models/v6/rec/inference.onnx",
                    "models/v6/rec/inference.yml",
                ).also { sharedEngine = it }
            }
            timing?.enter(Stage.INFERENCE)
            val result = active.run(bitmap)
            timing?.enter(Stage.RELEASE_AND_CONVERT)
            LocalOcrResult(
                bitmap.width,
                bitmap.height,
                SystemClock.elapsedRealtime() - started,
                result.results.map { reading ->
                    val points = reading.box.points
                    OcrLine(
                        reading.text,
                        Rect(
                            points.minOf { it.x }.roundToInt().coerceIn(0, bitmap.width),
                            points.minOf { it.y }.roundToInt().coerceIn(0, bitmap.height),
                            points.maxOf { it.x }.roundToInt().coerceIn(0, bitmap.width),
                            points.maxOf { it.y }.roundToInt().coerceIn(0, bitmap.height),
                        ),
                    )
                },
            )
        }
    }

    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            scheduleIdleRelease()
        }
    }

    companion object {
        private const val IDLE_RELEASE_MS = 90_000L
        private val engineLock = Any()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val releaseTask = Runnable { releaseShared() }

        @Volatile private var openCvReady = false
        private var sharedEngine: OCREngine? = null

        private fun cancelIdleRelease() {
            mainHandler.removeCallbacks(releaseTask)
        }

        private fun scheduleIdleRelease() {
            mainHandler.removeCallbacks(releaseTask)
            mainHandler.postDelayed(releaseTask, IDLE_RELEASE_MS)
        }

        /** Release the cached OCR workspace immediately (e.g. on memory pressure). */
        fun releaseShared() {
            synchronized(engineLock) {
                mainHandler.removeCallbacks(releaseTask)
                try {
                    sharedEngine?.release()
                } finally {
                    sharedEngine = null
                }
            }
        }
    }
}
