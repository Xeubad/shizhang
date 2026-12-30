package net.ankio.ledger.capture

import android.graphics.Bitmap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.RecognitionOrigin
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.isImportedImage

/** Shared local persistence pipeline; the bundled recognizer reads the exact stored image. */
class CaptureProcessor(private val app: LedgerApp, private val client: OcrClient = app.recognizer) {
    suspend fun process(bitmap: Bitmap, source: Source, origin: String, taskId:Long?=null, beforeAccept:suspend ()->Unit={}, allowed: () -> Boolean): IngestResult {
        return processRecognition(source,origin,taskId,false,beforeAccept,allowed) { guard ->
            recognize(client.prepareScreenshot(bitmap), taskId, source, RecognitionOrigin.parse(origin), guard)
        }
    }
    suspend fun processPrepared(image:ByteArray,source:Source,origin:String,taskId:Long,allowed:()->Boolean):IngestResult =
        processRecognition(source,origin,taskId,false,{},allowed) { guard -> recognize(image, taskId, source, RecognitionOrigin.parse(origin), guard) }
    internal suspend fun processPrepared(image: ByteArray, entry: RecognitionOrigin, taskId: Long, allowed: () -> Boolean): IngestResult =
        processRecognition(Source.OCR, entry.channel, taskId, false, {}, allowed) { guard ->
            recognize(image, taskId, Source.OCR, entry, guard)
        }

    /** 手动选图和系统分享：即使识别可靠也只进待确认，由用户确认后才入账。 */
    suspend fun processShared(image:ByteArray,source:Source,origin:String,taskId:Long,allowed:()->Boolean):IngestResult =
        processRecognition(source,origin,taskId,true,{},allowed) { guard -> recognize(image, taskId, source, RecognitionOrigin.parse(origin), guard) }

    /** 状态栏快捷磁贴主动识图：识别前经过敏感页文本校验，可靠单笔直接入账，否则进入待确认。 */
    suspend fun processTile(image: ByteArray, taskId: Long, allowed: () -> Boolean): IngestResult =
        processRecognition(Source.OCR, "tile:screen", taskId, false, {}, allowed, checkSensitiveOcrText = true) { guard ->
            recognize(image, taskId, Source.OCR, RecognitionOrigin(RecognitionOrigin.Kind.TILE, null, false), guard)
        }

    /** 系统数字助理主动识屏：与磁贴同等隐私校验，支持离线 OCR 或用户配置的视觉 AI。 */
    suspend fun processAssistantScreen(image: ByteArray, taskId: Long, allowed: () -> Boolean): IngestResult =
        processRecognition(Source.OCR, "assistant:screen", taskId, false, {}, allowed, checkSensitiveOcrText = true) { guard ->
            recognize(image, taskId, Source.OCR, RecognitionOrigin(RecognitionOrigin.Kind.ASSISTANT, null, false), guard)
        }

    /**
     * 系统截屏自动感知：纯本地离线 OCR（永不上传远程视觉 AI）。
     * 非支付截图（聊天/文章/风景）和敏感验证页直接静默丢弃，不入账、不留待确认草稿，不打扰日常截屏。
     */
    suspend fun processScreenshotWatch(
        image: ByteArray,
        eventKey: String,
        allowed: () -> Boolean,
    ): IngestResult {
        val gate = net.ankio.ledger.data.MigrationGate.process
        val ticket = gate.ticket()
        val guard = { gate.valid(ticket) && allowed() }
        if (!guard()) return IngestResult.Ignored
        if (app.store.hasCaptureEvent(eventKey)) return IngestResult.DuplicateSkipped
        val recognized = client.recognizePrepared(
            image = image,
            onPrepared = {},
            stillAllowed = guard,
            livePaymentAt = System.currentTimeMillis(),
            expenseOnly = false,
            entry = RecognitionOrigin(RecognitionOrigin.Kind.SCREENSHOT, null, automatic = true),
        )
        currentCoroutineContext().ensureActive()
        if (!guard()) return IngestResult.Ignored
        if (net.ankio.ledger.core.CapturePrivacy.sensitiveText(recognized.rawText)) {
            app.executionLog.recordRing("screenshot_watch", "capture", "privacy_skipped")
            return IngestResult.Skipped("检测到支付验证页，已静默跳过")
        }
        val skip = recognized.skipReason ?: net.ankio.ledger.core.TransactionRejection.reason(
            recognized.rawText,
            manualCapture = false,
        ) ?: recognized.bill?.takeIf { it.refund != null && it.amountCents == 0L }?.let { "已全额退款，不予记账" }
        if (skip != null) return IngestResult.Skipped(skip)

        // Ordinary screenshots (chats, web pages, photos) must be silently ignored.
        val bill = recognized.bill
        if (bill == null || !bill.reliable || bill.amountCents == null || bill.direction == null) {
            return IngestResult.Ignored
        }
        return app.coordinator.acceptRecognition(
            capture = Capture(Source.OCR, "screenshot_watch", recognized.rawText),
            bill = bill,
            screenshot = recognized.screenshot,
            merchantIcon = recognized.merchantIcon,
            eventKey = eventKey,
            requireReview = false,
            automatic = true,
            allowed = guard,
        )
    }

