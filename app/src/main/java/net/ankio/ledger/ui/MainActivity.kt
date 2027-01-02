package net.ankio.ledger.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Process
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.WindowInsets
import android.view.View
import android.view.WindowInsetsController
import android.webkit.*
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.core.text.htmlEncode
import kotlinx.coroutines.*
import net.ankio.ledger.ocr.MerchantIconEncoding
import net.ankio.ledger.BuildConfig
import net.ankio.ledger.R
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.capture.ImageImportState
import net.ankio.ledger.capture.CaptureRuntime
import net.ankio.ledger.capture.ResultPopupConfig
import net.ankio.ledger.capture.ResultPopupPreferences
import net.ankio.ledger.capture.ScreenCaptureService
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.data.*
import net.ankio.ledger.ledger
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** Bundled HTML is the presentation layer; all ledger operations stay in the native local store. */
class MainActivity : Activity() {
    val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal var migrationTargetReader: (() -> TargetSnapshot?)? = null
    private val migrationWizard = MigrationWizard(this,
        readTarget = { migrationTargetReader?.invoke() },
        submit = if (MIGRATION_WRITES_ENABLED) { lease, plan ->
            ledger.store.applyMigration(lease, plan)
        } else null
    )

    internal fun openMigrationWizard() = legacyMergeToken == null && migrationWizard.open()

    private val backupDiscovery by lazy { LegacyBackupDiscovery(this) }
    private val backupSelection = BackupRequestSlot()
    private val backupScan = BackupRequestSlot()
    private var backupSelectionJob: Job? = null
    private var legacyMergeToken: BackupRequestSlot.Token? = null
    private var backupScanJob: Job? = null
    private var backupScanSignal: CancellationSignal? = null
    private var wizardSelection = false
    private var selectionCandidate: Pair<BackupScanRound, String>? = null
    private var wizardScan = false
    private var wizardTree: Uri? = null
    private data class BackupScanRound(
        val token: BackupRequestSlot.Token, val tree: Uri?, val oldAppVisible: Boolean,
        val candidates: BackupCandidateRound<BackupCandidate>
    )
    private var shownCandidates: BackupScanRound? = null
    private enum class BackupPickerKind { RESTORE, WIZARD, TREE }
    private data class BackupPicker(val code: Int, val token: BackupRequestSlot.Token, val kind: BackupPickerKind)
    private var backupPicker: BackupPicker? = null
    private var nextBackupPicker = RESTORE_REQUEST

    private var cloudMigrationGuide: MintDialog? = null

    internal fun showCloudMigrationGuide() {
        if (cloudMigrationGuide != null) return
        val sheet = MintDialog(this, "预览云端备份")
        cloudMigrationGuide = sheet
        sheet.dialog.setOnDismissListener { cloudMigrationGuide = null }
        sheet.content.addView(sheet.text(CLOUD_MIGRATION_GUIDE))
        sheet.action("知道了", true) { sheet.dismiss() }
        sheet.show()
    }

    lateinit var webView: WebView
        private set
    lateinit var pageHost: FrameLayout
        private set
    internal var modelPage: EmbeddedModelPage? = null
    internal var popupPreview: PopupPreview? = null
        private set
    private var popupActive = false
    internal var popupContext: Context = this
    private val popupPreferences by lazy { ResultPopupPreferences(popupContext) }
    private var csvPreviewSheet: MintDialog? = null
    private var ready = false
    private var nextImageRequest = IMAGE_REQUEST
    private var pendingImageRequest: Int? = null
    private var imageTaskId: Long? = null
    private var imageContext: String? = null
    // 手记面板自行跟踪编辑中断。其他入口仅在发起选图的草稿仍一致时展示结果。
    private val imageContextScript = """(s => s.manualPanel && s.manualImport ? 'manual' :
        JSON.stringify([s.page,s.manualPanel,s.recordPanel,s.draft,s.manual]))(window.LedgerUI.getState())"""
    private var pendingCaptureRepair=false
    private var pendingRecordId:Long?=null
    private var pendingOpenManual=false
    private var pendingOpenImagePicker=false
    private var lockOverlay: View? = null
    private var lockUnlockedAt = 0L
    private var backgroundedAt = 0L
    private var pendingChannel: ChannelSettings.Channel? = null
    internal val permissionSetup by lazy { PermissionSetupController(this) }
    internal val billReports by lazy { BillReportController(this) }
    internal val forkUpdate by lazy { ForkUpdate(this) }
    private data class PreparedCsvExport(val mode:String,val from:String,val through:String,val records:List<LedgerRecord>)
    private val preparedCsvExports=mutableMapOf<String,PreparedCsvExport>()
    private var csvExportContext:PreparedCsvExport?=null
    @Volatile private var savedPageState: String? = null
    @Volatile private var previewBytes: ByteArray? = null
    private val localOrigin = "https://appassets.androidplatform.net"

