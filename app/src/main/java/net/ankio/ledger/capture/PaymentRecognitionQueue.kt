package net.ankio.ledger.capture

import kotlinx.coroutines.*
import kotlin.coroutines.EmptyCoroutineContext
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.capture.RecognitionTiming.Stage
import net.ankio.ledger.ocr.RecognitionException
import net.ankio.ledger.ocr.RecognitionOrigin
import net.ankio.ledger.data.IngestResult

/** Disk-backed images, bounded pending count, one model call at a time. Acquisition has its own lock. */
class PaymentRecognitionQueue(private val app:LedgerApp,
    private val taskRecovery:Deferred<Unit> = app.taskRecovery,
    private val hasCapturePermission:()->Boolean={app.channels.permitted(ChannelSettings.Channel.OCR)}) {
    private data class Entry(val automatic:Boolean,val pkg:String,val job:Job)
    private val jobs=linkedMapOf<Long,Entry>()
    private val modelSlot=RecognitionSlot()
    @Synchronized fun hasCapacity()=jobs.size<MAX_PENDING
    @Synchronized fun size()=jobs.size

    internal fun authorization(automatic:Boolean,pkg:String):RecognitionAuthorization {
        val channel=ChannelSettings.Channel.OCR
        return RecognitionAuthorization(
            channelGeneration={ if(automatic)app.channels.automaticGeneration(pkg) else app.channels.generation(channel) },
            sessionGeneration={ app.recognitionSession.generation },
            permitted={ hasCapturePermission() && if(automatic)app.channels.autoAllowed(pkg) else app.channels.enabled(channel) }
        )
    }

    fun enqueue(id:Long,pkg:String,automatic:Boolean,
        factory:()->CaptureProcessor={CaptureProcessor(app)},feedback:((String,Boolean)->Unit)?=null):Boolean =
        register(id,pkg,automatic,authorization(automatic,pkg),null,factory,feedback)

    // QUEUED 一旦写入即可被 resume 发现。持锁到注册结束，失败时先撤销可恢复状态。
    @Synchronized internal fun enqueueCapture(id:Long,pkg:String,automatic:Boolean,image:ByteArray,
        authorization:RecognitionAuthorization,acquiring:()->Boolean,timing:RecognitionTiming?,factory:()->CaptureProcessor):Boolean {
        if(jobs.containsKey(id))return true
        if(!hasCapacity())return false
        try {
            authorization.persist(acquiring) { app.tasks.queued(id,image) }
            return register(id,pkg,automatic,authorization,timing,factory,null)
        } catch(error:Exception) {
            cancelTask(id)
            throw error
        }
    }

    private fun cancelTask(id:Long) {
        app.tasks.update(id,"CANCELLED","识别已停止，未新增账单")
    }

    @Synchronized private fun register(id:Long,pkg:String,automatic:Boolean,authorization:RecognitionAuthorization,
        timing:RecognitionTiming?,factory:()->CaptureProcessor,feedback:((String,Boolean)->Unit)?):Boolean {
        if(jobs.containsKey(id))return true
        if(!hasCapacity())return false
        fun allowed()=app.tasks.exists(id) && authorization.valid()
        if(!allowed()) {
            timing?.stop()
            cancelTask(id)
            app.changed()
            return true
        }
        timing?.onFinished { sample ->
            // 帧提交回调运行于主线程，写入交由应用的 IO 协程，不依赖已结束的队列任务。
            app.scope.launch {
                try {
                    if (app.tasks.savePaymentTiming(id, sample)) app.changed()
                } catch (error: Exception) {
                    android.util.Log.w("RecognitionTiming", "Timing unavailable: ${error.javaClass.simpleName}")
                }
            }
        }
        timing?.enter(Stage.QUEUE)
        val work=app.scope.launch(timing ?: EmptyCoroutineContext,start=CoroutineStart.LAZY) {
            val worker=coroutineContext.job
            fun active()=worker.isActive && allowed()
            var withdraw:(()->Unit)?=null
            fun report(message:String,loading:Boolean) {
                if(feedback!=null)feedback(message,loading)
                else {
                    val cleanup=deliver(id,message,loading,automatic,if(loading)null else timing)
                    if(loading && cleanup!=null) {
                        withdraw?.invoke()
                        withdraw=cleanup
                    }
                }
            }
            try {
                taskRecovery.await()
                modelSlot.run(::active,queued={
                    if(automatic && pkg==PaymentApps.ALIPAY)report("已排队",true)
                }) {
                    timing?.enter(Stage.LOAD)
                    val image=app.tasks.image(id)?:throw RecognitionException("本次截图已失效，请重新摇一摇补录")
                    requireRecognitionActive(::active)
                    report("正在识别…",true)
                    requireRecognitionActive(::active)
                    val processor=factory()
                    requireRecognitionActive(::active)
                    val result=processor.processPrepared(image,RecognitionOrigin.queued(pkg, automatic),id,::active)
                    requireRecognitionActive(::active)
                    var message=completedMessage(id,result)
                    if(message.startsWith("已记账 ¥") && app.tasks.recordId(id)?.let { app.captureHealth.successful(it,pkg) }!=true)
                        message="账单已移除，未新增记账"
                    requireRecognitionActive(::active)
                    timing?.enter(Stage.FEEDBACK)
                    if (result !is IngestResult.Saved || !message.startsWith("已记账 ¥")) timing?.stop()
                    report(message,false)
                }
            } catch(cancelled:CancellationException) {
                timing?.stop()
                cancelTask(id)
            } catch(error:Exception) {
                timing?.stop()
                android.util.Log.w("PaymentRecognition", "Task #$id failed ($pkg): ${error.javaClass.simpleName}", error)
                app.executionLog.recordRing(
                    "model",
                    "queue",
                    "failed",
                    org.json.JSONObject()
                        .put("taskId", id)
                        .put("automatic", automatic)
                        .put("errorType", error.javaClass.simpleName)
                )
                if(!active())cancelTask(id)
                else {
                    val message=(error as? RecognitionException)?.userMessage?:"识别失败，请重新补录"
                    app.tasks.update(id,"FAILED",message)
                    if(active())report(message,false)
                }
            } finally {
                withdraw?.invoke()
            }
        }
        jobs[id]=Entry(automatic,pkg,work)
        // 延迟启动的协程可能在进入协程体前被取消，移除前先阻止恢复旧任务。
        work.invokeOnCompletion { cause ->
            if(cause!=null)timing?.stop()
            synchronized(this@PaymentRecognitionQueue) {
                if(cause is CancellationException)cancelTask(id)
                jobs.remove(id)
            }
            app.changed()
            runCatching { app.screenshots.cleanup() }
            if(app.scope.isActive)resume()
        }
        work.start();return true
    }

    /** A model response and an old duplicate message are not proof of a live bill. */
    internal fun completedMessage(id:Long,result:IngestResult):String = when(result) {
        is IngestResult.Saved,IngestResult.DuplicateSkipped -> {
            val linked=app.tasks.recordId(id)
            val record=linked?.let(app.store::get)
            when {
                record==null || result is IngestResult.Saved && result.record.id!=linked -> "账单已移除，未新增记账"
                record.state==net.ankio.ledger.core.RecordState.REVIEW -> "金额待核对，请打开账单"
                record.state!=net.ankio.ledger.core.RecordState.POSTED || record.bill.amountCents==null -> "账单未入账，请重试"
                else -> "已记账 ¥${net.ankio.ledger.core.Money.display(record.bill.amountCents!!)}"
            }
        }
        IngestResult.Ignored -> "未识别到金额，请重试"
        is IngestResult.Skipped -> result.message
    }
    private fun deliver(id:Long,message:String,loading:Boolean,automatic:Boolean,timing:RecognitionTiming?):(()->Unit)? {
        val linked=if(!loading && message.startsWith("已记账 ¥"))app.tasks.recordId(id)?.takeIf { app.store.get(it)!=null } else null
        val display=if(!loading && message.startsWith("已记账 ¥") && linked==null)"账单已移除，未新增记账" else message
        val service=ScreenCaptureService.current
        if(service!=null)return service.showQueuedFeedback(display,loading,linked,automatic,id,timing)
        if(!loading) { app.channels.status(display);app.changed() }
        timing?.stop()
        return null
    }

    /** Called after service connection as well as application start, never while permission is still binding. */
    @Synchronized fun resume(factory:()->CaptureProcessor={CaptureProcessor(app)},feedback:((Long,String,Boolean)->Unit)?=null) {
        if(!taskRecovery.isCompleted || taskRecovery.isCancelled)return
        if(!hasCapturePermission())return
        for((id,origin) in app.tasks.pendingQueued()) {
            if(jobs.containsKey(id))continue
            val entry = RecognitionOrigin.parse(origin)
            val automatic = entry.automatic
            val pkg = entry.packageName.orEmpty()
            val original=authorization(automatic,pkg)
            val allowed = when (entry.kind) {
                RecognitionOrigin.Kind.PAYMENT -> app.channels.autoAllowed(pkg)
                RecognitionOrigin.Kind.SHAKE -> app.channels.enabled(ChannelSettings.Channel.OCR)
                else -> false
            }
            if(!allowed) { app.tasks.update(id,"CANCELLED","识别授权已关闭，未新增账单");continue }
            if(!hasCapacity())break
            register(id,pkg,automatic,original,null,factory,feedback?.let { send ->
                { message,loading -> send(id,message,loading) }
            })
        }
    }
    @Synchronized fun cancelAutomatic(pkg:String?=null) {
        jobs.values.filter { it.automatic && (pkg==null || it.pkg==pkg) }.forEach { it.job.cancel() }
        app.tasks.pendingQueued().filter { (_,origin)->origin.startsWith("payment_auto:") && (pkg==null || origin=="payment_auto:$pkg") }
            .forEach { app.tasks.update(it.first,"CANCELLED","自动识别已关闭，未新增账单") }
    }
    @Synchronized fun cancelShake() {
        jobs.values.filter { !it.automatic }.forEach { it.job.cancel() }
        app.tasks.pendingQueued().filter { it.second.startsWith("shake:") }.forEach { app.tasks.update(it.first,"CANCELLED","摇一摇已关闭，未新增账单") }
    }
    fun cancelAll() { cancelAutomatic();cancelShake() }
    companion object { const val MAX_PENDING=8 }
}