    private suspend fun recognize(image:ByteArray,taskId:Long?,source:Source,entry:RecognitionOrigin,guard:()->Boolean):net.ankio.ledger.ocr.RecognitionResult {
        val prepared:(ByteArray)->Unit={ bytes -> taskId?.let { app.tasks.prepared(it,bytes);app.changed() } }
        val liveAt=taskId?.let(app.tasks::livePaymentAt)
        val expenseOnly=taskId?.let(app.tasks::automatic)?:false
        val stored = taskId?.let { app.tasks.storedOrigin(it, source) }
        val verified = if (stored != null && entry.matches(source, stored) && expenseOnly == entry.automatic) entry
            else entry.copy(kind = RecognitionOrigin.Kind.UNKNOWN, packageName = entry.channel)
        return client.recognizePrepared(image, prepared, guard, liveAt, expenseOnly, verified)
    }

    private fun recordedMessage(cents:Long?)=if(cents==null)"已记账" else "已记账 ¥${net.ankio.ledger.core.Money.display(cents)}"

    private suspend fun processRecognition(source:Source,origin:String,taskId:Long?,requireReview:Boolean,beforeAccept:suspend ()->Unit,allowed:()->Boolean,
        checkSensitiveOcrText:Boolean=false,
        recognize:suspend (()->Boolean)->net.ankio.ledger.ocr.RecognitionResult):IngestResult {
        require(source == Source.OCR || source == Source.IMAGE)
        val gate = net.ankio.ledger.data.MigrationGate.process
        val ticket = gate.ticket()
        val guard={ gate.valid(ticket) && allowed() && (taskId==null || app.tasks.exists(taskId)) }
        try {
            val identity=taskId?.let(app.tasks::paymentIdentity)
            if(identity!=null && (app.store.hasCaptureEvent(identity) || app.tasks.legacyFrameRecords(taskId).any { app.store.get(it)!=null })) {
                synchronized(app.store) {
                    if(!guard())throw CancellationException("识别已停止")
                    app.store.rememberCaptureEvent(identity)
                }
                val record=(app.tasks.recordForPaymentIdentity(identity)?.let(app.store::get)
                    ?:app.tasks.legacyFrameRecords(taskId).firstNotNullOfOrNull(app.store::get))
                app.tasks.update(taskId,"DUPLICATE",recordedMessage(record?.bill?.amountCents),record?.id)
                app.tasks.diagnose(taskId,"stage","duplicate_before_model")
                app.changed();return IngestResult.DuplicateSkipped
            }
            taskId?.let { app.tasks.diagnose(it,"stage","local_recognition") }
            val timing=currentCoroutineContext()[RecognitionTiming]
            timing?.enter(RecognitionTiming.Stage.LOCAL)
            val recognized = recognize(guard)
            timing?.enter(RecognitionTiming.Stage.SAVE)
            taskId?.let { app.tasks.diagnose(it,"engine",recognized.engine) }
            currentCoroutineContext().ensureActive()
            beforeAccept()
            if(!guard())throw CancellationException("识别已停止")
            if(checkSensitiveOcrText && net.ankio.ledger.core.CapturePrivacy.sensitiveText(recognized.rawText)) {
                taskId?.let(app.tasks::delete)
                app.executionLog.recordRing("tile","capture","privacy_skipped")
                app.changed()
                return IngestResult.Skipped("检测到支付验证页，已丢弃截图")
            }
            val skip=recognized.skipReason ?: net.ankio.ledger.core.TransactionRejection.reason(recognized.rawText,
                manualCapture=taskId?.let(app.tasks::automatic)!=true) ?:
                recognized.bill?.takeIf { it.refund!=null && it.amountCents==0L }?.let { "已全额退款，不予记账" }
            skip?.let { message ->
                taskId?.let { app.tasks.update(it,"SKIPPED",message);app.tasks.diagnose(it,"stage","skipped_transaction") }
                app.changed();return IngestResult.Skipped(message)
            }
            taskId?.let {
                app.tasks.diagnose(it,"icon",recognized.iconStatus)
                if(recognized.iconDetails.isNotBlank())app.tasks.diagnose(it,"icon_details",recognized.iconDetails)
                app.tasks.diagnose(it,"stage","save_result")
            }
            val result=app.coordinator.acceptRecognition(Capture(source, origin, recognized.rawText), recognized.bill, recognized.screenshot, recognized.merchantIcon,
                eventKey=identity, requireReview=requireReview, automatic=taskId?.let(app.tasks::automatic)==true, allowed=guard)
            if(result==IngestResult.Ignored&&!guard())throw CancellationException("识别已停止")
            taskId?.let { id ->
                // Explain REVIEW without exporting the model response or financial fields.
                app.tasks.diagnose(id,"decision",org.json.JSONObject().apply {
                    put("validated",recognized.bill?.reliable==true)
                    put("hasAmount",recognized.bill?.amountCents!=null);put("hasDirection",recognized.bill?.direction!=null)
                    put("timeExplicit",recognized.bill?.timeExplicit==true)
                    if(result is IngestResult.Saved) {
                        put("state",result.record.state.name);put("possibleDuplicate",result.record.duplicateId!=null)
                        if(result.record.state==net.ankio.ledger.core.RecordState.REVIEW)put("reviewReason",result.record.reason.take(220))
                    } else put("outcome",if(result==IngestResult.DuplicateSkipped)"duplicate_skipped" else "no_bill")
                }.toString())
                when(result) {
                    is IngestResult.Saved -> app.tasks.update(id,if(result.record.state==net.ankio.ledger.core.RecordState.REVIEW) "REVIEW" else "SUCCEEDED",if(result.record.state==net.ankio.ledger.core.RecordState.REVIEW) result.record.reason else recordedMessage(result.record.bill.amountCents),result.record.id)
                    IngestResult.DuplicateSkipped -> {
                        val capture=Capture(source,origin,recognized.rawText)
                        // The primary legacy field may still be a Taobao order ID;
                        // resolve an Alipay/WeChat alias through the scoped index first.
                        val imported = requireReview && capture.isImportedImage()
                        val original=recognized.bill?.let {
                            app.store.matchingImageReview(capture, it, recognized.screenshot, imported)
                                ?: app.store.matchingIdentity(capture, it)
                        } ?: run {
                            val exact=recognized.bill?.let { bill -> net.ankio.ledger.core.DuplicateDetector.find(capture,bill,app.store.all().map { it.existing() }) } as? net.ankio.ledger.core.Duplicate.Exact
                            exact?.id?.let(app.store::get)
                        }
                        val message = if (original?.state == net.ankio.ledger.core.RecordState.REVIEW) "已在待确认中"
                            else recordedMessage(original?.bill?.amountCents ?: recognized.bill?.amountCents)
                        app.tasks.update(id,"DUPLICATE",message,original?.id)
                    }
                    IngestResult.Ignored -> app.tasks.update(id,"NO_BILL", if((origin=="share"||origin=="image") && !app.visionSettings.allows(origin))
                        "未识别到账单：本次未使用 AI，请检查「AI 设置」" else "未识别到单笔账单，可换到账单详情页重试")
                    is IngestResult.Skipped -> app.tasks.update(id,"SKIPPED",result.message)
                }
                app.tasks.diagnose(id,"stage","finished")
                app.changed()
            }
            return result
        } catch(error:CancellationException) {
            taskId?.let { app.tasks.update(it,"CANCELLED","识别已停止，未新增账单");app.changed() };throw error
        } catch(error:Exception) {
            app.executionLog.recordRing("model","local","failed",org.json.JSONObject().put("errorType",error.javaClass.simpleName)
                .put("message",(error as? net.ankio.ledger.ocr.RecognitionException)?.userMessage?:"识别失败"))
            taskId?.let { app.tasks.update(it,"FAILED",(error as? net.ankio.ledger.ocr.RecognitionException)?.userMessage?:"识别失败，请换一张清晰截图重试");app.changed() };throw error
        }
    }
}
