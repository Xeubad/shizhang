package net.ankio.ledger

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.ocr.RecognitionSession
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.CategoryHint
import net.ankio.ledger.ocr.CategoryMemory
import net.ankio.ledger.ocr.VisionAiClient
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.capture.ImageImporter
import androidx.core.content.pm.ShortcutManagerCompat
import net.ankio.ledger.data.*

class LedgerApp : Application() {
    var ledgerReady = false
        get() = field && !MigrationGate.process.locked
        private set

    override fun onLowMemory() {
        super.onLowMemory()
        net.ankio.ledger.ocr.LocalOcr.releaseShared()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            net.ankio.ledger.ocr.LocalOcr.releaseShared()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!store.recoverMigration()) {
            taskRecovery.completeExceptionally(IllegalStateException("账本恢复待复核，暂停写入"))
            return
        }
        store.categoryOperations.recover()
        ledgerReady = true
        recognitionSession
        // 清理 0.5.119/0.5.120 发布过的分享快捷方式，避免撤掉入口后仍留在分享面板
        runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(this) }
        getSystemService(android.app.NotificationManager::class.java).apply {
            // Remove the previous version's runtime/result channels during upgrade.
            listOf("shake_ledger","capture_repair","capture_feedback").forEach(::deleteNotificationChannel)
        }
        scope.launch {
            try {
                tasks.recoverInterrupted(preserveCurrentSession=true)
                taskRecovery.complete(Unit)
            } catch (error: Throwable) {
                taskRecovery.completeExceptionally(error)
                throw error
            }
            store.readableDatabase
            store.purgeExpiredDeletes().forEach(tasks::deleteForRecord)
            store.pendingDeletion()?.let { deletion ->
                scope.launch {
                    delay((deletion.expiresAt-System.currentTimeMillis()).coerceAtLeast(0)+150)
                    val purged = store.purgeExpiredDeletes()
                    if (purged.isNotEmpty()) {
                        purged.forEach(tasks::deleteForRecord)
                        changed()
                    }
                }
            }
            for(record in store.merchantLabelRepairCandidates()) {
                val image=store.screenshot(record.id)?:continue
                runCatching {
                    val result=net.ankio.ledger.ocr.LocalRecognitionClient(this@LedgerApp).recognizePrepared(image,
                        receivedAt=record.capture.receivedAt,origin=record.capture.origin)
                    result.bill?.let { store.repairMerchantLabel(record.id,it,result.merchantIcon) }
                }
            }
            // 上次进程在运行中被终止：把未完成的助手轮次标记为已中断。
            runCatching { assistant.sessions.recoverInterrupted() }
            store.discardRejectedDrafts().forEach { (id,message) -> tasks.skipRefundReceipt(id,message) }
            store.discardStandaloneRefundReceipts().forEach { tasks.skipRefundReceipt(it) }
            store.reconcilePendingRefunds().forEach { (from,to) -> tasks.reassignRecord(from,to) }
            store.reconcilePendingDuplicates().forEach { (from,to) ->
                val cents=store.get(to)?.bill?.amountCents
                tasks.reassignRecord(from,to,if(cents==null)"已记账" else "已记账 ¥${net.ankio.ledger.core.Money.display(cents)}")
            }
            screenshots.cleanup();changed();captureQueue.resume()
            runCatching { net.ankio.ledger.backup.AutoBackupScheduler.sync(this@LedgerApp, cloudBackupSettings.config()) }
        }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val taskRecovery = CompletableDeferred<Unit>()
    val revision = MutableStateFlow(0L)
    val store by lazy { LedgerStore(this) }
    val tasks by lazy { RecognitionTasks(this) }
    val screenshots by lazy { ScreenshotStore.get(this) }
    val monthlyBudget by lazy { MonthlyBudget(this) }
    val reimbursements by lazy { ReimbursementTracker(this) }
    val recurringBills by lazy { RecurringBillsStore(this) }
    val quickTemplates by lazy { QuickTemplatesStore(this) }
    val privacyLock by lazy { net.ankio.ledger.ui.PrivacyLockManager(this) }
    val quickAiParser by lazy {
        net.ankio.ledger.ocr.QuickAiParser(onUsage = { model, usage ->
            tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_ASSISTANT, model, usage)
            changed()
        })
    }
    val captureQueue by lazy { net.ankio.ledger.capture.PaymentRecognitionQueue(this) }
    val executionLog by lazy { ExecutionLog(this) }
    val channels by lazy { ChannelSettings(this) }
    val shakeRuntime by lazy { net.ankio.ledger.capture.ShakeRuntime(this) }
    val captureHealth by lazy { net.ankio.ledger.capture.CaptureHealth(this) }
    val recognitionSession by lazy { RecognitionSession(this) }
    val visionSettings by lazy { VisionAiSettings(this) }
    val tokenUsage by lazy { net.ankio.ledger.ocr.AiTokenUsageStore(this) }
    val modelsDevPricing by lazy { net.ankio.ledger.ocr.ModelsDevPricing(this) }
    val assistant by lazy { net.ankio.ledger.assistant.AssistantController(this) }
    val visionClient by lazy {
        VisionAiClient(onUsage = { model, usage ->
            tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_VISION, model, usage)
            changed()
        })
    }
    // 云备份：配置、服务与设置页状态；文件列表和测试结果只保留在内存。
    val cloudBackupSettings by lazy { net.ankio.ledger.backup.CloudBackupSettings(this) }
    val cloudBackup by lazy {
        net.ankio.ledger.backup.CloudBackupService(cloudBackupSettings, store, channels, cacheDir)
    }
    @Volatile var cloudBackupBusy = false
    @Volatile var cloudBackupMessage = ""
    @Volatile var cloudBackupTesting = false
    @Volatile var cloudBackupTestResult = ""
    @Volatile var cloudBackupFiles: List<net.ankio.ledger.backup.CloudFile> = emptyList()
    // 设置页的连通性测试结果；只在内存中保留，重启后清空。
    @Volatile var visionTesting = false
    @Volatile var visionTestResult = ""
    @Volatile var visionModelsFetching = false
    @Volatile var visionModelsError = ""
    @Volatile var visionModels: List<String> = emptyList()
    @Volatile var modelsDevSyncing = false
    @Volatile var modelsDevMessage = ""
    // 助手连接测试与工具探针结果；只在内存中保留。
    @Volatile var assistantTesting = false
    @Volatile var assistantTestResult = ""
    // 识别阶段只读分类建议：商户档案 > 历史统计，合法值由账本下发（含自定义分类）。
    val recognizer by lazy {
        OcrClient(this, categoryMemory = CategoryMemory { merchant, direction ->
            val name = merchant.trim().takeIf(::isTrustedMerchant)
            val key = name?.let(MerchantNames::key)
            val current = key?.let { store.merchantProfile(it, direction) }?.takeIf { it.category.isNotBlank() }
            // 旧版空名称档案仍可按键取分类，提示词只使用可信名称。
            val named = current?.takeIf { isTrustedMerchant(it.merchantName) }
            val hints = (listOfNotNull(named) + store.recentProfiles(direction, trustedOnly = true))
                .distinctBy { it.merchantKey }.take(MerchantProfiles.RECENT_LIMIT)
                .map { CategoryHint(it.merchantName, it.category) }
            CategoryMemory.Suggestion(
                memory = current?.category,
                manual = key?.let { store.merchantPreference(it, direction) },
                brand = key?.let { store.resolveAlias(it, direction)?.preference(it, direction) },
                history = name?.let { store.categoryHistory(it, direction) }.orEmpty(),
                categories = store.categoryNames(direction),
                profiles = hints,
                catalogPaths = store.catalogPaths(direction),
            )
        })
    }
    val importer by lazy { ImageImporter(this) }
    val coordinator by lazy { CaptureCoordinator(this) }
    fun changed() {
        revision.value = System.nanoTime()
        net.ankio.ledger.ui.ShizhangWidgetProvider.refreshAll(this)
    }
}

val Context.ledger: LedgerApp get() = applicationContext as LedgerApp
