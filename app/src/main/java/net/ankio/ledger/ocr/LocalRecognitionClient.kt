package net.ankio.ledger.ocr

import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.ankio.ledger.capture.RecognitionTiming
import net.ankio.ledger.capture.RecognitionTiming.Stage
import net.ankio.ledger.ocr.RecognitionException
import net.ankio.ledger.ocr.MerchantIconCropper
import net.ankio.ledger.ocr.MerchantIconRegion
import net.ankio.ledger.ocr.RecognitionResult
import net.ankio.ledger.core.LocalOcrBillParser
import net.ankio.ledger.core.LocalOcrLine

/** Bundled recognition of the exact stored screenshot. This client has no network dependency. */
class LocalRecognitionClient(context: android.content.Context) {
    private val context = context.applicationContext
    suspend fun recognizePrepared(
        submitted: ByteArray,
        receivedAt: Long = System.currentTimeMillis(),
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
    ): RecognitionResult = withContext(Dispatchers.IO) {
        val taskContext=currentCoroutineContext()
        fun checkAllowed() {
            taskContext.ensureActive()
            if (!stillAllowed()) throw CancellationException("识别已停止")
        }
        checkAllowed()
        if (submitted.isEmpty() || submitted.size > 5 * 1024 * 1024) throw RecognitionException("图片过大或已失效，请重新截图")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(submitted, 0, submitted.size, bounds)
        if (bounds.outWidth !in 1..1800 || bounds.outHeight !in 1..1800) throw RecognitionException("图片尺寸无效，请重新截图")
        onPrepared(submitted)
        checkAllowed()
        // Waiting requests retain compressed bytes only, not decoded full-size bitmaps.
        val timing=taskContext[RecognitionTiming]
        timing?.enter(Stage.MODEL_WAIT)
        LocalInferenceGate.shared.run {
            checkAllowed()
            timing?.enter(Stage.DECODE)
            val bitmap = BitmapFactory.decodeByteArray(submitted, 0, submitted.size)
                ?: BitmapFactory.decodeByteArray(submitted, 0, submitted.size,
                    BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 })
                ?: throw RecognitionException("图片无法读取，请重新截图")
            try {
                // A cancelled task never reaches persistence; the backend owns resources until inference ends.
                val ocr = LocalOcr(context).use { it.recognize(bitmap,timing) }
                checkAllowed()
                val lines = ocr.lines.map { line ->
                    val box = line.box
                    LocalOcrLine(line.text, box?.left ?: 0, box?.top ?: 0, box?.right ?: 0, box?.bottom ?: 0)
                }
                timing?.enter(Stage.PARSE)
                val bill = LocalOcrBillParser.parse(lines, ocr.width, ocr.height, receivedAt, livePaymentAt, expenseOnly, origin)
                timing?.enter(Stage.POST_PARSE)
                net.ankio.ledger.core.TransactionRejection.reason(ocr.rawText,manualCapture=!expenseOnly && livePaymentAt==null)?.let { reason ->
                    return@run RecognitionResult(ocr.rawText.take(16_384),null,screenshot=submitted,skipReason=reason)
                }
                if (bill == null) return@run RecognitionResult(ocr.rawText.take(16_384), null, screenshot = submitted)
                checkAllowed()
                // 图标定位属于辅助信息，异常不能阻断主账单识别结果。
                val icon = try {
                    LocalIconLocator.locate(bitmap, ocr, bill.merchant)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.w("LocalRecognition", "Icon locate skipped: ${error.javaClass.simpleName}")
                    null
                }
                // A plausible image near unrelated text must not become this merchant's shared icon.
                val selected = icon?.selected?.takeIf { LocalIconLocator.merchantAnchorMatches(it.anchor, bill.merchant) }
                val box = selected?.box
                val region = box?.let { MerchantIconRegion(it.left * 1000.0 / bitmap.width, it.top * 1000.0 / bitmap.height,
                    it.right * 1000.0 / bitmap.width, it.bottom * 1000.0 / bitmap.height) }
                val crop = region?.let {
                    try {
                        MerchantIconCropper.evaluate(bitmap, it, verifiedBox = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("LocalRecognition", "Icon crop skipped: ${error.javaClass.simpleName}")
                        null
                    }
                }
                checkAllowed()
                RecognitionResult(ocr.rawText.take(16_384), bill, submitted, region, crop?.bytes,
                    if (crop?.bytes != null) "saved" else if (crop != null) "crop_rejected" else "not_located",
                    "method=local_geometry_and_ocr_v1; reason=${if (icon == null) "locate_error" else if (icon.selected != null && selected == null) "merchant_anchor_mismatch" else icon.reason}; ${crop?.details.orEmpty()}")
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

}