    override fun attachBaseContext(newBase: Context) {
        // Native WebView date/time dialogs belong to this Chinese interface,
        // independently of the device's chosen system language.
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        val configuration = Configuration(newBase.resources.configuration).apply {
            setLocale(Locale.SIMPLIFIED_CHINESE)
        }
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.NativeControlsTheme)
        super.onCreate(savedInstanceState)
        if (!ledger.ledgerReady) {
            message("账本恢复待复核，已暂停写入")
            finish()
            return
        }
        forkUpdate.restoreState(savedInstanceState)
        billReports.restore()
        nextBackupPicker = savedInstanceState?.getInt("nextBackupPicker", RESTORE_REQUEST) ?: RESTORE_REQUEST
        nextImageRequest = savedInstanceState?.getInt("nextImageRequest", IMAGE_REQUEST) ?: IMAGE_REQUEST
        pendingImageRequest = savedInstanceState?.getInt("pendingImageRequest")?.takeIf { it > 0 }
        imageTaskId = savedInstanceState?.getLong("imageTaskId")?.takeIf { it > 0 }
        imageContext = savedInstanceState?.getString("imageContext")
        shareTaskId = savedInstanceState?.getLong("shareTaskId")?.takeIf { it > 0 }
        shareRecordUid = savedInstanceState?.getString("shareRecordUid")
        shareFlow = shareTaskId != null
        pendingCaptureRepair=intent.action==net.ankio.ledger.capture.CaptureHealth.REPAIR
        pendingOpenManual = savedInstanceState == null && intent.action == OPEN_MANUAL
        pendingOpenImagePicker = savedInstanceState == null && intent.action == OPEN_IMAGE_PICKER
        pendingRecordId=savedInstanceState?.getLong("pendingRecordId",0)?.takeIf { it>0 }
            ?:intent.takeIf { it.action==OPEN_RECORD }?.getLongExtra("recordId",0)?.takeIf { it>0 }
        // 分享进来的图片要在 URI 授权失效前立即开始识别，因此放在 onCreate 早期。
        // 只在首次创建时消费：旋转或进程恢复时 URI 授权已失效，识别本身在 app scope 里继续跑，
        // 重建后靠状态流重新接上即可，重复导入会多出一笔。
        if(savedInstanceState==null) consumeSharedImage(intent)
        window.setDecorFitsSystemWindows(false)
        savedPageState = savedInstanceState?.getString("pageState")
        pendingChannel = savedInstanceState?.getString("pendingChannel")?.let { key -> ChannelSettings.Channel.entries.firstOrNull { it.key == key } }
        savedInstanceState?.getString("permissionSetup")?.let { json -> runCatching { permissionSetup.restoreState(JSONObject(json)) } }
        previewBytes = ledger.importer.previewBytes
        val themePrefs = getSharedPreferences("panel_theme_prefs", MODE_PRIVATE)
        val initialBg = themePrefs.getInt("bgColor", Color.rgb(251, 247, 240))
        val initialDark = themePrefs.getBoolean("isDark", false)
        val outer = FrameLayout(this).apply { setBackgroundColor(initialBg) }
        pageHost = outer
        webView = WebView(this).apply {
            setBackgroundColor(initialBg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.blockNetworkLoads = true
            settings.textZoom = (resources.configuration.fontScale * 100).toInt().coerceAtLeast(100)
            addJavascriptInterface(LedgerWebBridge(this@MainActivity), "LedgerNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse {
                    val uri = request?.url
                    if (uri?.scheme != "https" || uri.host != "appassets.androidplatform.net") return missing()
                    return try {
                        if (uri.path == "/capture.png") {
                            val bytes = previewBytes ?: return missing()
                            WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bytes))
                        } else if (uri.path?.startsWith("/task-capture/") == true) {
                            val id = Regex("^/task-capture/([1-9][0-9]*)\\.jpg$").matchEntire(uri.path!!)
                                ?.groupValues?.get(1)?.toLongOrNull() ?: return missing()
                            val bytes = ledger.tasks.image(id) ?: return missing()
                            WebResourceResponse("image/jpeg",null,ByteArrayInputStream(bytes))
                        } else if (uri.path?.startsWith("/merchant-icon/") == true) {
                            val key = Regex("^/merchant-icon/([a-f0-9]{64})\\.img$").matchEntire(uri.path!!)
                                ?.groupValues?.get(1) ?: return missing()
                            val bytes = ledger.store.merchantIconAsset(key) ?: return missing()
                            val mime = MerchantIconEncoding.mime(bytes) ?: return missing()
                            WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
                        } else if (uri.path?.startsWith("/record-history/") == true) {
                            val match = Regex("^/record-history/([1-9][0-9]*)/([1-9][0-9]*)\\.jpg$").matchEntire(uri.path!!)
                                ?: return missing()
                            val id = match.groupValues[1].toLongOrNull() ?: return missing()
                            val sequence = match.groupValues[2].toIntOrNull() ?: return missing()
                            val bytes = ledger.store.historyScreenshot(id, sequence) ?: return missing()
                            WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bytes))
                        } else if (uri.path?.startsWith("/record-capture/") == true) {
                            val id = Regex("^/record-capture/([1-9][0-9]*)\\.jpg$").matchEntire(uri.path!!)
                                ?.groupValues?.get(1)?.toLongOrNull() ?: return missing()
                            val bytes = ledger.store.screenshot(id) ?: return missing()
                            WebResourceResponse("image/jpeg", null, ByteArrayInputStream(bytes))
                        } else {
                            val path = uri.path?.removePrefix("/") ?: return missing()
                            if (path.contains("..") || !path.startsWith("web/")) return missing()
                            val mime = when {
                                path.endsWith(".html") -> "text/html"
                                path.endsWith(".css") -> "text/css"
                                path.endsWith(".js") -> "application/javascript"
                                path.endsWith(".woff2") -> "font/woff2"
                                path.endsWith(".png") -> "image/png"
                                else -> "application/octet-stream"
                            }
                            WebResourceResponse(mime, if (mime.startsWith("text/") || mime.contains("javascript")) "UTF-8" else null, assets.open(path))
                        }
                    } catch (_: Exception) { missing() }
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    ready = true
                    dispatch("fontScale", resources.configuration.fontScale.toString())
                    savedPageState?.let { state -> dispatch("restoreState", state) }
                    savedPageState = null
                    refresh()
                    if (imageContext == "manual") imageTaskId?.let { sendImageStatus(it, true) }
                    renderImportState(ledger.importer.state.value)
                    permissionSetup.resume()
                    resumeCaptureRepair()
                    openPendingRecord()
                    openPendingManual()
                    openPendingImagePicker()
                }
            }
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        outer.addView(webView, FrameLayout.LayoutParams(-1, -1))
        outer.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            val keyboard=if(modelPage==null)(insets.getInsets(WindowInsets.Type.ime()).bottom-safe.bottom).coerceAtLeast(0) else 0
            val webParams=webView.layoutParams as FrameLayout.LayoutParams
            if(webParams.bottomMargin!=keyboard) { webParams.bottomMargin=keyboard;webView.layoutParams=webParams }
            insets
        }
        setContentView(outer)
        applySystemBarTone(initialDark)
        applyPrivacyWindowFlags()
        if (ledger.privacyLock.enabled()) showPrivacyLock()
        outer.requestApplyInsets()
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        requestFeedbackPermission()
        webView.loadUrl("$localOrigin/web/index.html")
        uiScope.launch { ledger.revision.collect { refresh() } }
        uiScope.launch {
            ledger.importer.state.collect { state -> renderImportState(state) }
        }
    }

    private fun applySystemBarTone(isDark: Boolean) {
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (isDark) 0 else mask, mask)
    }

    internal fun updatePanelThemeChrome(bgHex: String, isDark: Boolean) {
        val color = runCatching { Color.parseColor(bgHex) }.getOrNull() ?: return
        getSharedPreferences("panel_theme_prefs", MODE_PRIVATE)
            .edit()
            .putInt("bgColor", color)
            .putBoolean("isDark", isDark)
            .apply()
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            pageHost.setBackgroundColor(color)
            webView.setBackgroundColor(color)
            applySystemBarTone(isDark)
        }
    }

    private fun requestFeedbackPermission() {
        if(Build.VERSION.SDK_INT>=36 && ledger.channels.captureEnabled() &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val prompts=getSharedPreferences("notification_feedback",MODE_PRIVATE)
            if(!prompts.getBoolean("requested",false)) {
                prompts.edit().putBoolean("requested",true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),17)
            }
        }
    }

    private fun shareEvent(taskId:Long)=JSONObject().put("origin","share").put("taskId",taskId)

    private fun sendShareStart(taskId:Long) {
        dispatch("importStatus",shareEvent(taskId).put("working",true)
            .put("ai",ledger.visionSettings.allows("share")).toString())
    }

    private fun sendSharePreview(taskId:Long) {
        if(previewBytes!=null)dispatch("preview",shareEvent(taskId)
            .put("url","$localOrigin/capture.png?v=${System.nanoTime()}").toString())
    }

    private fun renderImportState(state: ImageImportState) {
        if (!ready || state !== ledger.importer.state.value) return
        when (state) {
            ImageImportState.Working -> {
                if (ledger.importer.activeOrigin != "share") return
                val taskId=ledger.importer.activeTask ?: return
                sendShareStart(taskId)
                previewBytes = ledger.importer.previewBytes
                sendSharePreview(taskId)
            }
            is ImageImportState.Finished -> {
                if (state.origin == "image") {
                    finishImage(state, state.taskId, state.result, null)
                    return
                }
                if (state.origin == "share" && shareTaskId != null && state.taskId != shareTaskId) return
                if (!ledger.importer.consume(state)) return
                // 冷启动时页面可能只收到终态，前端按任务编号忽略重复开始事件。
                sendShareStart(state.taskId)
                refresh()
                when (val result = state.result) {
                    is IngestResult.Saved -> {
                        val persisted=ledger.store.get(result.record.id)?.takeIf { it.uid == result.record.uid }
                        if(persisted==null) {
                            endShareFlow()
                            dispatch("importStatus",shareEvent(state.taskId).put("working",false).toString())
                            message("账单已移除")
                            return
                        }
                        previewBytes = ledger.importer.previewBytes
                        sendSharePreview(state.taskId)
                        dispatch("openRecord",shareEvent(state.taskId).put("recordId",persisted.id).toString())
                        val amount=persisted.bill.amountCents
                        // 只有停在待确认的账单才需要等用户确认后返回原应用；
                        // 直接入账或补到已有记录时分享流程到此结束，否则标志位会污染下一次手动导入
                        if(persisted.state==RecordState.REVIEW) {
                            if(shareFlow) shareRecordUid=persisted.uid
                            message(if(shareFlow)"识别完成，请核对后确认记账" else "金额待核对")
                        } else {
                            endShareFlow()
                            if(amount!=null) {
                                ledger.captureHealth.successful(persisted.id,"image")
                                message("已记账 ¥${net.ankio.ledger.core.Money.display(amount)}")
                            } else message("金额待核对")
                        }
                    }
                    IngestResult.DuplicateSkipped -> {
                        val original=ledger.tasks.recordId(state.taskId)?.let(ledger.store::get)
                        if(original!=null) {
                            dispatch("openRecord",shareEvent(state.taskId).put("recordId",original.id).put("duplicate",true).toString())
                            message(if(original.state==RecordState.REVIEW)"已有待核账单，请从账本打开后确认" else "这笔已经记过")
                        } else {
                            dispatch("importStatus",shareEvent(state.taskId).put("working",false).toString())
                            message("识别完成，请查看账本")
                        }
                        endShareFlow()
                    }
                    IngestResult.Ignored -> {
                        dispatch("importStatus",shareEvent(state.taskId).put("working",false).toString())
                        // 没有识别结果时说明原因：分享/导入页常见的失败其实是 AI 没生效。
                        message(when {
                            ledger.visionSettings.apiKeyBroken() -> "未识别到账单：AI Key 已失效，请到 AI 设置重新填写"
                            shareFlow && !ledger.visionSettings.allows("share") -> "未识别到账单：本次未使用 AI，请检查 AI 设置"
                            else -> "没有识别到账单文字，可换图或手动记账"
                        })
                        endShareFlow()
                    }
                    is IngestResult.Skipped -> { dispatch("importStatus",shareEvent(state.taskId).put("working",false).toString());message(result.message);endShareFlow() }
                }
            }
            is ImageImportState.Failed -> {
                if (state.origin == "image") {
                    finishImage(state, state.taskId, null, state.message)
                    return
                }
                if (state.origin == "share" && shareTaskId != null && state.taskId != shareTaskId) return
                if (!ledger.importer.consume(state)) return
                // 冷启动时页面可能只收到终态，前端按任务编号忽略重复开始事件。
                sendShareStart(state.taskId)
                dispatch("importError",shareEvent(state.taskId).put("error",state.message).toString())
                // 未识别时留在拾账让用户重试，不自动返回原应用
                endShareFlow()
                message(state.message)
            }
            ImageImportState.Idle -> {
                // consume 也会同步发出 Idle，等结果处理结束后再判断是否为取消。
                val image = imageTaskId
                val share = shareTaskId
                webView.post {
                    if (ledger.importer.state.value != ImageImportState.Idle) return@post
                    if (image != null && imageTaskId == image) clearImageTask()
                    if (share != null && shareTaskId == share && shareRecordUid == null) {
                        dispatch("importError", shareEvent(share).put("error", "识别已停止，请重新分享截图").toString())
                        endShareFlow()
                    }
                }
            }
        }
    }

    private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    fun refresh() {
        // Capture continues in the background; rebuild the WebView only when it is visible.
        // onResume always requests a fresh snapshot, so no ledger updates are lost.
        if (!captureRestoreResumed) return
        if(ready && !permissionSetup.active)requestFeedbackPermission()
        if (previewBytes !== ledger.importer.previewBytes) {
            previewBytes = ledger.importer.previewBytes
            if (ledger.importer.activeOrigin == "share" && ledger.importer.state.value == ImageImportState.Working)
                ledger.importer.activeTask?.let(::sendSharePreview)
        }
        if (ready && !isDestroyed) dispatch("refresh", "null")
    }
    fun rememberPage(json: String) { savedPageState = json }
    internal fun dispatch(event: String, json: String) {
        if (ready && !isDestroyed) webView.evaluateJavascript("window.LedgerUI&&window.LedgerUI.event(${JSONObject.quote(event)},$json)", null)
    }
    internal fun showSetup(state:JSONObject) { if(ready)dispatch("permissionSetup",state.toString()) }
    internal fun setupRequestPermission(channel:ChannelSettings.Channel) { requestChannelPermission(channel);pendingChannel=null }
    internal fun setupEnableChannel(channel:ChannelSettings.Channel) { enableChannel(channel) }
    fun message(value: String) { if (ready) dispatch("message", JSONObject.quote(value)) else Toast.makeText(this, value, Toast.LENGTH_LONG).show() }
    internal fun openPopupEditor() {
        if (!popupActive || popupPreview != null || modelPage != null) return
        PopupEditor(this, popupPreferences.load(), popupPreferences::save).show()
    }

    internal fun previewSavedPopup() {
        if (!popupActive || modelPage != null || popupPreview != null) return
        showPopupPreview(popupPreferences.load())
    }

    internal fun showPopupPreview(config: ResultPopupConfig) {
        if (!popupActive || popupPreview != null || modelPage?.isClosing == true) return
        val preview = PopupPreview(pageHost, config, popupContext) { popupPreview = null }
        popupPreview = preview
        preview.show()
    }

    private fun handleBack() {
        popupPreview?.let { it.back(); return }
        modelPage?.let { it.back(); return }
        if (!ready) { finish(); return }
        webView.evaluateJavascript("window.LedgerUI.back()") { handled -> if (handled != "true") finish() }
    }
    // Android 13 起已注册 OnBackInvokedCallback；这里只兜底 API 30-32 的实体返回键。
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Native activity back navigation")
    override fun onBackPressed() = handleBack()
    private var captureRestoreEpoch=0
    private var captureRestoreResumed=false
    private fun restoreEnabledCapture(epoch:Int) {
        ledger.captureHealth.suspendForMissingPermission()
        if(captureRestoreResumed && epoch==captureRestoreEpoch && ledger.captureHealth.runtimeRequested())CaptureRuntime.refreshHealth()
        if(!captureRestoreResumed || epoch!=captureRestoreEpoch || !ledger.captureHealth.runtimeRequested() || CaptureRuntime.running)return
        if(ledger.captureHealth.runtimeRequested()) {
            runCatching { CaptureRuntime.refreshHealth() }
                .onFailure { ledger.channels.status("识别服务尚未启动，请检查后台设置后重试") }
        }
    }
    override fun onResume() {
        super.onResume()
        if (!ledger.ledgerReady) return
        popupActive = true
        // Restore a previously enabled listener after an update/process stop. No new consent.
        captureRestoreResumed=true;restoreEnabledCapture(++captureRestoreEpoch)
        val pendingScreenshotEnable = ledger.channels.screenshotWatchPendingEnable()
        if (pendingScreenshotEnable) {
            ledger.channels.setScreenshotWatchPendingEnable(false)
        }
        if (pendingScreenshotEnable && ledger.channels.mediaImagesPermitted()) {
            ledger.channels.setScreenshotWatchEnabled(true)
            val ready = runCatching { net.ankio.ledger.capture.ScreenshotCaptureScheduler.sync(this, resetBaseline = true) }
                .getOrDefault(false)
            ledger.changed()
            if (ready) message("截屏自动记账已就绪：支付后三指截屏即可自动识图入账")
            else message("截屏触发器暂未注册成功，请稍后点状态重试")
        } else {
            runCatching { net.ankio.ledger.capture.ScreenshotCaptureScheduler.sync(this) }
        }
        runCatching { net.ankio.ledger.capture.PaymentNotificationListenerService.requestRebindIfPermitted(this) }
        if(ledger.executionLog.active())ledger.executionLog.event("system","permissions","activity_resumed",net.ankio.ledger.data.RecognitionDiagnostics.permissions(ledger))
        pendingChannel?.let { channel ->
            pendingChannel = null
            if (channel == ChannelSettings.Channel.OCR) showBackgroundSetup(true)
            else if (ledger.channels.permitted(channel)) enableChannel(channel)
            else { ledger.channels.set(channel, false); ledger.changed(); message("尚未获得授权，功能未开启") }
        }
        if (::webView.isInitialized) { webView.onResume(); refresh();permissionSetup.resume();resumeCaptureRepair() }
        if (imageTaskId != null) renderImportState(ledger.importer.state.value)
        forkUpdate.resume()
        if (ledger.privacyLock.enabled() && lockOverlay == null && backgroundedAt > 0L && System.currentTimeMillis() - backgroundedAt >= 15_000L) {
            showPrivacyLock()
        }
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent);setIntent(intent)
        if (!ledger.ledgerReady) return
        if(intent.action==net.ankio.ledger.capture.CaptureHealth.REPAIR) { pendingCaptureRepair=true;resumeCaptureRepair() }
        if(intent.action==OPEN_RECORD) { pendingRecordId=intent.getLongExtra("recordId",0).takeIf { it>0 };openPendingRecord() }
        if(intent.action==OPEN_MANUAL) { pendingOpenManual=true;openPendingManual() }
        if(intent.action==OPEN_IMAGE_PICKER) { pendingOpenImagePicker=true;openPendingImagePicker() }
        consumeSharedImage(intent)
    }

    /** 分享来源的一次性状态：识别完成并确认入账后要回到分享前的应用。 */
    private var shareFlow=false
    private var shareTaskId:Long?=null
    // 记 uid 而不是自增 id：记录删除后 id 可能被新记录复用，uid 不会
    private var shareRecordUid:String?=null
    private var shareReturn: Job? = null

    /** 结束本次分享流程：不自动返回原应用，并清掉一次性状态。 */
    private fun endShareFlow() { shareFlow=false;shareTaskId=null;shareRecordUid=null }

    /** 读取系统分享进来的第一张图片并立即开始识别。
     *  分享 URI 的读权限只在本任务内有效，必须在拿到后立刻读取，不能延后或持久化。 */
    private fun consumeSharedImage(intent:Intent?) {
        if(intent==null)return
        val uris=shareUris(intent)
        if(uris.isEmpty() && intent.action!=Intent.ACTION_SEND && intent.action!=Intent.ACTION_SEND_MULTIPLE)return
        // 消费后清除，避免旋转或重复进入时二次导入（ClipData 也要清，否则会被兜底逻辑再读一次）
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.clipData=null
        intent.action=null
        val uri=uris.firstOrNull() ?: run { message("没有收到图片，请重新分享");return }
        if(ledger.importer.state.value==ImageImportState.Working) { message("正在识别，请稍候");return }
        // 上一轮分享可能还停在待确认，新一轮分享要覆盖掉旧的一次性状态
        shareReturn?.cancel()
        clearImageTask()
        endShareFlow()
        // 先置位再启动：识别可能很快结束，状态回调要能看到本次是分享流程
        shareFlow=true
        val taskId=ledger.importer.start(uri, origin = "share")
        // 忙时 start 返回 null，本次分享被丢弃，不能留下「完成后返回原应用」的状态
        if(taskId==null) { shareFlow=false;message("正在识别，请稍候");return }
        shareTaskId=taskId
        // 分享后 WebView 可能还没加载完，先用提示告诉用户这次是否走了 AI。
        message(when {
            ledger.visionSettings.allows("share") -> "AI 识别中…"
            ledger.visionSettings.apiKeyBroken() -> "AI Key 已失效，本次用本地识别"
            else -> "正在识别账单…"
        })
        if(uris.size>1) message("已识别第一张，其余 ${uris.size-1} 张本次未处理")
    }

    /** 用户确认保存了分享识别的账单：短暂提示后回到分享前的应用。 */
    internal fun shareRecordConfirmed(id:Long,taskId:Long) {
        // 只对本次分享生成的那一笔生效；用户改存别的账单时不该把他踢回原应用
        val uid=ledger.store.get(id)?.uid
        if(!shareFlow || taskId!=shareTaskId || uid==null || uid!=shareRecordUid)return
        endShareFlow()
        shareReturn = uiScope.launch {
            val returning = coroutineContext[Job]
            delay(900)
            if (isFinishing || isDestroyed || !ready) return@launch
            // 提示期间若用户又进入了编辑或其他页面，保留当前操作。
            webView.evaluateJavascript("""(() => {
                const state = window.LedgerUI?.getState();
                return state?.page === 'ledger' && !state.recordPanel && !state.manualPanel && !document.querySelector('dialog[open]');
            })()""", { idle ->
                if (idle == "true" && shareReturn === returning && !shareFlow && !isFinishing && !isDestroyed) finish()
            })
        }
    }
    private fun openPendingRecord() {
        if(!ready)return
        val id=pendingRecordId?:return
        pendingRecordId=null
        // A one-shot result link must not reopen after a rotation or process recreation.
        intent.removeExtra("recordId")
        refresh();dispatch("openRecord",id.toString())
    }
    private fun openPendingManual() {
        if(!ready || !pendingOpenManual) return
        pendingOpenManual = false
        dispatch("navigate", JSONObject.quote("manual"))
    }
    private fun openPendingImagePicker() {
        if(!ready || !pendingOpenImagePicker) return
        pendingOpenImagePicker = false
        importImage()
    }
    internal fun openNotificationAccessSettings() {
        val component = android.content.ComponentName(this, net.ankio.ledger.capture.PaymentNotificationListenerService::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        try {
            startActivity(detail)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (_: Exception) {
                message("无法打开通知使用权设置，请在系统设置中搜索「通知使用权」开启拾账")
            }
        }
    }
    internal fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                )
            )
        } catch (_: Exception) {
            message("无法打开应用信息，请在系统设置 → 应用管理 → 拾账中调整权限")
        }
    }
    internal fun rebindNotificationAuto() {
        if (!ledger.channels.notificationListenerPermitted()) {
            openNotificationAccessSettings()
            return
        }
        if (net.ankio.ledger.capture.PaymentNotificationListenerService.current != null) {
            message("通知自动记账已连接")
            refresh()
            return
        }
        val requested = net.ankio.ledger.capture.PaymentNotificationListenerService.requestRebindIfPermitted(this)
        if (requested) message("已请求系统重新连接通知服务，请稍候")
        else message("暂时无法重连通知服务，请在系统通知使用权中关闭再开启一次")
        refresh()
    }
    private fun showFullPhotoPermissionDialog() {
        var navigatingToSettings = false
        val sheet = MintDialog(this, "需要「全部允许」照片权限", "截屏自动记账")
        sheet.content.addView(
            sheet.text(
                "Android 14+ 若仅授予部分照片权限或之前拒绝了弹窗，系统无法把新生成的截屏通知给拾账。\n\n" +
                    "请前往应用信息 → 权限管理 → 照片和视频，选择「全部允许」后返回拾账。",
                14,
                MintDialog.MUTED,
            )
        )
        sheet.action("前往应用信息", true) {
            navigatingToSettings = true
            ledger.channels.setScreenshotWatchPendingEnable(true)
            sheet.dismiss()
            openAppDetailsSettings()
        }
        sheet.action("取消") { sheet.dismiss() }
        sheet.dialog.setOnDismissListener {
            if (!navigatingToSettings && !ledger.channels.mediaImagesPermitted()) {
                ledger.channels.setScreenshotWatchPendingEnable(false)
                if (ledger.channels.screenshotWatchEnabled()) {
                    ledger.channels.setScreenshotWatchEnabled(false)
                    net.ankio.ledger.capture.ScreenshotCaptureScheduler.cancel(this)
                    net.ankio.ledger.capture.ScreenshotContentObserver.unregister(this)
                    ledger.changed()
                }
            }
        }
        sheet.show()
    }
    internal fun requestMediaImagesPermission() {
        val primaryPermission = if (Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ledger.channels.mediaImagesPermitted()) {
            ledger.channels.setScreenshotWatchPendingEnable(false)
            val ready = net.ankio.ledger.capture.ScreenshotCaptureScheduler.sync(this, resetBaseline = true)
            if (!ready) message("截屏触发器暂未注册成功，请稍后点状态重试")
            refresh()
            return
        }
        if (ledger.channels.mediaImagesPartialOnly() ||
            (ledger.channels.mediaImagesPrompted() && !shouldShowRequestPermissionRationale(primaryPermission))
        ) {
            showFullPhotoPermissionDialog()
            return
        }
        ledger.channels.markMediaImagesPrompted()
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            )
            else -> arrayOf(primaryPermission)
        }
        requestPermissions(permissions, MEDIA_IMAGES_REQUEST)
    }
    internal fun openAssistantSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        )
        for (intent in intents) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        message("请在系统设置中搜索「默认数字助理应用」，选择「拾账」")
    }
    internal fun disableLegacyAccessibility() {
        ledger.channels.disableLegacyAccessibilityChannels()
        CaptureRuntime.refreshHealth()
        ledger.changed()
        refresh()
        message("已停用旧版无障碍与常驻摇一摇，已释放后台保活资源")
    }
    internal fun requestAddQuickCaptureTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = getSystemService(android.app.StatusBarManager::class.java)
            if (manager != null) {
                val component = android.content.ComponentName(this, net.ankio.ledger.capture.QuickCaptureTileService::class.java)
                val icon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_shizhang_notification)
                runCatching {
                    manager.requestAddTileService(component, "拾账识图", icon, mainExecutor) { result ->
                        when (result) {
                            android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                message("已添加「拾账识图」磁贴到控制中心")
                            android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                message("控制中心已有「拾账识图」磁贴，下拉即可使用")
                            else ->
                                message("可下拉控制中心 → 编辑磁贴，手动添加「拾账识图」")
                        }
                    }
                    return
                }
            }
        }
        message("请下拉控制中心 → 编辑快捷开关，添加「拾账识图」")
    }
    internal fun applyPrivacyWindowFlags() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val hideRecents = ledger.privacyLock.hideInRecents()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                setRecentsScreenshotEnabled(!hideRecents)
            }
            // 仅在锁定遮罩显示时启用 FLAG_SECURE，避免前台已解锁状态下拦截用户正常截屏。
            if (lockOverlay != null) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
    private fun showPrivacyLock() {
        if (lockOverlay != null || !::pageHost.isInitialized) return
        val lock = ledger.privacyLock
        val dp = resources.displayMetrics.density
        val overlay = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(Color.rgb(251, 247, 240))
            setPadding((28 * dp).toInt(), (36 * dp).toInt(), (28 * dp).toInt(), (36 * dp).toInt())
            isClickable = true
            isFocusable = true
        }
        val title = android.widget.TextView(this).apply {
            text = "拾账已锁定"
            textSize = 22f
            setTextColor(Color.rgb(60, 48, 40))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
        }
        val subtitle = android.widget.TextView(this).apply {
            text = "验证身份后查看账本与资产"
            textSize = 13.5f
            setTextColor(Color.rgb(112, 91, 77))
            gravity = android.view.Gravity.CENTER
            setPadding(0, (6 * dp).toInt(), 0, (22 * dp).toInt())
        }
        val pinInput = android.widget.EditText(this).apply {
            hint = "输入 4~6 位数字 PIN 码"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            gravity = android.view.Gravity.CENTER
            setTextColor(Color.rgb(60, 48, 40))
            setHintTextColor(Color.rgb(140, 120, 105))
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            visibility = if (lock.hasPin()) View.VISIBLE else View.GONE
        }
        val status = android.widget.TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.rgb(161, 50, 36))
            gravity = android.view.Gravity.CENTER
            setPadding(0, (8 * dp).toInt(), 0, (12 * dp).toInt())
        }
        val unlock: () -> Unit = {
            runOnUiThread {
                lockOverlay?.let { pageHost.removeView(it) }
                lockOverlay = null
                lockUnlockedAt = System.currentTimeMillis()
                backgroundedAt = 0L
            }
        }
        val pinBtn = android.widget.Button(this).apply {
            text = "使用 PIN 码解锁"
            visibility = if (lock.hasPin()) View.VISIBLE else View.GONE
            setOnClickListener {
                if (lock.verifyPin(pinInput.text?.toString().orEmpty())) unlock()
                else { status.text = "PIN 码不正确，请重试"; pinInput.setText("") }
            }
        }
        val bioBtn = android.widget.Button(this).apply {
            text = "生物识别 / 系统凭据解锁"
            visibility = if (lock.useBiometric() && lock.biometricAvailable()) View.VISIBLE else View.GONE
            setOnClickListener {
                status.text = ""
                lock.promptBiometric(this@MainActivity, onSuccess = unlock, onFallbackPin = {
                    runOnUiThread {
                        if (!lock.hasPin()) status.text = "请点击上方按钮完成系统验证"
                    }
                })
            }
        }
        overlay.addView(title)
        overlay.addView(subtitle)
        overlay.addView(pinInput, android.widget.LinearLayout.LayoutParams((220 * dp).toInt(), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        overlay.addView(status)
        overlay.addView(pinBtn)
        overlay.addView(bioBtn)
        pageHost.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        lockOverlay = overlay
        if (lock.useBiometric() && lock.biometricAvailable()) {
            overlay.post { lock.promptBiometric(this, onSuccess = unlock, onFallbackPin = {}) }
        }
    }
    private fun resumeCaptureRepair() {
        if(!ready || !pendingCaptureRepair)return
        pendingCaptureRepair=false;repairCapture()
    }
    internal fun repairCapture() {
        if(!ledger.channels.captureEnabled()) {
            if(ledger.captureHealth.repairShake())permissionSetup.start(ChannelSettings.Channel.OCR)
            else dispatch("navigate",JSONObject.quote("settings"))
            return
        }
        restoreEnabledCapture(captureRestoreEpoch)
        if(ledger.channels.enabled(ChannelSettings.Channel.OCR))permissionSetup.start(ChannelSettings.Channel.OCR)
        else permissionSetup.startAutomatic()
    }
    override fun onPause() {
        popupActive = false
        forkUpdate.pause()
        captureRestoreResumed=false;++captureRestoreEpoch
        if (::webView.isInitialized) {
            webView.evaluateJavascript("JSON.stringify(window.LedgerUI&&window.LedgerUI.getState())") { value ->
                if (value != "null") savedPageState = runCatching { org.json.JSONArray("[$value]").getString(0) }.getOrNull()
            }
            webView.onPause()
        }
        super.onPause()
    }
    override fun onStop() {
        backgroundedAt = System.currentTimeMillis()
        popupPreview?.dismiss()
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        forkUpdate.saveState(outState)
        outState.putInt("nextImageRequest", nextImageRequest)
        outState.putInt("nextBackupPicker", nextBackupPicker)
        pendingImageRequest?.let { outState.putInt("pendingImageRequest", it) }
        imageTaskId?.let { outState.putLong("imageTaskId", it) }
        imageContext?.let { outState.putString("imageContext", it) }
        shareTaskId?.let { outState.putLong("shareTaskId", it) }
        shareRecordUid?.let { outState.putString("shareRecordUid", it) }
        pendingRecordId?.let { outState.putLong("pendingRecordId",it) }
        savedPageState?.let { outState.putString("pageState", it) }
        pendingChannel?.let { outState.putString("pendingChannel", it.key) }
        permissionSetup.saveState()?.let { outState.putString("permissionSetup",it.toString()) }
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        cloudMigrationGuide?.dismiss()
        migrationWizard.destroy()
        clearBackupSelection()
        clearBackupScan()
        popupPreview?.dismiss()
        if (::webView.isInitialized) {
            forkUpdate.destroy()
            csvPreviewSheet?.dismiss()
            csvPreviewSheet = null
            modelPage?.dismiss(false)
            webView.removeJavascriptInterface("LedgerNative")
            webView.destroy()
        }
        uiScope.cancel()
        super.onDestroy()
    }

    fun importImage() {
        if (pendingImageRequest != null || !ready) return
        if (ledger.importer.state.value == ImageImportState.Working) { message("正在识别，请稍候"); return }
        shareReturn?.cancel()
        clearImageTask()
        val request = nextImageRequest
        nextImageRequest = if (request == IMAGE_REQUEST || request >= 0x7fff) 0x4000 else request + 1
        pendingImageRequest = request
        webView.evaluateJavascript(imageContextScript) { encoded ->
            if (isDestroyed || pendingImageRequest != request) return@evaluateJavascript
            imageContext = runCatching { org.json.JSONArray("[$encoded]").getString(0) }.getOrNull()
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }, request)
            } catch (_: Exception) {
                pendingImageRequest = null
                imageContext = null
                message("打开选图失败，请重试")
            }
        }
    }

    private fun imageEvent(taskId: Long) = JSONObject().put("origin", "image").put("taskId", taskId)

    private fun sendImageStatus(taskId: Long, working: Boolean) {
        dispatch("importStatus", imageEvent(taskId).put("working", working).toString())
    }

    private fun clearImageTask() {
        val taskId = imageTaskId ?: return
        if (imageContext == "manual") sendImageStatus(taskId, false)
        imageTaskId = null
        imageContext = null
    }

    internal fun openManualImage(taskId: Long, recordId: Long, result: IngestResult) {
        val event = imageEvent(taskId).put("recordId", recordId)
            .put("duplicate", result == IngestResult.DuplicateSkipped)
        dispatch("openRecord", event.toString())
    }

    private fun finishImage(state: ImageImportState, taskId: Long, result: IngestResult?, failure: String?) {
        if (!captureRestoreResumed || taskId != imageTaskId || !ledger.importer.consume(state)) return
        imageTaskId = null
        val context = imageContext
        imageContext = null
        val record = when (result) {
            is IngestResult.Saved -> ledger.store.get(result.record.id)?.takeIf { it.uid == result.record.uid }
            IngestResult.DuplicateSkipped -> ledger.tasks.recordId(taskId)?.let(ledger.store::get)
            else -> null
        }
        if (record == null || result == null) {
            val error = failure ?: when (result) {
                is IngestResult.Skipped -> result.message
                IngestResult.Ignored -> "没有识别到账单文字，可换图或手动记账"
                else -> "未找到对应账单，请查看账本"
            }
            if (context == "manual") dispatch("importError", imageEvent(taskId).put("error", error).toString())
            else message(error)
            return
        }
        refresh()
        if (context == "manual") return openManualImage(taskId, record.id, result)
        val event = imageEvent(taskId).put("recordId", record.id)
            .put("duplicate", result == IngestResult.DuplicateSkipped)
        webView.evaluateJavascript("""if ($imageContextScript === ${JSONObject.quote(context)}) {
            window.LedgerUI.event('openRecord', $event)
        } else { window.LedgerUI.event('message','识别完成，请从账本查看') }""", null)
    }
    fun exportBackup() { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        type="application/zip"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_TITLE,"拾账完整备份-${java.time.LocalDate.now()}.zip")
    }, EXPORT_REQUEST) }
    private fun prepareRecords(mode:String,from:String,through:String):PreparedCsvExport {
        val records=if(mode=="all")ledger.store.all() else {
            val range=LedgerCsvDateRange.parse(from,through)
            val (start,end)=range.epochMillis(java.time.ZoneId.systemDefault())
            ledger.store.posted(start,end)
        }
        val posted=LedgerCsvExport.validate(records)
        check(posted.isNotEmpty()) { "所选范围内没有匹配账单" }
        return PreparedCsvExport(mode,from,through,posted)
    }
    fun prepareCsvExport(mode:String,from:String,through:String) {
        if(mode !in setOf("all","range"))return
        if(mode=="range") {
            runCatching { LedgerCsvDateRange.parse(from,through) }.onFailure {
                dispatch("csvExportError",JSONObject().put("message",it.message?:"请选择有效日期")
                    .put("mode",mode).put("from",from).put("through",through).toString());return
            }
        }
        val request=java.util.UUID.randomUUID().toString()
        uiScope.launch {
            try {
                val prepared=withContext(Dispatchers.IO) { prepareRecords(mode,from,through) }
                preparedCsvExports.clear()
                preparedCsvExports[request]=prepared
                dispatch("csvExportPreview",JSONObject().put("ok",true).put("mode",mode)
                    .put("from",from).put("through",through).put("count",prepared.records.size).put("token",request).toString())
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(error:Exception) {
                dispatch("csvExportError",JSONObject().put("message",error.message?:"账单导出失败")
                    .put("mode",mode).put("from",from).put("through",through).toString())
            } finally { dispatch("fileOperation","null") }
        }
    }
    internal fun exportPreparedCsvForTest(preview:JSONObject,records:List<LedgerRecord>) {
        val token=preview.getString("token")
        preparedCsvExports[token]=PreparedCsvExport(preview.getString("mode"),preview.optString("from"),preview.optString("through"),LedgerCsvExport.validate(records))
        exportPreparedCsv(token)
    }
    fun exportPreparedCsv(token:String) {
        val prepared=preparedCsvExports.remove(token) ?: run { message("导出内容已失效，请重新确认");return }
        csvExportContext=prepared
        val scope=if(prepared.mode=="all")"全部" else "${prepared.from}至${prepared.through}"
        startCsvDocument("拾账账单-$scope.csv",CSV_PREPARED_REQUEST)
    }
    /** 测试用：跳过系统文件选择器，由测试直接注入 onActivityResult（monitor 无法拦截系统应用的选择器）。 */
    internal var skipDocumentPickerForTest=false
    private fun startCsvDocument(title:String,requestCode:Int) {
        if(skipDocumentPickerForTest)return
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type="text/csv";addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_TITLE,title)
        },requestCode)
    }
    fun exportBills(format:String) {
        val qianji=LedgerCsvExport.Format.fromKey(format)==LedgerCsvExport.Format.QIANJI
        startCsvDocument("拾账-${if(qianji)"钱迹模板" else "全部账单"}-${java.time.LocalDate.now()}.csv",
            if(qianji)CSV_QIANJI_REQUEST else CSV_GENERAL_REQUEST)
    }
    fun importBills() { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        type="*/*";putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("text/csv","text/comma-separated-values","application/csv","application/octet-stream",KapiXlsxImport.MIME))
        addCategory(Intent.CATEGORY_OPENABLE)
    }, CSV_IMPORT_REQUEST) }

    private fun previewBills(document:LedgerCsvImport.Document,preview:LedgerCsvImport.Preview) {
        if(isDestroyed || isFinishing)return
        csvPreviewSheet?.dismiss()
        val sheet=MintDialog(this,"导入账单预览",preview.format)
        csvPreviewSheet=sheet
        sheet.dialog.setOnDismissListener { if(csvPreviewSheet===sheet)csvPreviewSheet=null }
        sheet.content.addView(sheet.text("共 ${preview.total} 笔 · 可导入 ${preview.ready} 笔",20,MintDialog.INK,true))
        sheet.content.addView(sheet.text("重复 ${preview.duplicates} 笔 · 无效 ${preview.errors.size} 笔",14,MintDialog.MUTED).apply { setPadding(0,sheet.dp(8),0,sheet.dp(8)) })
        if(preview.skippedTransfers>0)sheet.content.addView(sheet.text("内部转账与余额调整 ${preview.skippedTransfers} 笔将跳过",14,MintDialog.MUTED))
        for(record in preview.samples)sheet.content.addView(sheet.text("${java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.ROOT).format(java.util.Date(record.bill.occurredAt))}  ${record.bill.merchant.take(20)}  ${if(record.bill.direction==net.ankio.ledger.core.Direction.INCOME)"收入" else "支出"} ¥${net.ankio.ledger.core.Money.display(record.bill.amountCents!!)}",13,MintDialog.INK))
        if(preview.errors.isNotEmpty()) {
            sheet.label("以下无效行将跳过")
            preview.errors.take(4).forEach { sheet.content.addView(sheet.text("第 ${it.row} 行：${it.message}",13,MintDialog.MUTED)) }
            if(preview.errors.size>4)sheet.content.addView(sheet.text("另有 ${preview.errors.size-4} 行无效",13,MintDialog.MUTED))
        }
        val hint=if(preview.format==KapiXlsxImport.FORMAT)
            "仅导入收支。原账户、账本和标签保留在备注中，账户余额不会变化。重复账单跳过，已有账单不覆盖。"
        else "按表头自动匹配字段；重复账单跳过，已有账单不覆盖。账户和图片不从 CSV 导入，识别开关保持当前设置。钱迹模板需为最终人民币金额；零金额退款请用拾账通用 CSV。"
        sheet.content.addView(sheet.text(hint,12,MintDialog.MUTED).apply { setPadding(0,sheet.dp(16),0,0) })
        if(preview.ready>0)sheet.action("确认导入 ${preview.ready} 笔",true) {
            sheet.dismiss()
            uiScope.launch {
                dispatch("fileOperation",JSONObject.quote("正在导入账单"))
                try {
                    val result=withContext(Dispatchers.IO) { ensureActive();LedgerCsvImport.apply(ledger.store,document) }
                    ledger.changed();message("已导入 ${result.imported} 笔，跳过 ${result.duplicates+result.invalid} 笔")
                } catch(cancelled:CancellationException) { throw cancelled }
                catch(_:Exception) { message("导入失败，账单未修改") }
                finally { dispatch("fileOperation","null") }
            }
        }
        sheet.action(if(preview.ready>0)"取消" else "关闭") { sheet.dismiss() }
        sheet.show()
    }
    private fun exportDiagnostics() { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        type="application/json";addCategory(Intent.CATEGORY_OPENABLE)
        putExtra(Intent.EXTRA_TITLE,net.ankio.ledger.data.DiagnosticExportMeta.fileName(BuildConfig.VERSION_NAME))
    }, DIAGNOSTICS_REQUEST) }
    private fun shareDiagnostics() {
        uiScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    net.ankio.ledger.data.RecognitionDiagnostics.writeShareFile(ledger)
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@MainActivity,
                    "$packageName.updates",
                    file
                )
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, file.name)
                    clipData = android.content.ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, "分享拾账诊断包"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message("分享诊断包失败，可改用「保存到本机」")
            }
        }
    }
    private fun showDiagnosticsPreview() {
        uiScope.launch {
            val encoded = try {
                withContext(Dispatchers.IO) { net.ankio.ledger.data.RecognitionDiagnostics.encodeReport(ledger) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message("生成诊断预览失败")
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            val sheet = MintDialog(this@MainActivity, "诊断包内容预览", "导出前可核对，绝不含账单、截图和密钥")
            sheet.content.addView(
                sheet.text(
                    net.ankio.ledger.data.DiagnosticExportMeta.buildPrivacyChecklist(
                        sizeBytes = encoded.sizeBytes,
                        ringCount = encoded.ringEventCount,
                        debugCount = encoded.debugEventCount,
                        attemptCount = encoded.attemptCount,
                        hasCrash = encoded.hasCrash,
                        redactedFields = encoded.redactedFields,
                    ),
                    13,
                    MintDialog.INK
                ).apply {
                    background = sheet.shape(MintDialog.PALE, 12)
                    setPadding(sheet.dp(12), sheet.dp(10), sheet.dp(12), sheet.dp(10))
                }
            )
            sheet.label("脱敏 JSON 预览")
            val snippet = if (encoded.json.length > 6_000) {
                encoded.json.take(6_000) + "\n…（完整内容约 ${net.ankio.ledger.data.DiagnosticExportMeta.formatByteSize(encoded.sizeBytes)}，将在分享或保存时导出）"
            } else {
                encoded.json
            }
            sheet.content.addView(sheet.text(snippet, 11, MintDialog.MUTED).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(sheet.dp(4), sheet.dp(4), sheet.dp(4), sheet.dp(8))
            })
            sheet.action("分享诊断包", true) { sheet.dismiss(); shareDiagnostics() }
            sheet.action("保存到本机") { sheet.dismiss(); exportDiagnostics() }
            sheet.action("返回诊断页") { sheet.dismiss(); showDiagnostics() }
            sheet.show()
        }
    }
    fun restoreBackup() = restoreBackup(null)

    internal fun restoreBackup(requestId: String?) = pickBackup(BackupPickerKind.RESTORE, requestId)
    internal fun pickWizardBackup() = pickBackup(BackupPickerKind.WIZARD, null)
    internal fun pickWizardBackupDirectory() = pickBackup(BackupPickerKind.TREE, null)

    private fun pickBackup(kind: BackupPickerKind, requestId: String?) {
        if (migrationWizard.isCommitting || legacyMergeToken != null) {
            if (requestId != null) dispatch("backupRestorePreview", backupPreviewPayload(requestId, "ERROR",
                error = MigrationErrorCode.E_LOCKED).toString())
            return
        }
        val token = beginBackupSelection(requestId, kind != BackupPickerKind.RESTORE)
        if (kind != BackupPickerKind.RESTORE) clearBackupScan()
        val code = nextBackupPicker
        nextBackupPicker = if (code == RESTORE_REQUEST || code == 0x3fff) 0x2000 else code + 1
        backupPicker = BackupPicker(code, token, kind)
        try {
            val intent = Intent(if (kind == BackupPickerKind.TREE) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (kind != BackupPickerKind.TREE) intent.setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
            startActivityForResult(intent, code)
        } catch (_: Exception) {
            finishBackupSelection(token, "ERROR")
            if (kind != BackupPickerKind.RESTORE) migrationWizard.guide("无法打开系统选择器，请重试。")
        }
    }

    internal fun openBackupMigration(requestId: String) {
        val opened = openMigrationWizard()
        if (opened) clearBackupSelection()
        dispatch("backupMigrationOpened", JSONObject().put("requestId", requestId).put("ok", opened).toString())
    }

    internal fun discoverBackupMigration(requestId: String) = scanBackups(requestId)
    internal fun discoverWizardBackups() = scanBackups(null)

    private fun scanBackups(requestId: String?) {
        if (requestId == null && legacyMergeToken != null) return
        clearBackupScan()
        if (requestId == null) {
            clearBackupSelection()
            migrationWizard.checking("查找本机备份")
        }
        val token = backupScan.begin(requestId)
        wizardScan = requestId == null
        val signal = CancellationSignal().also { backupScanSignal = it }
        val tree = wizardTree
        backupScanJob = uiScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { backupDiscovery.scan(tree, signal) }
                if (!backupScan.isCurrent(token)) return@launch
                val candidates = state.rows.associateBy { UUID.randomUUID().toString() }
                val round = BackupScanRound(token, tree, state.oldAppVisible,
                    BackupCandidateRound(candidates, state.unavailableSources, BackupCandidate::source))
                shownCandidates = round
                if (requestId == null) {
                    showWizardCandidates(round)
                } else {
                    val rows = candidates.map { (id, file) ->
                        BackupDisplayRow(id, file.displayName, file.size, file.modifiedAt, file.source)
                    }
                    dispatch("backupDiscovery", backupDiscoveryPayload(requestId, "OK", state.oldAppVisible,
                        rows, state.unavailableSources).toString())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!backupScan.isCurrent(token)) return@launch
                val status = if (error is OperationCanceledException) "CANCELLED" else "ERROR"
                if (requestId == null) migrationWizard.guide("无法查找备份，请手动选择或重新授权。")
                else dispatch("backupDiscovery", backupDiscoveryPayload(requestId, status).toString())
            }
        }
    }

    private fun showWizardCandidates(round: BackupScanRound, notice: String? = null) {
        val rows = round.candidates.rows.entries.toList()
        migrationWizard.showCandidates(DiscoveryState(round.oldAppVisible, rows.map { it.value },
            round.candidates.unavailableSources.toSet()), notice = notice, select = { index ->
            selectBackupCandidate(null, round, rows[index].key)
        })
    }

    internal fun selectBackupMigrationCandidate(requestId: String, discoveryRequestId: String, candidateId: String) {
        val round = shownCandidates?.takeIf { it.token.id == discoveryRequestId }
        if (round == null) {
            dispatch("backupRestorePreview", backupPreviewPayload(requestId, "REVOKED",
                error = MigrationErrorCode.E_REVOKED).toString())
            return
        }
        selectBackupCandidate(requestId, round, candidateId)
    }

    private fun selectBackupCandidate(requestId: String?, round: BackupScanRound, candidateId: String) {
        if (legacyMergeToken != null) {
            if (requestId != null) dispatch("backupRestorePreview", backupPreviewPayload(requestId, "ERROR",
                error = MigrationErrorCode.E_LOCKED).toString())
            return
        }
        if (shownCandidates !== round || !backupScan.isCurrent(round.token)) return
        val row = round.candidates.rows[candidateId]
        if (row == null) {
            if (requestId != null) dispatch("backupRestorePreview", backupPreviewPayload(requestId, "REVOKED",
                error = MigrationErrorCode.E_REVOKED).toString())
            return
        }
        val token = beginBackupSelection(requestId, requestId == null)
        selectionCandidate = round to candidateId
        inspectBackup(token, row.uri, forRestore = false, inWizard = requestId == null)
    }

    private fun invalidateBackupCandidate(): MigrationErrorCode {
        val (round, id) = selectionCandidate ?: return MigrationErrorCode.E_REVOKED
        if (shownCandidates !== round || !backupScan.isCurrent(round.token)) return MigrationErrorCode.E_REVOKED
        val row = round.candidates.rows[id] ?: return MigrationErrorCode.E_REVOKED
        val treeRevoked = row.source == DiscoverySource.SAF_TREE && round.tree?.let { tree ->
            val authority = tree.authority ?: return@let false
            val grant = DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(tree))
            checkUriPermission(grant, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
                PackageManager.PERMISSION_GRANTED
        } == true
        round.candidates.invalidate(id, treeRevoked)
        if (treeRevoked && wizardTree == round.tree) wizardTree = null
        return if (treeRevoked) MigrationErrorCode.E_TREE_REVOKED else MigrationErrorCode.E_REVOKED
    }

    internal fun cancelBackupRequest(requestId: String) {
        if (legacyMergeToken?.id != requestId && backupSelection.cancel(requestId)) clearBackupSelection()
        if (backupScan.cancel(requestId)) clearBackupScan()
    }

    internal fun leaveWizardBackupCandidates() {
        if (wizardScan) clearBackupScan()
    }

    internal fun cancelWizardBackupRequests() {
        if (wizardSelection) clearBackupSelection()
        leaveWizardBackupCandidates()
        wizardTree = null
    }

    private fun clearBackupScan() {
        if (selectionCandidate != null) clearBackupSelection()
        backupScan.clear()
        backupScanSignal?.cancel()
        backupScanSignal = null
        backupScanJob?.cancel()
        backupScanJob = null
        shownCandidates = null
        wizardScan = false
    }

    private fun clearBackupSelection() {
        backupSelection.clear()
        selectionCandidate = null
        backupPicker = null
        backupSelectionJob?.cancel()
        backupSelectionJob = null
        wizardSelection = false
    }

    private fun beginBackupSelection(id: String?, fromWizard: Boolean): BackupRequestSlot.Token {
        clearBackupSelection()
        wizardSelection = fromWizard
        return backupSelection.begin(id)
    }

    private fun backupPreviewEvent(token: BackupRequestSlot.Token, status: String, summary: JSONObject? = null,
                                   error: MigrationErrorCode? = null) {
        val id = token.id ?: return
        dispatch("backupRestorePreview", backupPreviewPayload(id, status, summary, error).toString())
    }

    private fun finishBackupSelection(token: BackupRequestSlot.Token, status: String, summary: JSONObject? = null,
                                      error: MigrationErrorCode? = null) {
        if (!backupSelection.isCurrent(token)) return
        backupPreviewEvent(token, status, summary, error)
        releaseBackupSelection()
    }

    private fun releaseBackupSelection() {
        backupSelection.clear()
        backupSelectionJob = null
        selectionCandidate = null
        wizardSelection = false
    }

    private fun inspectBackup(token: BackupRequestSlot.Token, uri: Uri, forRestore: Boolean, inWizard: Boolean) {
        if (!backupSelection.isCurrent(token)) return
        if (migrationWizard.isCommitting) {
            finishBackupSelection(token, "ERROR", error = MigrationErrorCode.E_LOCKED)
            return
        }
        if (inWizard) migrationWizard.checking("校验所选备份")
        backupPreviewEvent(token, "CHECKING")
        backupSelectionJob = uiScope.launch {
            // withContext 被取消时可能丢弃返回值，仍须由调用方回收已经发布的快照。
            val unclaimedLease = AtomicReference<InputLease>()
            try {
                val (selected, receipt, plan) = withContext(Dispatchers.IO) {
                    val job = coroutineContext.job
                    val selected = readSelectedBackupPreview({ read -> backupDiscovery.readSelected(uri, read) },
                        cacheDir, forRestore, checkCancelled = { job.ensureActive() },
                        classifySnapshot = backupDiscovery::classifySnapshot).also {
                        if (it is LeasedBackupPreview.Zip) unclaimedLease.set(it.lease)
                    }
                    job.ensureActive()
                    val source = when (selected) {
                        is LeasedBackupPreview.Zip -> selected.source
                        is LeasedBackupPreview.Json -> selected.preview.source
                    }
                    val receipt = if (selected is LeasedBackupPreview.Zip)
                        ledger.store.reviewMigrationReceipt(selected.lease, selected.source) else null
                    val shouldPlan = when (selected) {
                        is LeasedBackupPreview.Json -> selected.preview.mergeBackup == null
                        is LeasedBackupPreview.Zip -> receipt == ReceiptLookup.Absent
                    }
                    val plan = if (shouldPlan) migrationWizard.planPreview(source) else null
                    Triple(selected, receipt, plan)
                }
                if (!backupSelection.isCurrent(token) || isFinishing || isDestroyed) return@launch
                if (migrationWizard.isCommitting) {
                    finishBackupSelection(token, "ERROR", error = MigrationErrorCode.E_LOCKED)
                    return@launch
                }
                when (selected) {
                    is LeasedBackupPreview.Zip -> {
                        val checkedReceipt = checkNotNull(receipt)
                        val outcome = backupReceiptPreviewOutcome(checkedReceipt)
                        when (checkedReceipt) {
                            is ReceiptLookup.Committed -> migrationWizard.showHistorical(checkedReceipt.report)
                            is ReceiptLookup.BadReceipt -> migrationWizard.guide(
                                "${MigrationErrorCode.E_BAD_RECEIPT.backupNotice}\n${checkedReceipt.diagnosis()}")
                            ReceiptLookup.Pending, ReceiptLookup.Invalid, ReceiptLookup.Unavailable ->
                                migrationWizard.guide(checkNotNull(outcome.error).backupNotice)
                            ReceiptLookup.Absent -> {
                                migrationWizard.showPreview(selected.source, plan, lease = selected.lease)
                                unclaimedLease.set(null)
                            }
                        }
                        finishBackupSelection(token, outcome.status, error = outcome.error)
                    }
                    is LeasedBackupPreview.Json -> {
                        val preview = selected.preview
                        val merge = preview.mergeBackup?.takeIf { forRestore && it.canMergeLegacyJson() }
                        if (merge != null) mergeLegacyBackup(token, merge)
                        else {
                            migrationWizard.showPreview(preview.source, plan, preview)
                            finishBackupSelection(token, "PREVIEW", preview.summary(plan))
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!backupSelection.isCurrent(token) || isFinishing || isDestroyed) return@launch
                val revoked = error is SelectedBackupAccessFailure
                val round = selectionCandidate?.first
                val code = if (revoked) invalidateBackupCandidate() else error.backupContentErrorCode()
                val notice = when {
                    revoked || code != MigrationErrorCode.E_INVALID -> code.backupNotice
                    error is IllegalArgumentException || error is java.net.ProtocolException ->
                        error.message?.take(100) ?: "备份无法校验，请重新选择文件。"
                    else -> "备份无法校验，请选择旧版原始 ZIP 或 JSON。"
                }
                finishBackupSelection(token, if (revoked) "REVOKED" else "ERROR", error = code)
                if (inWizard) {
                    if (revoked && round != null) showWizardCandidates(round, notice)
                    else migrationWizard.guide(notice)
                }
                else if (token.id == null) message(notice)
            } finally {
                unclaimedLease.getAndSet(null)?.close()
            }
        }
    }

    private suspend fun mergeLegacyBackup(token: BackupRequestSlot.Token, backup: ValidatedBackup) {
        backupPreviewEvent(token, "CONFIRM_LEGACY_MERGE")
        if (!confirmLegacyMerge(backup.records.size)) {
            finishBackupSelection(token, "CANCELLED")
            return
        }
        if (!backupSelection.isCurrent(token) || isFinishing || isDestroyed) return
        val gate = MigrationGate.process
        val ticket = gate.ticket()
        if (migrationWizard.isCommitting || legacyMergeToken != null || ticket == null) {
            finishBackupSelection(token, "ERROR", error = MigrationErrorCode.E_LOCKED)
            return
        }
        legacyMergeToken = token
        backupPreviewEvent(token, "MERGING_LEGACY_JSON")
        try {
            val count = withContext(Dispatchers.IO) {
                val job = coroutineContext.job
                synchronized(ledger.channels) {
                    job.ensureActive()
                    if (!gate.valid(ticket)) throw MigrationPreviewFailure(MigrationErrorCode.E_LOCKED, "账本已发生迁移")
                    ledger.store.guardedWrite {
                        job.ensureActive()
                        if (!gate.valid(ticket)) throw MigrationPreviewFailure(MigrationErrorCode.E_LOCKED, "账本已发生迁移")
                        check(backup.canMergeLegacyJson())
                        LedgerArchive.PreparedBackup(backup, null, legacy = true).use { prepared ->
                            try {
                                LedgerArchive.restoreAndPause(ledger.store, prepared, ledger.channels).also { ledger.changed() }
                            } catch (error: LedgerArchive.PauseFailed) {
                                ledger.changed()
                                throw error
                            }
                        }
                    }
                }
            }
            finishBackupSelection(token, "LEGACY_MERGED")
            if (!isFinishing && !isDestroyed) message("已合并 $count 笔账单，采集已暂停，可按需开启")
        } catch (error: LedgerArchive.PauseFailed) {
            finishBackupSelection(token, "LEGACY_MERGED_PAUSE_FAILED")
            if (!isFinishing && !isDestroyed) {
                val sheet = MintDialog(this, "合并完成，请检查采集")
                sheet.content.addView(sheet.text(error.message.orEmpty()))
                sheet.action("知道了", true) { sheet.dismiss() }
                sheet.show()
            }
        } catch (error: IllegalStateException) {
            if (gate.valid(ticket)) throw error
            finishBackupSelection(token, "ERROR", error = MigrationErrorCode.E_LOCKED)
            if (token.id == null && !isFinishing && !isDestroyed) message(MigrationErrorCode.E_LOCKED.backupNotice)
        } finally {
            legacyMergeToken = null
        }
    }

    private suspend fun confirmLegacyMerge(recordCount: Int): Boolean = suspendCancellableCoroutine { result ->
        val sheet = MintDialog(this, "合并到当前账本？")
        sheet.content.addView(sheet.text("备份含 $recordCount 笔账单。将合并账单、分类、商户档案和识别截图。\n\n" +
            "相同标识的账单保留本地版本。同一交易的标识不同时可能重复入账。合并后暂停采集。"))
        var confirmed = false
        sheet.action("确认合并", true) {
            confirmed = true
            sheet.dismiss()
        }
        sheet.action("取消") { sheet.dismiss() }
        sheet.dialog.setOnDismissListener { if (result.isActive) result.resumeWith(Result.success(confirmed)) }
        result.invokeOnCancellation { runOnUiThread { sheet.dismiss() } }
        sheet.show()
    }

    @Deprecated("Native document picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        val picker = backupPicker?.takeIf { it.code == requestCode }
        if (picker != null) {
            backupPicker = null
            val uri = data?.data?.takeIf { resultCode == RESULT_OK }
            if (uri == null) finishBackupSelection(picker.token, "CANCELLED")
            else if (picker.kind == BackupPickerKind.TREE) {
                finishBackupSelection(picker.token, "OPENED")
                wizardTree = uri
                discoverWizardBackups()
            } else inspectBackup(picker.token, uri, forRestore = picker.kind == BackupPickerKind.RESTORE,
                inWizard = picker.kind == BackupPickerKind.WIZARD)
            return
        }
        if (requestCode == pendingImageRequest) {
            pendingImageRequest = null
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) {
                imageContext = null
                return
            }
            val taskId = ledger.importer.start(uri, origin = "image") ?: run {
                imageContext = null
                message("正在识别，请稍候")
                return
            }
            endShareFlow()
            imageTaskId = taskId
            if (imageContext == "manual") sendImageStatus(taskId, true)
            message("正在识别账单…")
            return
        }
        if (requestCode == ForkUpdate.INSTALL_PERMISSION_REQUEST) {
            forkUpdate.permissionReturned()
            return
        }
        val prepared=if(requestCode==CSV_PREPARED_REQUEST)csvExportContext.also { csvExportContext=null } else null
        val uri=data?.data
        if(resultCode!=RESULT_OK || uri==null) {
            if(prepared!=null)dispatch("csvExportCancelled",JSONObject().put("mode",prepared.mode)
                .put("from",prepared.from).put("through",prepared.through).toString())
            return
        }
        when(requestCode) {
            CSV_IMPORT_REQUEST -> uiScope.launch {
                dispatch("fileOperation",JSONObject.quote("正在检查账单文件"))
                try {
                    val result=withContext(Dispatchers.IO) {
                        val document=(contentResolver.openInputStream(uri) ?: error("无法读取文件")).use { LedgerCsvImport.readFile(it,cacheDir) }
                        document to LedgerCsvImport.preview(ledger.store,document)
                    }
                    previewBills(result.first,result.second)
                } catch(cancelled:CancellationException) { throw cancelled }
                catch(error:Exception) { message(error.message?.take(70) ?: "账单文件无法读取，请检查格式") }
                finally { dispatch("fileOperation","null") }
            }
            DIAGNOSTICS_REQUEST -> uiScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val json=net.ankio.ledger.data.RecognitionDiagnostics.encode(ledger)
                        (contentResolver.openOutputStream(uri,"wt")?:error("无法写入")).use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    };message("诊断包已保存，仅含设备状态与技术事件，不含账单、截图和密钥")
                } catch(cancelled:CancellationException) { throw cancelled }
                catch(_:Exception) { message("诊断导出失败，请检查文件位置") }
            }
            EXPORT_REQUEST,CSV_GENERAL_REQUEST,CSV_QIANJI_REQUEST,CSV_PREPARED_REQUEST -> uiScope.launch {
                dispatch("fileOperation",JSONObject.quote(if(requestCode==EXPORT_REQUEST)"正在生成完整备份" else "正在导出账单"))
                try {
                    val result=withContext(Dispatchers.IO) {
                        val temporary=java.io.File.createTempFile("ledger-export-",".tmp",cacheDir)
                        try {
                            val count=temporary.outputStream().use { output ->
                                when {
                                    requestCode==EXPORT_REQUEST -> { ledger.store.exportMigration(output);null }
                                    requestCode==CSV_QIANJI_REQUEST -> LedgerCsvExport.write(ledger.store.all(),LedgerCsvExport.Format.QIANJI,output)
                                    // 保存预览时确认的那批账单，避免期间的账本变动改变导出内容。
                                    requestCode==CSV_PREPARED_REQUEST -> LedgerCsvExport.write(prepared?.records?:error("导出内容已失效"),LedgerCsvExport.Format.GENERAL,output)
                                    else -> LedgerCsvExport.write(ledger.store.all(),LedgerCsvExport.Format.GENERAL,output)
                                }
                            }
                            ensureActive()
                            (contentResolver.openOutputStream(uri,"wt") ?: error("无法写入")).use { output -> temporary.inputStream().use { it.copyTo(output) } }
                            count
                        } finally { temporary.delete() }
                    }
                    message(if(result==null)"完整备份已导出" else "已导出 $result 笔账单")
                } catch(cancelled:CancellationException) { throw cancelled }
                catch(error: LedgerBackup.ProfileLimitExceeded) { message(error.message.orEmpty()) }
                catch(_:Exception) { message("导出失败，请检查账单或可用空间") }
                finally { dispatch("fileOperation", "null") }
            }
        }
    }

    fun changeChannel(key: String, enabled: Boolean) {
        val channel = ChannelSettings.Channel.entries.firstOrNull { it.key == key && it == ChannelSettings.Channel.OCR } ?: return
        if (!enabled) { pauseChannel(channel); return }
        permissionSetup.start(channel)
    }
    private fun requestChannelPermission(channel: ChannelSettings.Channel) {
        pendingChannel = channel
        try {
            when (channel) {
                ChannelSettings.Channel.PAGE, ChannelSettings.Channel.SMS, ChannelSettings.Channel.NOTIFICATION -> return
                ChannelSettings.Channel.OCR -> {
                    val component = net.ankio.ledger.capture.captureServiceComponent(this)
                    val detail = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                        .putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
                    try { startActivity(detail) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                }

            }
        } catch (_: Exception) { pendingChannel = null; message("无法打开授权页面，请在系统设置中授权") }
    }
    private fun enableChannel(channel: ChannelSettings.Channel) {
        if (!ledger.channels.permitted(channel)) return
        if (channel.capture && permissionSetup.backgroundNeedsReview()) {
            permissionSetup.start(channel); return
        }
        ledger.channels.set(channel, true)
        if (channel.capture) {
            try { CaptureRuntime.refreshHealth() }
            catch (_: Exception) { ledger.channels.set(channel, false); message("无法启动识别服务，请重新打开应用后开启") }
        }
        ledger.changed()
    }
    private fun pauseChannel(channel: ChannelSettings.Channel) {
        if (pendingChannel == channel) pendingChannel = null
        ledger.channels.set(channel, false)
        if (channel.capture) {
            ScreenCaptureService.current?.cancelChannel(channel) ?: ledger.captureQueue.cancelShake()
            if(ledger.channels.captureEnabled())CaptureRuntime.refreshHealth() else CaptureRuntime.stopSafely()
        }
        ledger.changed()
    }
    fun revokeChannel(key: String) {
        val channel = ChannelSettings.Channel.entries.firstOrNull { it.key == key && it == ChannelSettings.Channel.OCR } ?: return
        val name=when(channel) {
            ChannelSettings.Channel.OCR -> "截图识别授权"
            else -> return
        }
        val permitted=ledger.channels.permitted(channel)
        val direct=channel.capture && ScreenCaptureService.current!=null
        val detail=if(!permitted) "将停止此渠道的记账。已有本地账单会保留。"
            else if(direct) "将关闭摇一摇和支付自动识别，并撤销共用的无障碍授权。已有本地账单会保留。\n\n部分银行会限制具有截图能力的无障碍服务。关闭后可重新打开银行；若仍提示，请检查系统录屏和其他应用。再次识别需由你重新开启系统授权。"
            else "将先停止此渠道，再打开系统设置，请关闭对应授权。已有本地账单会保留。"
        MintDialog.confirm(this,"关闭${name}？",detail,
            if(!permitted) "确认关闭" else if(direct) "关闭并撤销授权" else "关闭并前往撤销") {
            if(channel==ChannelSettings.Channel.OCR) {
                ledger.channels.setAutomaticEnabled(false)
                ledger.captureQueue.cancelAll()
            }
            pauseChannel(channel)
            if(!permitted) { message("已关闭$name"); return@confirm }
            if(direct) {
                ScreenCaptureService.current?.revoke()
                message("已关闭摇一摇，正在撤销无障碍授权")
            } else try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                message("请在系统页面关闭对应授权")
            } catch (_: Exception) { message("请在系统设置中关闭对应权限；拾账已停止此渠道采集") }
        }
    }
    fun showShakeStatus() {
        CaptureRuntime.refreshHealth()
        val state=ledger.shakeRuntime.snapshot()
        val running=state.optBoolean("running")&&state.optBoolean("accessibilityConnected")
        val sheet=MintDialog(this,"摇一摇运行状态")
        sheet.content.addView(sheet.text(ledger.shakeRuntime.statusMessage(),20,if(running)MintDialog.GREEN else MintDialog.INK,true))
        sheet.content.addView(sheet.text("打开单笔账单详情，摇一摇即可补录。",14,MintDialog.MUTED).apply { setPadding(0,sheet.dp(10),0,sheet.dp(16)) })
        val recent=ledger.captureHealth.snapshot()
        val successfulAt=recent.optLong("lastSuccessfulAt",0)
        val recentRecord=recent.optLong("lastSuccessfulRecordId",0).takeIf { it>0 }?.let { ledger.store.get(it) }
        if(successfulAt>0 && recentRecord?.state==RecordState.POSTED)sheet.content.addView(sheet.text(
            "最近成功识别  ·  "+java.text.SimpleDateFormat("MM-dd HH:mm",java.util.Locale.ROOT).format(java.util.Date(successfulAt)),13,MintDialog.MUTED).apply { setPadding(0,sheet.dp(10),0,0) })
        sheet.action(if(running)"检查后台运行设置" else "检查识别与运行设置",true) { sheet.dismiss();showBackgroundSetup(false) }
        if(ledger.channels.permitted(ChannelSettings.Channel.OCR))sheet.action("关闭并撤销识别授权") { sheet.dismiss();revokeChannel("ocr") }
        sheet.show()
    }
    fun configureWechatAuto() {
        val enabled=ledger.channels.wechatAutoConsented()
        val sheet=MintDialog(this,"微信支付自动识别",if(enabled)"已开启 · 与摇一摇共用无障碍授权" else "微信没发通知，也能识别前台支付结果")
        sheet.content.addView(sheet.text("开启后，在微信付款或转账成功页、已完成交易详情页停留片刻，应用会检查交易页面；可读取文字时先核对状态和单笔金额，微信转账结果页没有提供文字时改用截图识别。匹配后弹出识别进度，全部在本机识别，截图不上传。有效结果直接记账，可再编辑或删除。\n\n不读取聊天内容，不点击、不支付；输入密码、待支付或交易失败的页面不采集。截图和账本保存在本机。\n\n此功能需要同时开启摇一摇及无障碍。后台代扣如果既没有通知、也没有显示支付结果页面，仍无法实时感知；可之后打开单笔详情识别。暂未适配的结果页请摇一摇补录。",14,MintDialog.MUTED))
        sheet.action(if(enabled)"关闭微信自动识别" else "同意并开启微信自动识别",true) {
            ledger.channels.setWechatAuto(!enabled)
            ScreenCaptureService.current?.cancelRecognition()
            ledger.changed();sheet.dismiss()
            if(!enabled && !ledger.channels.captureEnabled())changeChannel("ocr",true)
            else { ScreenCaptureService.current?.checkPaymentPages();message(if(enabled)"已关闭微信自动识别" else "已开启，请停留在微信支付成功页片刻") }
        }
        sheet.action("取消") { sheet.dismiss() };sheet.show()
    }
    internal fun showBackgroundSetup(enableAfter:Boolean) { permissionSetup.openShake(enableAfter) }
    fun privacy(origin:android.graphics.RectF?=null,originRadius:Float?=null) {
        if(modelPage?.isClosing==true)modelPage?.dismiss(false)
        if(modelPage!=null)return
        val sheet=MintDialog(this,"数据与隐私","截图与账本保存在本机",closable=false)
        sheet.content.addView(sheet.text("识别在本机完成，截图不上传。\n\n只检查已授权的交易页面，不读取短信或其他应用通知，不代你操作付款。\n\n自动识别与摇一摇可分别暂停。\n\n卸载或清除数据会删除账本，请先导出备份。",14,MintDialog.INK).apply { setPadding(0,0,0,sheet.dp(14)) })
        val privacyDetails=sheet.text("账单、账户、分类、备注及新增、修改、删除操作均在本机完成和保存。应用不自动同步完整账本。卸载或清除应用数据会删除本机账本，请主动导出备份。\n\n自动记账、摇一摇和截图导入均在本机识别，无需配置，截图不上传。主动摇动手机或选择图片时取图识别；另外同意并开启支付自动识别后，只会检查你主动选择的应用中的前台付款成功页，先从可读取的节点确认付款成功和单笔金额，再核对当前页面后截图识别。出现输入框、密码或验证提示，或无法确认页面时直接跳过，不用截图来猜测是否成功。摇一摇也不能绕过这层检查。仅自动记录支出，不等待对方确认收款；收入请手动记账、导入截图或主动摇一摇记录。识别成功后直接记账，可在详情中编辑或删除。不会代你点击、收款或支付。识别开始即保存本地任务；识别中、成功、失败均可查看。识别截图会压缩后保存在应用私有目录，用于详情核对。账单与任务共享同一张图片。已关联账单的付款及退款截图随识别历史保留，按第 1 次、第 2 次顺序核对。未关联的成功任务截图默认保留30天，失败截图7天，并按${ScreenshotStore.MAX_BYTES / (1024 * 1024)}MiB容量预算清理；仍被账单历史或待识别任务引用的图片继续保留。清理截图不删除账单、识别历史和商户图标，缺失图片会明确提示。删除最后一个引用后释放图片。完整 ZIP 备份包含账单、识别历史、截图、商户图标、账户及分类，相同图片只保存一次；支持恢复旧版 JSON。账单 CSV 可导出全部月份的已入账收支，通用格式保留商户与订单号，也提供钱迹官方模板格式。失败识别任务不作为账单导出，也不进入完整备份。\n\n此版本不再读取短信和其他应用通知。没有显示前台结果页的后台代扣可能漏记，可打开交易详情后摇一摇补录。暂停自动识别与关闭摇一摇分别生效；撤销无障碍授权会同时停止两种截图功能。",14,MintDialog.MUTED).apply { visibility=View.GONE }
        sheet.content.addView(sheet.button("查看完整说明").apply {
            setOnClickListener {
                val expanded=privacyDetails.visibility!=View.VISIBLE
                privacyDetails.visibility=if(expanded)View.VISIBLE else View.GONE
                text=if(expanded)"收起完整说明" else "查看完整说明"
            }
        })
        sheet.content.addView(privacyDetails)
        var afterDismiss:(()->Unit)?=null
        sheet.fixedActions(
            sheet.button("管理截图授权").apply { setOnClickListener { afterDismiss={ revokeChannel("ocr") };sheet.dismiss() } },
            sheet.button("调试与诊断").apply { setOnClickListener { afterDismiss={ showDiagnostics() };sheet.dismiss() } }
        )
        sheet.onPageDismiss { if(!isFinishing&&!isDestroyed)afterDismiss?.invoke() }
        sheet.showEmbedded(this,origin,originRadius,"privacy-page")
    }
    internal fun showDiagnostics() {
        val snapshot=ledger.executionLog.snapshot()
        val ringSnapshot=ledger.executionLog.ringSnapshot()
        val crash=ledger.crashSummary.read()
        val active=snapshot.optBoolean("active")
        val remainingMs=ledger.executionLog.remainingMs()
        val debugEvents=snapshot.getJSONArray("events")
        val ringEvents=ringSnapshot.getJSONArray("events")
        var recentFailures=0
        for(index in 0 until ringEvents.length()) {
            val outcome=ringEvents.optJSONObject(index)?.optString("outcome","").orEmpty().lowercase(java.util.Locale.ROOT)
            if("fail" in outcome || "blocked" in outcome)recentFailures++
        }
        val service=net.ankio.ledger.capture.ScreenCaptureService.current
        val diag=service?.paymentDiagnostics()
        val probe=diag?.optJSONObject("probe")
        val permitted=ledger.channels.permitted(ChannelSettings.Channel.OCR)
        val connected=service!=null
        val running=net.ankio.ledger.capture.CaptureRuntime.running
        val selected=ledger.channels.selectedAutoPackages().joinToString(",").ifBlank { "无" }
        val healthHeadline=net.ankio.ledger.data.DiagnosticExportMeta.buildHealthHeadline(
            net.ankio.ledger.data.DiagnosticExportMeta.HealthInput(
                versionName = BuildConfig.VERSION_NAME,
                captureEnabled = ledger.channels.captureEnabled(),
                permitted = permitted,
                connected = connected,
                running = running,
                hasCrash = crash != null,
                crashClass = crash?.optString("exceptionClass"),
                ringEventCount = ringEvents.length(),
                recentFailureCount = recentFailures,
                debugActive = active,
                debugRemainingMs = remainingMs,
                debugEventCount = debugEvents.length(),
            )
        )
        val summaryText=buildString {
            appendLine("版本：${BuildConfig.VERSION_NAME} | 授权：$permitted | 连接：$connected | 运行：$running")
            appendLine("已选应用：$selected | 缓存：${diag?.optString("cacheMode","未连接") ?: "未连接"}")
            appendLine("事件：总 ${diag?.optLong("receivedEvents",0L) ?: 0L} / 支付 ${diag?.optLong("selectedEvents",0L) ?: 0L} / 窗口 ${diag?.optLong("windowEvents",0L) ?: 0L}")
            appendLine("最近包名：${diag?.optString("lastEventPackage","").orEmpty().ifBlank { "无" }}")
            appendLine("最近Activity：${diag?.optString("lastActivity","").orEmpty().ifBlank { "无" }}")
            appendLine("探测阶段：${probe?.optString("stage","").orEmpty().ifBlank { "无" }} | 结果：${diag?.optString("outcome","").orEmpty().ifBlank { "无" }}")
            appendLine("规则原因：${diag?.optString("detectorReason","").orEmpty().ifBlank { "无" }}")
            appendLine("节点数：${probe?.optInt("nodes",0) ?: 0} | 文本数：${probe?.optInt("textCount",0) ?: 0} | 限制：${probe?.optString("limit","无").orEmpty().ifBlank { "无" }}")
            append("常驻记录：${ringEvents.length()} 条 | 调试事件：${debugEvents.length()} 条 | 近期崩溃：${if (crash != null) "有（${crash.optString("exceptionClass","").substringAfterLast('.')}）" else "无"}")
        }
        val subtitle=if(active)"限时深度调试进行中 · 剩余 ${net.ankio.ledger.data.DiagnosticExportMeta.formatRemaining(remainingMs)}"
            else "常驻轻记录已开启 · 偶发失败无需重新复现"
        val sheet=MintDialog(this,"调试与诊断",subtitle)
        sheet.content.addView(sheet.text(healthHeadline,14,MintDialog.INK,true).apply {
            background=sheet.shape(MintDialog.PALE,12)
            setPadding(sheet.dp(12),sheet.dp(10),sheet.dp(12),sheet.dp(10))
        })
        sheet.action("分享诊断包",true) { sheet.dismiss();shareDiagnostics() }
        sheet.action("保存到本机") { sheet.dismiss();exportDiagnostics() }
        sheet.action("查看包含的内容") { sheet.dismiss();showDiagnosticsPreview() }
        sheet.label("实时监听状态摘要")
        sheet.content.addView(sheet.text(summaryText,12,MintDialog.INK).apply {
            setTextIsSelectable(true)
            setPadding(0,sheet.dp(2),0,sheet.dp(6))
        })
        sheet.action("复制诊断摘要") {
            val clipboard=getSystemService(android.content.ClipboardManager::class.java)
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("拾账诊断摘要",summaryText))
            message("已复制诊断摘要")
        }
        sheet.label("深度调试（15 分钟）")
        sheet.content.addView(sheet.text(
            "应用平时会自动在本地保留最近 24 小时内最多 ${net.ankio.ledger.data.ExecutionLog.MAX_RING_EVENTS} 条关键状态与失败记录，以及最近一次脱敏崩溃摘要；仅当常规诊断包不足以定位支付页触发问题时，再开启 15 分钟深度调试。\n\n仅保存技术状态，绝不采集账单金额、商户、截图、聊天内容或密钥，且不会自动上传。小米自启动、后台锁为手动确认项，无法由应用可靠检测。",
            13,
            MintDialog.MUTED
        ))
        sheet.label("当前已记录：常驻 ${ringEvents.length()} 条 · 深度调试 ${debugEvents.length()} 条${if (crash != null) " · 崩溃 1 条" else ""}")
        if(active)sheet.action("停止调试记录") { ledger.executionLog.stop();sheet.dismiss();showDiagnostics() }
        else sheet.action("开启 15 分钟调试") {
            ledger.executionLog.start()
            ledger.executionLog.event("system","permissions","session_start",net.ankio.ledger.data.RecognitionDiagnostics.permissions(ledger))
            sheet.dismiss();message("调试已开启，复现问题后回来点击「分享诊断包」即可")
        }
        sheet.action("清空调试日志") {
            ledger.executionLog.clear()
            ledger.crashSummary.clear()
            net.ankio.ledger.data.RecognitionDiagnostics.cleanupTempFiles(cacheDir)
            sheet.dismiss();message("调试已停止，本机日志与崩溃摘要已清空")
        }
        sheet.action("关闭") { sheet.dismiss() };sheet.show()
    }
    internal fun forkUpdateOnline(): Boolean = forkUpdate.online
    internal fun forkUpdateIsQa(): Boolean = forkUpdate.isDeviceSandbox
    internal fun forkUpdateAutoEnabled(): Boolean = forkUpdate.autoCheckEnabled

    internal fun setForkUpdateAuto(enabled: Boolean) {
        forkUpdate.autoCheckEnabled = enabled
    }

    /** 「版本与更新」由原生界面负责，Web 只转发用户操作。 */
    internal fun updateEntry() = forkUpdate.open()
    internal fun openUpdateEntry() = updateEntry()

    fun showAbout(origin:android.graphics.RectF?=null,originRadius:Float?=null) {
        if(modelPage?.isClosing==true)modelPage?.dismiss(false)
        if(modelPage!=null)return
        val sheet=MintDialog(this,"拾账","少点手动，收支有谱 · ${BuildConfig.VERSION_NAME}",closable=false)
        sheet.content.addView(sheet.text("本地优先的自动记账工具，识别、截图与账本均保存在本机。版本更新与发行说明请在「版本更新」中查看。",14,MintDialog.INK))
        var afterDismiss:(()->Unit)?=null
        sheet.action("调试与诊断") { afterDismiss={ showDiagnostics() };sheet.dismiss() }
        sheet.action("许可与第三方声明") { afterDismiss={ showLicenses() };sheet.dismiss() }
        sheet.onPageDismiss { if(!isFinishing&&!isDestroyed)afterDismiss?.invoke() }
        sheet.showEmbedded(this,origin,originRadius,"about-page")
    }
    private fun showLicenses() {
        val sheet=MintDialog(this,"许可与第三方声明")
        sheet.content.addView(sheet.text("拾账项目代码以 GPL-3.0 开源，允许使用、修改与再分发。分发衍生程序时，须遵守 GPL 的对应源码与许可要求。\n\n内置识别使用 ${net.ankio.ledger.BuildConfig.LOCAL_OCR_LABEL}，另使用 AndroidX、Kotlin 等基础库；这些第三方内容保留各自许可与署名。\n\nFont Awesome：代码 MIT、字体 SIL OFL 1.1、图标 CC BY 4.0。银行标识权利属于各银行。来源与授权范围见 LICENSE、NOTICE.md。",14,MintDialog.MUTED))
        var afterDismiss:(()->Unit)?=null
        sheet.action("查看项目开源协议") { afterDismiss={ showOfflineNotices(false,true) };sheet.dismiss() }
        sheet.action("查看第三方依赖声明") { afterDismiss={ showOfflineNotices(false) };sheet.dismiss() }
        sheet.action("字体与图标声明") { afterDismiss={ showOfflineNotices(true) };sheet.dismiss() }
        sheet.action("返回关于拾账",true) { afterDismiss={ showAbout() };sheet.dismiss() }
        sheet.onPageDismiss { if(!isFinishing&&!isDestroyed)afterDismiss?.invoke() }
        sheet.showEmbedded(this,null,pageTag="licenses-page")
    }
    private fun showOfflineNotices(fonts:Boolean,projectLicense:Boolean=false) {
        val sheet=MintDialog(this,if(projectLicense)"项目开源协议 · GPL-3.0" else if(fonts)"字体与图标声明" else "第三方依赖声明")
        val viewer=WebView(this).apply {
            settings.javaScriptEnabled=false
            settings.allowContentAccess=false
            settings.blockNetworkLoads=true
            webViewClient=object:WebViewClient() {
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean =
                    !Regex("file:///android_asset/licenses/[A-Za-z0-9][A-Za-z0-9._-]*\\.(?:html|txt)").matches(request.url.toString())
            }
            if(fonts)loadDataWithBaseURL(null,"<meta name='viewport' content='width=device-width,initial-scale=1'><pre style='white-space:pre-wrap;overflow-wrap:anywhere'>"+
                assets.open("web/vendor/LICENSE.txt").bufferedReader().use { it.readText() }.htmlEncode()+"</pre>","text/html","utf-8",null)
            else loadUrl("file:///android_asset/licenses/${if(projectLicense)"project-GPL-3.0.txt" else "index.html"}")
        }
        sheet.content.addView(viewer,android.widget.LinearLayout.LayoutParams(-1,(resources.displayMetrics.heightPixels*.55f).toInt()))
        var returning=false
        sheet.action("返回许可说明",true) { returning=true;sheet.dismiss() }
        sheet.onPageDismiss { viewer.destroy();if(returning&&!isFinishing&&!isDestroyed)showLicenses() }
        sheet.showEmbedded(this,null,pageTag="third-party-notices-page")
    }
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,grantResults:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if (requestCode == MEDIA_IMAGES_REQUEST) {
            val permission = if (Build.VERSION.SDK_INT >= 33) {
                android.Manifest.permission.READ_MEDIA_IMAGES
            } else {
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            }
            val granted = ledger.channels.mediaImagesPermitted()
            if (granted) {
                ledger.channels.setScreenshotWatchPendingEnable(false)
                if (ledger.channels.screenshotWatchEnabled()) {
                    val ready = net.ankio.ledger.capture.ScreenshotCaptureScheduler.sync(this, resetBaseline = true)
                    ledger.changed()
                    if (ready) message("截屏自动记账已就绪：支付后三指截屏即可自动识图入账")
                    else message("截屏触发器暂未注册成功，请稍后点状态重试")
                }
            } else {
                ledger.channels.setScreenshotWatchEnabled(false)
                net.ankio.ledger.capture.ScreenshotCaptureScheduler.cancel(this)
                net.ankio.ledger.capture.ScreenshotContentObserver.unregister(this)
                ledger.changed()
                val partialOnly = ledger.channels.mediaImagesPartialOnly()
                if (partialOnly || !shouldShowRequestPermissionRationale(permission)) {
                    showFullPhotoPermissionDialog()
                } else {
                    message("未授予图片读取权限，截屏自动记账未开启")
                }
            }
        }
        refresh()
        if(permissionSetup.active)permissionSetup.resume()
    }
    companion object { const val OPEN_RECORD="net.ankio.ledger.OPEN_RECORD"; const val OPEN_MANUAL="asia.xeu.shizhang.OPEN_MANUAL"; const val OPEN_IMAGE_PICKER="asia.xeu.shizhang.OPEN_IMAGE_PICKER"; const val IMAGE_REQUEST=10; const val EXPORT_REQUEST=11; const val RESTORE_REQUEST=12; const val DIAGNOSTICS_REQUEST=13;const val CSV_GENERAL_REQUEST=14;const val CSV_QIANJI_REQUEST=15;const val CSV_IMPORT_REQUEST=16;const val CSV_PREPARED_REQUEST=18;const val MEDIA_IMAGES_REQUEST=19 }
}
