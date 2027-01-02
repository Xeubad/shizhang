package net.ankio.ledger.ui

import android.webkit.JavascriptInterface
import net.ankio.ledger.BuildConfig
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.data.ChoiceIntent
import net.ankio.ledger.data.ChoiceOrigin
import net.ankio.ledger.data.Key
import net.ankio.ledger.data.SaveRequest
import net.ankio.ledger.data.payloadHash
import net.ankio.ledger.core.Source
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.data.BillTags
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.data.AccountType
import net.ankio.ledger.data.AccountBanks
import net.ankio.ledger.data.AccountTransfers
import net.ankio.ledger.data.AccountTransfer
import net.ankio.ledger.data.AccountDetailReadView
import net.ankio.ledger.data.CustomCategory
import net.ankio.ledger.data.CategoryCatalog
import net.ankio.ledger.data.localName
import net.ankio.ledger.data.CategoryIcons
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.data.StatisticsReadQuery
import net.ankio.ledger.data.paymentProvider
import net.ankio.ledger.ledger
import org.json.JSONArray
import org.json.JSONException
import net.ankio.ledger.data.DiscoverySource
import net.ankio.ledger.data.MIGRATION_WRITES_ENABLED
import net.ankio.ledger.data.MigrationErrorCode
import net.ankio.ledger.data.ReceiptLookup
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.excludesManualMerchant
import org.json.JSONObject
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Exposed only to the packaged ledger page; native storage remains the source of truth. */
class LedgerWebBridge(private val activity: MainActivity) {
    init {
        activity.migrationTargetReader = { net.ankio.ledger.data.readMigrationTarget(activity.applicationContext) }
    }

    private val app get() = activity.ledger

    @JavascriptInterface
    fun snapshot(): String = buildSnapshot().toString()

    @JavascriptInterface
    fun setPanelThemeChrome(themeId: String, bgHex: String, isDark: Boolean) {
        if (!Regex("^#[0-9a-fA-F]{6}$").matches(bgHex)) return
        activity.updatePanelThemeChrome(bgHex, isDark)
    }

    @JavascriptInterface
    fun setMonthlyBudget(amount: String): String = try {
        val cents = if (amount.isEmpty()) 0L else Money.parseCents(amount)
            ?.takeIf { it > 0 } ?: throw IllegalArgumentException("请输入大于零、最多两位小数的月限额")
        app.store.guardedWrite { app.monthlyBudget.set(cents) }
        app.changed()
        JSONObject().put("ok", true).put("monthlyBudgetCents", cents).toString()
    } catch (error: Exception) {
        failure(error.message ?: "月限额保存失败，请重试").toString()
    }

    /** 视觉 AI 设置只暴露给打包页面；apiKey 永不回传，只给掩码状态。 */
    private fun visionAiSnapshot(): JSONObject {
        val config = app.visionSettings.config()
        val assistantConfig = app.assistant.settings.resolvedConfig(config)
        return JSONObject()
            .put("enabled", config.enabled)
            .put("consent", config.consent)
            .put("provider", config.provider)
            .put("baseUrl", config.baseUrl)
            .put("model", config.model)
            .put("retries", config.retries)
            .put("hasApiKey", config.hasApiKey)
            .put("keyBroken", app.visionSettings.apiKeyBroken())
            .put("visionEnabled", app.visionSettings.visionCapabilityEnabled())
            .put("assistantEnabled", assistantConfig.enabled)
            .put("tokenUsage", app.tokenUsage.snapshot())
            .put("testing", app.visionTesting)
            .put("testResult", app.visionTestResult)
            .put("modelsFetching", app.visionModelsFetching)
            .put("modelsError", app.visionModelsError)
            .put("models", JSONArray().apply { app.visionModels.forEach(::put) })
            .put("modelsDevSyncing", app.modelsDevSyncing)
            .put("modelsDevMessage", app.modelsDevMessage)
            .put("providers", JSONArray().apply {
                net.ankio.ledger.ocr.VisionAiSettings.Providers.entries.forEach { provider ->
                    put(JSONObject().put("id", provider.id).put("label", provider.label)
                        .put("baseUrl", provider.baseUrl).put("model", provider.model))
                }
            })
    }

    @JavascriptInterface
    fun merchantAction(json: String): String = try {
        checkInput(json.length <= 4096, "请求过大")
        val input = JSONObject(json)
        val result = app.store.knowledge.action(input)
        if (input.getString("action") != "RECORDS") app.changed()
        result.toString()
    } catch (error: Exception) {
        failure(error.message ?: "操作失败，请刷新重试").put("code", "MERCHANT_REJECTED").toString()
    }

    @JavascriptInterface
    fun deleteMerchantProfile(key: String, direction: String): String = try {
        checkInput(key.length in 1..128, "商户档案无效")
        val deleted = app.store.deleteMerchantProfile(key, Direction.valueOf(direction))
        app.changed()
        JSONObject().put("ok", deleted).toString()
    } catch (error: Exception) {
        failure(error.message ?: "删除失败，请重试").toString()
    }

    /** 重新分析历史账单补齐商户档案；只新增，不覆盖已有档案。 */
    @JavascriptInterface
    fun rebuildMerchantProfiles(): String = try {
        val added = app.store.rebuildMerchantProfiles()
        app.changed()
        JSONObject().put("ok", true).put("added", added).toString()
    } catch (error: Exception) {
        failure(error.message ?: "重新分析失败，请重试").toString()
    }

    @JavascriptInterface
    fun saveVisionAi(json: String): String = try {
        checkInput(json.length <= 8192, "配置过大")
        val input = JSONObject(json)
        val enabled = input.optBoolean("enabled", false)
        val consent = input.optBoolean("consent", false)
        // 开启即上传截图，必须先有明确同意。
        checkInput(!enabled || consent, "请先同意截图上传说明")
        val provider = input.optString("provider", "custom")
        val baseUrl = input.optString("baseUrl", "").trim()
        val model = input.optString("model", "").trim()
        val retries = input.optInt("retries", 1).coerceIn(0, 3)
        if (enabled) {
            checkInput(baseUrl.isNotBlank(), "请填写 API 地址")
            val parsed = runCatching { java.net.URL(baseUrl) }.getOrNull()
            checkInput(parsed != null && parsed.protocol in setOf("http", "https"), "请填写有效的 HTTP 或 HTTPS 地址")
            checkInput(model.isNotBlank(), "请填写模型名")
            checkInput(app.visionSettings.apiKey() != null || input.optString("apiKey").isNotBlank(), "请填写 API Key")
        }
        val settings = app.visionSettings
        synchronized(settings) {
            val previous = settings.config()
            val suppliedKey = input.optString("apiKey")
            settings.save(enabled, consent, provider, baseUrl, model, retries, suppliedKey)
            // 截图授权不能授予助手外发权限。服务身份改变时撤销原授权。
            if (previous.baseUrl != baseUrl || previous.provider != provider || suppliedKey.isNotBlank() ||
                app.assistant.settings.isUnprovenGrant(app.assistant.settings.config(), previous)) {
                app.assistant.settings.clearConsent()
            } else if (previous.model != model) {
                app.assistant.settings.settingsChanged()
            }
        }
        app.assistant.cancel()
        // 能力开关单独保存，旧版本页面不带该字段时保持原值。
        if (input.has("visionEnabled")) {
            app.visionSettings.setVisionCapabilityEnabled(input.optBoolean("visionEnabled", true))
        }
        app.visionTestResult = ""
        app.visionModelsError = ""
        // 只在保存配置且确认模型名称后，按需从 models.dev 同步该模型单价（7天缓存 + ETag）。
        if (enabled && consent && model.isNotBlank()) {
            app.modelsDevSyncing = true
            app.modelsDevMessage = ""
            app.scope.launch {
                val message = runCatching {
                    app.modelsDevPricing.syncOnSaveIfNeeded(provider, model, app.tokenUsage).message
                }.getOrElse { "" }
                app.modelsDevSyncing = false
                if (message.isNotBlank()) app.modelsDevMessage = message
                app.changed()
            }
        }
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "AI 视觉识别保存失败").toString()
    }

    @JavascriptInterface
    fun readClipboardText(): String = try {
        val manager = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        val clip = manager?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(activity)?.toString().orEmpty() else ""
        JSONObject().put("ok", true).put("text", text.trim()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "无法读取剪贴板").toString()
    }

    @JavascriptInterface
    fun syncModelsDevPricing(): String = try {
        checkInput(!app.modelsDevSyncing, "正在同步模型价格，请稍候")
        val config = app.visionSettings.config()
        checkInput(config.model.isNotBlank(), "请先填写并保存模型名称")
        app.modelsDevSyncing = true
        app.modelsDevMessage = "正在从 models.dev 同步 ${config.model} 单价…"
        app.changed()
        app.scope.launch {
            val message = runCatching {
                app.modelsDevPricing.syncOnSaveIfNeeded(config.provider, config.model, app.tokenUsage, force = true).message
            }.getOrElse { it.message ?: "同步 models.dev 价格失败" }
            app.modelsDevSyncing = false
            app.modelsDevMessage = message
            app.changed()
        }
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "同步 models.dev 价格失败").toString()
    }

    @JavascriptInterface
    fun resetAiTokenUsage(): String = try {
        app.tokenUsage.reset()
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "统计重置失败").toString()
    }

    @JavascriptInterface
    fun clearVisionApiKey(): String = try {
        synchronized(app.visionSettings) {
            app.visionSettings.clearApiKey()
            app.assistant.settings.clearConsent()
        }
        app.assistant.cancel()
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "密钥清除失败").toString()
    }

    @JavascriptInterface
    fun testVisionAi() = onMain {
        if (app.visionTesting) return@onMain
        val config = app.visionSettings.config()
        val apiKey = app.visionSettings.apiKey()
        if (apiKey == null || config.baseUrl.isBlank() || config.model.isBlank()) {
            app.visionTestResult = "请先填写地址、模型和 API Key"
            app.changed(); return@onMain
        }
        app.visionTesting = true; app.visionTestResult = ""; app.changed()
        app.scope.launch {
            app.visionTestResult = runCatching { app.visionClient.test(config, apiKey) }
                .fold({ "连接成功" }, { it.message ?: "连接失败" })
            app.visionTesting = false
            app.changed()
        }
    }

    @JavascriptInterface
    fun fetchVisionAiModels(json: String): String = try {
        checkInput(json.length <= 4096, "请求过大")
        checkInput(!app.visionModelsFetching, "正在获取模型列表，请稍候")
        val input = JSONObject(json)
        val baseUrl = input.optString("baseUrl", "").trim().ifBlank { app.visionSettings.config().baseUrl }
        val apiKey = input.optString("apiKey", "").trim().ifBlank { app.visionSettings.apiKey().orEmpty() }
        checkInput(baseUrl.isNotBlank(), "请先填写 API 地址")
        val parsed = runCatching { java.net.URL(baseUrl) }.getOrNull()
        checkInput(parsed != null && parsed.protocol in setOf("http", "https"), "请填写有效的 HTTP 或 HTTPS 地址")
        checkInput(apiKey.isNotBlank(), "请先填写或保存 API Key")
        app.visionModelsFetching = true
        app.visionModelsError = ""
        app.changed()
        app.scope.launch {
            runCatching { app.visionClient.fetchModels(baseUrl, apiKey) }
                .onSuccess { list ->
                    app.visionModels = list
                    app.visionModelsError = if (list.isEmpty()) "服务商未返回可用模型" else ""
                }
                .onFailure { err ->
                    app.visionModelsError = err.message ?: "获取模型列表失败"
                }
            app.visionModelsFetching = false
            app.changed()
        }
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "获取模型列表失败").toString()
    }

    /** Production list entry: exactly one bounded page, with a revision for continuation. */
    /**
     * 设置页专用：只回开关状态。改一次渠道开关不该重读 60 条账单 + 汇总，
     * 那是整页快照的成本，而设置页只用得到下面这几个字段。
     */
    /** 更新入口：联网构建才有「检查更新」，离线构建只显示导入安装包。 */
    @JavascriptInterface
    fun updateInfo(): String = JSONObject()
        .put("ok", true).put("version", BuildConfig.VERSION_NAME)
        .put("online", activity.forkUpdateOnline())
        .put("qa", activity.forkUpdateIsQa())
        .put("auto", activity.forkUpdateAutoEnabled())
        .toString()

    @JavascriptInterface
    fun setUpdateAuto(enabled: Boolean) = onMain { activity.setForkUpdateAuto(enabled) }

    @JavascriptInterface
    fun updateEntry() = onMain { activity.updateEntry() }

    @JavascriptInterface
    fun settingsSnapshot(): String = try {
        val channels = JSONObject()
        listOf(ChannelSettings.Channel.OCR).forEach { channel ->
            channels.put(channel.key, JSONObject()
                .put("enabled", app.channels.enabled(channel))
                .put("permitted", app.channels.permitted(channel)))
        }
        val selectedPackages = app.channels.selectedAutoPackages()
        val applications = JSONArray()
        PaymentApps.entries.forEach { item ->
            val installed = runCatching { activity.packageManager.getApplicationInfo(item.packageName, 0) }.isSuccess
            applications.put(JSONObject().put("packageName", item.packageName).put("label", item.label)
                .put("selected", item.packageName in selectedPackages).put("installed", installed)
                .put("defaultCategory", app.channels.defaultCategory(item.packageName) ?: JSONObject.NULL)
                .put("coverage", if (item.packageName == "com.taobao.taobao") "testing" else "adapted"))
        }
        JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME)
            .put("channels", channels)
            .put("automatic", JSONObject().put("enabled", app.channels.automaticEnabled()).put("applications", applications))
            .put("notificationAuto", net.ankio.ledger.capture.PaymentNotificationListenerService.diagnostics(app))
            .put("screenshotWatch", net.ankio.ledger.capture.ScreenshotCaptureJobService.diagnostics(app))
            .put("voiceAssistant", net.ankio.ledger.capture.LedgerVoiceInteractionService.diagnostics(app))
            .put("quickTileSupported", android.os.Build.VERSION.SDK_INT >= 33)
            .put("captureHealth", app.captureHealth.snapshot())
            .put("automationRunning", net.ankio.ledger.capture.CaptureRuntime.running && net.ankio.ledger.capture.ScreenCaptureService.current != null)
            .put("wechatAutoConsented", app.channels.wechatAutoConsented())
            .put("status", app.channels.lastStatus())
            .toString()
    } catch (failure: Exception) {
        JSONObject().put("ok", false).put("error", failure.message ?: "读取设置失败").toString()
    }

    @JavascriptInterface
    fun snapshotFirst(month:String,search:String,direction:String,known:String):String = synchronized(app.store) {
        val revision=app.revision.value.toString()
        snapshotViewData(month,search,200,direction,known).put("dataRevision",revision).toString()
    }

    /** A mutation invalidates the cursor rather than mixing two different ledger views. */
    @JavascriptInterface
    fun recordPage(month:String,search:String,direction:String,beforeAt:Long,beforeId:Long,expectedRevision:String):String = try {
        synchronized(app.store) {
            val revision=app.revision.value.toString()
            if(expectedRevision!=revision)JSONObject().put("ok",true).put("reset",true).toString()
            else {
                val view=LedgerReadView(app.store).records(month,search,direction=direction,beforeAt=beforeAt,beforeId=beforeId)
                    .put("summary",JSONObject()).put("month",month)
                val result=buildSnapshot(view).put("dataRevision",revision)
                if(app.revision.value.toString()!=revision)JSONObject().put("ok",true).put("reset",true).toString()
                else result.toString()
            }
        }
    } catch(_:Exception) { failure("更多账单读取失败，请重试").toString() }

    @JavascriptInterface
    fun snapshotView(month:String,search:String,limit:Int,direction:String,known:String):String =
        snapshotViewData(month,search,limit,direction,known).toString()

    private fun snapshotViewData(month:String,search:String,limit:Int,direction:String,known:String):JSONObject = try {
        val read=LedgerReadView(app.store)
        val key="${app.revision.value}|$month|$search|$limit|$direction|${app.channels.permitted(ChannelSettings.Channel.OCR)}|${net.ankio.ledger.capture.CaptureRuntime.running}|${net.ankio.ledger.capture.ScreenCaptureService.current!=null}"
        if(known==key)JSONObject().put("ok",true).put("unchanged",true).put("migrationWritesEnabled", MIGRATION_WRITES_ENABLED)
        else {
            val view=read.records(month,search,limit=200,direction=direction)
            // Each page is bounded, even when the caller requests more history.
            val pages=limit.coerceIn(200,1_000_000)/200
            for(page in 1 until pages) {
                if(!view.getBoolean("hasMore"))break
                val next=read.records(month,search,page*200,200,direction)
                val rows=next.getJSONArray("records");repeat(rows.length()){view.getJSONArray("records").put(rows.getJSONObject(it))}
                view.put("hasMore",next.getBoolean("hasMore"))
            }
            view.put("summary",read.summary(month)).put("month",month)
            buildSnapshot(view).put("viewKey",key)
        }
    } catch(_:Exception) { failure("账本读取失败，请重试").put("migrationWritesEnabled", MIGRATION_WRITES_ENABLED) }

    private fun buildSnapshot(view:JSONObject?=null):JSONObject = try {
        val disabledCategories = app.store.disabledCategories()
        val categoryDisabled = JSONObject()
        Direction.entries.forEach { direction ->
            categoryDisabled.put(if (direction == Direction.EXPENSE) "expense" else "income",
                JSONArray(disabledCategories[direction].orEmpty().sorted()))
        }
        val records = JSONArray()
        val requestedIds=view?.getJSONArray("records")?.let { rows -> (0 until rows.length()).mapTo(mutableSetOf()) { rows.getJSONObject(it).getLong("id") } }
        val availableOwners = if(requestedIds==null)app.screenshots.availableOwners() else app.store.availableScreenshotOwners(requestedIds)
        val screenshotIds = app.store.screenshotIds(availableOwners,requestedIds)
        val historyRevisions = app.store.historyRevisions(availableOwners,requestedIds)
        val merchantIconKeys = if(view==null)app.store.merchantIconKeys() else emptyMap()
        val merchantIconRevisions=app.store.merchantIconRevisions(requestedIds)
        val range=view?.optString("month")?.let { LedgerReadView(app.store).window(it) }
        val tasks=app.tasks.snapshot(200,range?.start,range?.end)
        val pageRecordIds=mutableSetOf<Long>()
        val iconStatuses=mutableMapOf<Long,String>()
        val iconDetails=mutableMapOf<Long,String>()
        val taskMetadata=if(requestedIds==null)tasks else app.tasks.metadataForRecords(requestedIds)
        for(index in 0 until taskMetadata.length()) {
            val task=taskMetadata.getJSONObject(index)
            val id=task.optLong("recordId",0)
            if(id>0 && (task.optString("origin").startsWith("payment_auto:") || task.optJSONObject("diagnostic")?.optString("trigger").orEmpty().let { it.startsWith("page_auto") || it.startsWith("wechat_auto") || it.startsWith("payment_auto") }))pageRecordIds.add(id)
            val status=task.optJSONObject("diagnostic")?.optString("icon").orEmpty()
            if(id>0 && status.isNotBlank()) {
                iconStatuses.putIfAbsent(id,status)
                iconDetails.putIfAbsent(id,task.optJSONObject("diagnostic")?.optString("icon_details").orEmpty())
            }
        }
        if(view!=null) {
            val rows=view.getJSONArray("records")
            for(index in 0 until rows.length()) {
                val row=rows.getJSONObject(index);val id=row.getLong("id")
                row.put("captureMode",if(id in pageRecordIds)"page" else "")
                    .put("hasScreenshot",id in screenshotIds)
                    .put("historyRevision",historyRevisions[id]?:"")
                    .put("merchantIconRevision",merchantIconRevisions[row.optString("merchantIconKey")]?:0)
                    .put("iconDetails",iconDetails[id].orEmpty())
                if(!row.getBoolean("hasMerchantIcon"))row.put("iconStatus",iconStatuses[id].orEmpty())
                records.put(row)
            }
        } else app.store.all().forEach { record ->
            records.put(JSONObject().apply {
                put("id", record.id)
                put("uid", record.uid)
                put("expectedRev", record.revision.toString())
                put("merchant", record.bill.merchant)
                put("category", record.bill.category)
                put("note", record.note);put("tags",JSONArray(BillTags.encode(record.tags)));put("requiresReimbursement",record.requiresReimbursement);put("accountUid",record.accountUid?:JSONObject.NULL)
                put("amountCents", record.bill.amountCents ?: JSONObject.NULL)
                put("direction", record.bill.direction?.name ?: JSONObject.NULL)
                put("occurredAt", record.bill.occurredAt)
                put("state", record.state.name)
                put("source", record.capture.source.name)
                put("paymentProvider", paymentProvider(record.capture) ?: JSONObject.NULL)
                put("captureMode",if(record.id in pageRecordIds)"page" else "")
                put("reason", record.reason)
                put("historyRevision", historyRevisions[record.id] ?: "")
                put("hasScreenshot", record.id in screenshotIds)
                put("hasMerchantIcon", record.id in merchantIconKeys)
                put("merchantIconKey", merchantIconKeys[record.id] ?: JSONObject.NULL)
                put("merchantIconRevision",merchantIconKeys[record.id]?.let { merchantIconRevisions[it] }?:0)
                put("iconStatus",if(record.id in merchantIconKeys)"cached" else iconStatuses[record.id].orEmpty())
                put("iconDetails",iconDetails[record.id].orEmpty())
                put("duplicateId", record.duplicateId ?: JSONObject.NULL)
                put("refundCandidateCount",if(record.bill.refund!=null && record.state==RecordState.REVIEW)
                    app.store.refundCandidates(record.id).size else 0)
                put("refund", record.bill.refund?.let { refund ->
                    JSONObject().put("provider", refund.provider)
                        .put("originalAmountCents", refund.originalAmountCents)
                        .put("refundedCents", refund.refundedCents).put("mode", refund.mode)
                        .put("refundId", refund.refundId ?: JSONObject.NULL)
                } ?: JSONObject.NULL)
            })
        }
        val channels = JSONObject()
        listOf(ChannelSettings.Channel.OCR).forEach { channel ->
            val state = JSONObject()
                .put("enabled", app.channels.enabled(channel))
                .put("permitted", app.channels.permitted(channel))
            channels.put(channel.key, state)
        }
        val accounts = JSONArray()
        val defaultAccountUid=app.store.defaultAccount()?.uid
        val channelDefaults=app.store.channelDefaultAccounts()
        app.store.accounts().forEach { account ->
            accounts.put(JSONObject().put("id", account.id).put("uid", account.uid)
                .put("name", account.name).put("description", account.description)
                .put("amountCents", account.amountCents).put("kind", account.kind).put("type", account.type.name)
                .put("includedInAssets",account.includedInAssets)
                .put("isDefault",defaultAccountUid==account.uid)
                .put("isWechatDefault",channelDefaults["wechat"]==account.uid)
                .put("isAlipayDefault",channelDefaults["alipay"]==account.uid))
        }
        val custom = JSONObject()
        val categories = app.store.customCategories()
        Direction.entries.forEach { direction ->
            // 自定义分类带 parent：null 表示一级，非空表示挂在某个一级下的二级。
            val values = JSONArray()
            categories.filter { it.direction == direction }.forEach {
                values.put(JSONObject().put("name", it.name).put("parent", it.parent ?: JSONObject.NULL))
            }
            custom.put(if (direction == Direction.EXPENSE) "expense" else "income", values)
        }
        val categoryNames = JSONObject()
        val renames = app.store.categoryRenames()
        Direction.entries.forEach { direction ->
            val labels = JSONObject()
            renames.filter { it.direction == direction }.forEach { labels.put(it.path, it.name) }
            categoryNames.put(if (direction == Direction.EXPENSE) "expense" else "income", labels)
        }
        val categoryIcons = JSONObject()
        val icons = app.store.categoryIcons().groupBy { it.direction }
        Direction.entries.forEach { direction ->
            val selected = JSONObject()
            icons[direction].orEmpty().forEach { selected.put(it.path, it.icon) }
            categoryIcons.put(if (direction == Direction.EXPENSE) "expense" else "income", selected)
        }
        val categoryIconChoices = JSONArray(CategoryIcons.choices.values.map {
            JSONObject().put("id", it.id).put("label", it.label)
        })
        // 含封存节点，用户图标和自身封存位分别由 categoryIcons、categoryDisabled 提供。
        val categoryTree = JSONObject()
        Direction.entries.forEach { direction ->
            val defaults = CategoryCatalog.groups(direction).associate { it.name to it.icon }
            val groups = app.store.tree(direction, true).map { node ->
                val children = node.children.map { it.localName }
                JSONObject().put("name", node.key.path).put("icon", defaults[node.key.path] ?: "tag")
                    .put("custom", !node.builtIn).put("children", JSONArray(children)).put("childOrder", JSONArray(children))
            }
            categoryTree.put(if (direction == Direction.EXPENSE) "expense" else "income", JSONArray(groups))
        }
        val applications=JSONArray()
        val selectedPackages=app.channels.selectedAutoPackages()
        PaymentApps.entries.forEach { item ->
            val installed=runCatching { activity.packageManager.getApplicationInfo(item.packageName,0) }.isSuccess
            applications.put(JSONObject().put("packageName",item.packageName).put("label",item.label)
                .put("selected",item.packageName in selectedPackages).put("installed",installed)
                .put("defaultCategory",app.channels.defaultCategory(item.packageName)?:JSONObject.NULL)
                .put("coverage",if(item.packageName=="com.taobao.taobao")"testing" else "adapted"))
        }
        JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME)
            .put("migrationWritesEnabled", MIGRATION_WRITES_ENABLED)
            .put("categoryDisabled", categoryDisabled)
            .put("ledgerView",view?.let { JSONObject().put("hasMore",it.getBoolean("hasMore")).put("summary",it.getJSONObject("summary"))
                .put("nextCursor",it.opt("nextCursor")?:JSONObject.NULL) }?:JSONObject.NULL)
            .put("pendingDeletion",app.store.pendingDeletion()?.let { JSONObject().put("id",it.id).put("expiresAt",it.expiresAt) }?:JSONObject.NULL)
            .put("records", records).put("recognitionTasks",tasks).put("channels", channels)
            .put("accounts", accounts).put("customCategories", custom).put("categoryTree", categoryTree)
            .put("categoryIcons", categoryIcons).put("categoryIconChoices", categoryIconChoices)
            .put("categoryNames", categoryNames).put("categoryMigration", app.store.categoryMigrationSummary() ?: JSONObject.NULL)
            .put("bankOptions",JSONArray().apply { AccountBanks.entries.forEach {
                put(JSONObject().put("kind",it.kind).put("label",it.label).put("icon",it.icon))
            } })
            .put("captureHealth",app.captureHealth.snapshot())
            .put("accessibilityConnected", net.ankio.ledger.capture.ScreenCaptureService.current != null)
            .put("wechatMonitorSummary", run {
                val diag = net.ankio.ledger.capture.ScreenCaptureService.current?.paymentDiagnostics()
                val probe = diag?.optJSONObject("probe")
                JSONObject()
                    .put("connected", net.ankio.ledger.capture.ScreenCaptureService.current != null)
                    .put("running", net.ankio.ledger.capture.CaptureRuntime.running)
                    .put("receivedEvents", diag?.optLong("receivedEvents", 0L) ?: 0L)
                    .put("selectedEvents", diag?.optLong("selectedEvents", 0L) ?: 0L)
                    .put("lastActivity", diag?.optString("lastActivity", "").orEmpty())
                    .put("probeStage", probe?.optString("stage", "").orEmpty())
                    .put("detectorReason", diag?.optString("detectorReason", "").orEmpty())
                    .put("cacheMode", diag?.optString("cacheMode", "").orEmpty())
            })
            .put("automationRunning", net.ankio.ledger.capture.CaptureRuntime.running && net.ankio.ledger.capture.ScreenCaptureService.current != null)
            .put("wechatAutoConsented",app.channels.wechatAutoConsented())
            .put("automatic",JSONObject().put("enabled",app.channels.automaticEnabled()).put("applications",applications))
            .put("notificationAuto",net.ankio.ledger.capture.PaymentNotificationListenerService.diagnostics(app))
            .put("screenshotWatch",net.ankio.ledger.capture.ScreenshotCaptureJobService.diagnostics(app))
            .put("voiceAssistant",net.ankio.ledger.capture.LedgerVoiceInteractionService.diagnostics(app))
            .put("quickTileSupported",android.os.Build.VERSION.SDK_INT >= 33)
            .put("screenshotStorage",app.screenshots.stats())
            .put("monthlyBudgetCents",app.monthlyBudget.cents())
            .put("categoryBudgets", app.monthlyBudget.snapshot())
            .put("reimbursementSettlements", app.reimbursements.settledMap())
            .put("recurringBills", app.recurringBills.snapshot())
            .put("quickTemplates", app.quickTemplates.list())
            .put("privacyLock", app.privacyLock.snapshot())
            .put("visionAi", visionAiSnapshot())
            .put("cloudBackup", cloudBackupSnapshot())
            .apply {
                val (revision, profiles) = app.store.knowledge.snapshot()
                put("merchantRev", revision).put("merchantProfiles", profiles)
            }
            .put("status", app.channels.lastStatus())
    } catch (_: Exception) {
        // An explicit error avoids making a failed read look like an empty ledger.
        failure("账本读取失败，请稍后重试").put("version", BuildConfig.VERSION_NAME)
            .put("migrationWritesEnabled", MIGRATION_WRITES_ENABLED)
    }

    // 只在打开识别记录时读取，避免每次刷新首页都查询两组历史。
    @JavascriptInterface
    fun paymentTimingHistory(): String = try {
        JSONObject().put("ok", true).put("rows", app.tasks.paymentTimingHistory()).toString()
    } catch (_: Exception) {
        failure("无法读取识别记录，请重试").toString()
    }

    private fun LedgerRecord.sceneKey(): String? =
        if (excludesManualMerchant() || bill.direction == null) null else MerchantNames.key(bill.merchant)

    @JavascriptInterface
    fun recordDetails(id:Long):String = try {
        val record=requireNotNull(app.store.get(id)) { "账单已不存在" }
        val ids=setOf(id);val owners=app.store.availableScreenshotOwners(ids)
        val iconKey=app.store.merchantIconKeys(ids)[id]
        val task=app.tasks.metadataForRecords(ids).optJSONObject(0)
        val timing = if (record.capture.source == Source.OCR) runCatching {
            app.tasks.paymentTimingForRecord(id)
        }.getOrNull() else null
        JSONObject().put("ok",true).put("record",JSONObject().put("id",id).put("uid",record.uid)
            .put("merchantKey", record.sceneKey() ?: JSONObject.NULL)
            .put("paymentTiming", timing ?: JSONObject.NULL)
            .put("expectedRev",record.revision.toString())
            .put("hasScreenshot",app.store.screenshotIds(owners,ids).contains(id)).put("historyRevision",app.store.historyRevisions(owners,ids)[id]?:"")
            .put("hasMerchantIcon",iconKey!=null).put("merchantIconKey",iconKey?:JSONObject.NULL)
            .put("merchantIconRevision",iconKey?.let { app.store.merchantIconAsset(it)?.contentHashCode() }?:0)
            .put("captureMode",if(task?.optString("origin")?.startsWith("payment_auto:")==true)"page" else "")
            .put("refundCandidateCount",if(record.bill.refund!=null&&record.state==RecordState.REVIEW)app.store.refundCandidates(id).size else 0)
            .put("netRefund",app.store.netRefundPreview(record) ?: JSONObject.NULL)
            .put("reason",record.reason)
            .put("merchant",record.bill.merchant).put("category",record.bill.category)
            .put("requiresReimbursement",record.requiresReimbursement).put("accountUid",record.accountUid?:JSONObject.NULL)
            .put("tags",JSONArray(BillTags.encode(record.tags))).put("note",record.note).put("amountCents",record.bill.amountCents?:JSONObject.NULL).put("direction",record.bill.direction?.name?:JSONObject.NULL)
            .put("occurredAt",record.bill.occurredAt).put("state",record.state.name).put("source",record.capture.source.name)
            .put("paymentProvider",paymentProvider(record.capture)?:JSONObject.NULL)
            .put("refund",record.bill.refund?.let { JSONObject().put("provider",it.provider).put("originalAmountCents",it.originalAmountCents).put("refundedCents",it.refundedCents).put("mode",it.mode).put("refundId",it.refundId?:JSONObject.NULL) }?:JSONObject.NULL))
            .put("rawText",record.capture.text).put("history",JSONArray().apply {
            app.store.captureHistory(id).forEach { item ->
                put(JSONObject().put("sequence",item.sequence).put("at",item.at).put("kind",item.kind)
                    .put("amountCents",item.amountCents?:JSONObject.NULL).put("refundedCents",item.refundedCents)
                    .put("rawText",item.rawText).put("hasScreenshot",item.hasScreenshot)
                    .put("screenshotUrl",if(item.hasScreenshot)"/record-history/$id/${item.sequence}.jpg" else JSONObject.NULL))
            }
        }).toString()
    } catch(_:Exception) { failure("账单详情读取失败，请重试").toString() }

    @JavascriptInterface
    fun billLabels():String = try {
        JSONObject().put("ok",true).put("tags",JSONArray(net.ankio.ledger.data.BillReports(app.store).labels())).toString()
    } catch(_:Exception) { failure("标签读取失败，请重试").toString() }

    @JavascriptInterface
    fun generateBillReport(criteria:String,requestId:String)=onMain { activity.billReports.generate(criteria,requestId) }

    @JavascriptInterface
    fun billReportPage(token:String,offset:Int):String=activity.billReports.page(token,offset)

    @JavascriptInterface
    fun exportBillReport(token:String,format:String)=onMain { activity.billReports.export(token,format) }

    @JavascriptInterface
    fun reportReduceMotion():Boolean=android.provider.Settings.Global.getFloat(activity.contentResolver,android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,1f)==0f

    @JavascriptInterface
    fun exportBills(format:String) {
        if(format !in setOf("general","qianji"))return
        onMain { activity.exportBills(format) }
    }

    @JavascriptInterface
    fun prepareCsvExport(mode:String,from:String,through:String) {
        if(mode !in setOf("all","range"))return
        onMain { activity.prepareCsvExport(mode,from,through) }
    }

    @JavascriptInterface
    fun exportPreparedCsv(token:String) {
        onMain { activity.exportPreparedCsv(token) }
    }

    @JavascriptInterface
    fun importBills()=onMain { activity.importBills() }

    @JavascriptInterface
    fun categoryRecords(month:String,category:String,direction:String,offset:Int):String = try {
        checkInput(category.length<=1024,"分类无效")
        LedgerReadView(app.store).records(month,offset=offset,direction=direction,category=category).put("ok",true).toString()
    } catch(_:Exception) { failure("明细读取失败").toString() }

    @JavascriptInterface
    fun statistics(month:String,reimbursement:String):String = try {
        synchronized(app.store) {
            JSONObject().put("ok",true).put("summary",LedgerReadView(app.store).summary(month,reimbursement))
                .put("revision",app.revision.value.toString()).toString()
        }
    } catch(_:Exception) { failure("统计读取失败，请重试").toString() }

    @JavascriptInterface
    fun statisticsRecords(month:String,category:String,direction:String,offset:Int,reimbursement:String):String = try {
        checkInput(category.length<=1024,"分类无效")
        LedgerReadView(app.store).records(month,offset=offset,direction=direction,category=category,reimbursement=reimbursement,statistical=true).put("ok",true).toString()
    } catch(_:Exception) { failure("明细读取失败，请重试").toString() }

    // 汇总、比较和明细分次读取；令牌也能捕获先于应用通知的 SQLite 提交。
    private fun currentStatisticsRevision() = app.store.statisticsRevision(app.revision.value)

    @JavascriptInterface
    fun statisticsRevision(): String = runCatching { currentStatisticsRevision().token }.getOrDefault("")

    @JavascriptInterface
    fun statisticsRange(from: String, through: String, monthly: Boolean, reimbursement: String): String = try {
        val revision = currentStatisticsRevision().token
        val summary = LedgerReadView(app.store).statistics(from, through, monthly, reimbursement)
        check(revision == statisticsRevision())
        JSONObject().put("ok", true).put("revision", revision).put("summary", summary).toString()
    } catch (_: Exception) { failure("统计读取失败，请重试").toString() }

    @JavascriptInterface
    fun lifestyleWindows(today: String, thresholdCents: Long, reimbursement: String, expectedRevision: String): String = try {
        val date = LocalDate.now()
        require(today == date.toString())
        StatisticsReadQuery.readVersioned(expectedRevision, ::statisticsRevision) {
            LedgerReadView(app.store).lifestyleWindows(date, thresholdCents, reimbursement)
        }.toString()
    } catch (_: Exception) { failure("消费画像读取失败，请重试").toString() }

    @JavascriptInterface
    fun statisticsDimensionRecords(json: String): String = try {
        // 允许不透明维度键中的 JSON 转义字符，明细始终只读一页。
        checkInput(json.length <= 65_536, "统计明细请求过大")
        val query = StatisticsReadQuery.parse(JSONObject(json))
        query.readVersioned(::statisticsRevision) {
            LedgerReadView(app.store).statisticsDimensionRecords(query)
        }.toString()
    } catch (_: Exception) { failure("明细读取失败，请重试").toString() }

    @JavascriptInterface
    fun statisticsRangeRecords(from: String, through: String, direction: String, category: String, beforeAt: Long, beforeId: Long, reimbursement: String): String = try {
        checkInput(category.length <= 8192, "分类无效")
        val selected = JSONArray(category)
        checkInput(selected.length() <= 1, "分类无效")
        val exactCategory = if (selected.length() == 0) null else selected.getString(0)
        checkInput((beforeAt == 0L && beforeId == 0L) || (beforeAt > 0 && beforeId > 0), "分页位置无效")
        LedgerReadView(app.store).statisticsRecords(from, through, direction, exactCategory,
            beforeAt.takeIf { it != 0L }, beforeId.takeIf { it != 0L }, reimbursement).put("ok", true).toString()
    } catch (_: Exception) { failure("明细读取失败，请重试").toString() }

    private fun JSONObject.expectedRevision(): Long = get("expectedRev").toString().toLongOrNull()
        ?.takeIf { it >= 0 } ?: throw InvalidInput("账单版本无效，请重新打开")

    private fun JSONObject.optionalUid(): String? = if (isNull("recordUid")) null else getString("recordUid")

    @JavascriptInterface
    fun save(json: String): String = try {
        checkInput(json.length <= MAX_INPUT_LENGTH, "账单数据过大")
        val input = JSONObject(json)
        val id = integer(input, "id", 0, MAX_SAFE_INTEGER)
        val taskId=if(input.has("recognitionTaskId")) integer(input,"recognitionTaskId",0,MAX_SAFE_INTEGER) else 0L
        val intent = if (input.has("intent")) {
            val choice = input.getJSONObject("intent")
            val key = choice.getJSONObject("key")
            ChoiceIntent(choice.getString("opId"), choice.optionalUid(), choice.expectedRevision(),
                Key(Direction.valueOf(key.getString("direction")), key.getString("path")),
                ChoiceOrigin.valueOf(choice.getString("origin")), choice.get("confirmed") == true)
        } else null
        val request = if (input.has("opId")) {
            SaveRequest(input.getString("opId"), input.optionalUid(), input.expectedRevision(),
                payloadHash("web", input.toString()))
        } else null
        checkInput(intent == null || request != null && intent.opId == request.opId &&
            intent.recordUid == request.recordUid && intent.expectedRev == request.expectedRev,
            "请重新确认分类")
        val categoryOnce = input.opt("categoryOnce") == true
        checkInput(!input.has("categoryOnce") || input.opt("categoryOnce") is Boolean, "分类选项无效")
        checkInput(!categoryOnce || intent?.origin == ChoiceOrigin.EDIT, "请重新选择本笔分类")
        val amount = string(input, "amount", 32).trim()
        checkInput(DECIMAL.matches(amount), "请输入有效金额，最多两位小数")
        val cents = Money.parseCents(amount)?.takeIf { it >= 0 }
            ?: throw InvalidInput("请输入有效金额，最多两位小数")
        val direction = when (string(input, "direction", 16)) {
            Direction.EXPENSE.name -> Direction.EXPENSE
            Direction.INCOME.name -> Direction.INCOME
            else -> throw InvalidInput("请选择收入或支出")
        }
        val merchantInput = string(input, "merchant", 1024)
        val category = string(input, "category", 1024).trim().ifBlank { "其他" }
        val occurredAt = integer(input, "occurredAt", 1, MAX_TIME)
        val note = string(input, "note", 500).trim()
        val confirmed = if (input.has("confirmDuplicate")) {
            input.get("confirmDuplicate") as? Boolean ?: throw InvalidInput("重复确认参数无效")
        } else false
        val result = synchronized(app.store) {
            val receipt = request?.let { app.store.savedRequest(it) }
            val binding = if (taskId > 0) app.store.taskPosting(taskId) else null
            val eligible = setOf("FAILED", "NO_BILL", "CANCELLED", "DUPLICATE")
            checkInput(taskId == 0L || id == 0L, "补录只能新增账单")
            fun finish(savedId: Long, uid: String): JSONObject {
                val saved = app.store.get(savedId)?.takeIf { it.uid == uid }
                    ?: throw InvalidInput("账单已不存在，请刷新后重试")
                if (taskId > 0) {
                    try {
                        synchronized(app.tasks) {
                            val status = app.tasks.status(taskId)
                            val linked = app.tasks.recordId(taskId)
                            if (status == "SUCCEEDED") {
                                check(linked == savedId)
                            } else {
                                check(status in eligible && linked == null)
                                app.tasks.image(taskId)?.let { app.store.attachScreenshot(savedId, it) }
                                check(app.tasks.update(taskId, "SUCCEEDED", "已手动补录账单", savedId))
                            }
                        }
                    } catch (_: Exception) {
                        app.changed()
                        return failure("账单已入账，识别记录更新失败，请重试补全关联")
                    }
                }
                app.changed()
                activity.shareRecordConfirmed(savedId, input.optLong("shareTaskId"))
                val scene = if (categoryOnce) saved.sceneKey()?.let { key ->
                    JSONObject().put("id", savedId).put("uid", uid).put("merchantKey", key)
                        .put("merchant", saved.bill.merchant).put("direction", saved.bill.direction?.name)
                        .put("category", saved.bill.category)
                } else null
                return JSONObject().put("ok", true).put("id", savedId).put("sceneRecord", scene ?: JSONObject.NULL)
            }
            if (receipt != null) {
                checkInput(binding == null || binding == receipt, "补录关联已变更，请核对账单")
                return@synchronized finish(receipt.first, receipt.second)
            }
            if (binding != null) {
                // 换号或重开后只修复第一次入账的任务，不能宣称本次编辑也已保存。
                if (app.tasks.status(taskId) in eligible) {
                    val repaired = finish(binding.first, binding.second)
                    if (!repaired.getBoolean("ok")) return@synchronized repaired
                }
                return@synchronized failure("该任务已补录，请打开原账单核对或修改")
            }
            if (taskId > 0) checkInput(app.tasks.status(taskId) in eligible && app.tasks.recordId(taskId) == null,
                "请等待识别完成，或重新打开识别记录")
            val original = if (id == 0L) null else (app.store.get(id)
                ?: throw InvalidInput("账单已不存在，请刷新后重试"))
            val merchant = MerchantNames.edited(original?.bill?.merchant, merchantInput)
            checkInput(original?.bill?.refund == null || original.state == RecordState.POSTED,
                "退款需先选择原账单，不能另记为一笔支出")
            val refund = original?.bill?.refund
            val validatedRefund = original != null && original.state == RecordState.POSTED && refund != null &&
                refund.originalAmountCents > 0 && refund.refundedCents in 0..refund.originalAmountCents &&
                original.bill.direction == Direction.EXPENSE &&
                original.bill.amountCents == refund.originalAmountCents - refund.refundedCents
            checkInput(cents > 0 || validatedRefund, "请输入大于零的有效金额")
            if (refund != null) {
                val existing = requireNotNull(original)
                checkInput(validatedRefund && cents == existing.bill.amountCents && direction == existing.bill.direction,
                    "退款后的实付金额由识别记录计算，请勿手动更改金额或收支方向")
                checkInput(merchant == existing.bill.merchant && occurredAt == existing.bill.occurredAt,
                    "退款账单保留原商户和交易时间，可修改分类和备注")
            }
            if (original?.requiresDuplicateConfirmation == true && !confirmed) {
                failure("这笔账单可能重复，请核对后确认保存").put("duplicateRequired", true)
            } else {
                val now = System.currentTimeMillis()
                val base = original ?: LedgerRecord(
                    capture = Capture(Source.MANUAL, "manual", "", now),
                    bill = ParsedBill(null, null, "", "其他", now, null, true, ""),
                    state = RecordState.POSTED)
                // 旧渠道标注仅随记录兼容保留，账户选择统一交给既有 accountUid 链路。
                val saved = app.store.saveWithRequest(base.copy(
                    bill = base.bill.copy(amountCents = cents, direction = direction,
                        merchant = merchant, category = category, occurredAt = occurredAt,
                        reliable = true, reason = "", timeExplicit = if(original!=null && occurredAt==base.bill.occurredAt)base.bill.timeExplicit else true),
                    note = note, tags = if(input.has("tags"))BillTags.decode(input.getJSONArray("tags").toString()) else base.tags,
                    requiresReimbursement=if(input.has("requiresReimbursement")) {
                        val value=input.get("requiresReimbursement");checkInput(value is Boolean,"报销属性无效");value as Boolean
                    } else base.requiresReimbursement),
                    selectedAccountUid=if(input.has("accountUid")&&!input.isNull("accountUid"))string(input,"accountUid",36) else null,
                    accountSelectionSpecified=input.has("accountUid"), intent=intent, request=request, taskId=taskId,
                    categoryOnce = categoryOnce)
                finish(saved.id, saved.uid)
            }
        }
        result.toString()
    } catch (error: InvalidInput) {
        failure(error.message ?: "账单数据无效").toString()
    } catch (_: JSONException) {
        failure("账单数据格式错误").toString()
    } catch (error: IllegalArgumentException) {
        failure(error.message ?: "账单数据无效").toString()
    } catch (_: Exception) {
        failure("保存失败，内容已保留，请重试").toString()
    }

    @JavascriptInterface
    fun refundCandidates(id: Long): String = try {
        checkInput(id in 1..MAX_SAFE_INTEGER, "账单编号无效")
        val candidates = JSONArray()
        app.store.refundCandidates(id).forEach { record ->
            candidates.put(JSONObject().put("id", record.id).put("merchant", record.bill.merchant)
                .put("occurredAt", record.bill.occurredAt).put("amountCents", record.bill.amountCents ?: JSONObject.NULL)
                .put("originalAmountCents", record.bill.refund?.originalAmountCents ?: record.bill.amountCents ?: JSONObject.NULL))
        }
        JSONObject().put("ok", true).put("candidates", candidates).toString()
    } catch (error: Exception) {
        failure(error.message ?: "无法读取原账单，请重试").toString()
    }

    @JavascriptInterface
    fun confirmNetRefund(id:Long,token:String,shareTaskId:Long):String = try {
        checkInput(id in 1..MAX_SAFE_INTEGER,"账单编号无效")
        val saved=app.store.confirmNetRefund(id,token)
        app.changed()
        activity.shareRecordConfirmed(saved.id,shareTaskId)
        JSONObject().put("ok",true).put("id",saved.id).toString()
    } catch (error:Exception) {
        failure(error.message ?: "按净额入账失败，请重新核对").toString()
    }

    @JavascriptInterface
    fun confirmRefund(pendingId: Long, targetId: Long): String = try {
        checkInput(pendingId in 1..MAX_SAFE_INTEGER && targetId in 1..MAX_SAFE_INTEGER, "账单编号无效")
        val saved = app.store.confirmRefund(pendingId, targetId)
        app.tasks.reassignRecord(pendingId, saved.record.id)
        app.changed()
        JSONObject().put("ok", true).put("id", saved.record.id).put("updated", saved.updated).toString()
    } catch (error: Exception) {
        failure(error.message ?: "退款关联失败，请重新核对原账单").toString()
    }

    @JavascriptInterface
    fun delete(id: Long): String = try {
        checkInput(id in 1..MAX_SAFE_INTEGER, "账单编号无效")
        synchronized(app.store) {
            checkInput(app.store.get(id) != null, "账单已不存在，请刷新后重试")
            checkInput(app.store.softDelete(id),"账单已不存在，请刷新后重试")
            app.changed()
        }
        val deletion=app.store.pendingDeletion()
        app.scope.launch {
            kotlinx.coroutines.delay(net.ankio.ledger.data.LedgerStore.UNDO_WINDOW_MS+150)
            val purged = app.store.purgeExpiredDeletes()
            if (purged.isNotEmpty()) {
                purged.forEach(app.tasks::deleteForRecord)
                app.changed()
            }
        }
        JSONObject().put("ok", true).put("id", id).put("expiresAt",deletion?.expiresAt?:0).toString()
    } catch (error: InvalidInput) {
        failure(error.message ?: "账单编号无效").toString()
    } catch (_: Exception) {
        failure("删除失败，请稍后重试").toString()
    }

    @JavascriptInterface
    fun undoDelete(id:Long):String = try {
        checkInput(id in 1..MAX_SAFE_INTEGER,"账单编号无效")
        checkInput(app.store.undoDelete(id),"撤销时间已过")
        app.changed();JSONObject().put("ok",true).toString()
    } catch(error:Exception) { failure(error.message?:"撤销失败，请重试").toString() }

    @JavascriptInterface
    fun deleteTask(id:Long):String=try {
        checkInput(id in 1..MAX_SAFE_INTEGER,"识别记录编号无效")
        checkInput(app.tasks.exists(id),"识别记录已不存在")
        checkInput(app.tasks.status(id) !in setOf("CAPTURING","RECOGNIZING"),"正在识别，请稍后再删除")
        app.tasks.delete(id);app.changed();JSONObject().put("ok",true).toString()
    } catch(error:Exception) { failure((error as? InvalidInput)?.message?:"删除失败，请重试").toString() }

    @JavascriptInterface
    fun saveAccount(json: String): String = try {
        checkInput(json.length <= MAX_INPUT_LENGTH, "账户数据过大")
        val input = JSONObject(json)
        listOf("isDefault","isWechatDefault","isAlipayDefault","includedInAssets").forEach { key ->
            if(input.has(key))checkInput(input.get(key) is Boolean,"默认账户设置无效")
        }
        val id = integer(input, "id", 0, MAX_SAFE_INTEGER)
        val enteredName = string(input, "name", 40).trim()
        val description = if (input.has("description")) string(input, "description", 80).trim() else ""
        val amount = string(input, "amount", 32).trim()
        checkInput(amount.isNotEmpty(), "请输入余额，可填 0")
        checkInput(Regex("-?\\d+(?:\\.\\d{1,2})?").matches(amount), "余额最多两位小数")
        val magnitude=Money.parseCents(amount.removePrefix("-"))
        val cents = magnitude?.let { if(amount.startsWith("-"))-it else it } ?: throw InvalidInput("账户余额无效或过大")
        val kind = string(input, "kind", 16)
        checkInput(kind in LedgerAccount.KINDS, "账户图标类型无效")
        val name=enteredName.ifBlank { AccountBanks.entries.firstOrNull { it.kind==kind }?.label ?: when(kind) {
            "bank"->"银行卡";"alipay"->"支付宝";"wechat"->"微信";"cash"->"现金";else->"其他账户"
        } }
        val type = when (string(input, "type", 16)) {
            "ASSET" -> AccountType.ASSET
            "LIABILITY" -> AccountType.LIABILITY
            else -> throw InvalidInput("请选择资产或负债")
        }
        // 旧调用只传目标金额。编辑表单另传打开时的账户标识和余额，按分判断是否主动校准。
        val expected = if (input.has("expectedAmountCents") || input.has("uid")) {
            integer(input, "expectedAmountCents", -Money.MAX_CENTS, Money.MAX_CENTS)
        } else null
        val saved = synchronized(app.store) {
            val db=app.store.writableDatabase;db.beginTransaction()
            try {
                val original = if (id == 0L) null else (app.store.getAccount(id)
                    ?: throw InvalidInput("账户已不存在，请刷新后重试"))
                val balance = if (expected == null) cents else {
                    val current = original ?: throw InvalidInput("账户编号无效")
                    checkInput(current.uid == string(input, "uid", 36), "账户已变更，请刷新后重试")
                    if (cents != expected && current.amountCents != expected) return@synchronized null
                    if (cents == expected) current.amountCents else cents
                }
                val account=app.store.saveAccount((original ?: LedgerAccount(name = name, amountCents = cents)).copy(
                    name = name, description = description, amountCents = balance, kind = kind, type = type,
                    includedInAssets=if(input.has("includedInAssets"))input.getBoolean("includedInAssets") else original?.includedInAssets?:true))
                if(input.has("isDefault")) {
                    if(input.getBoolean("isDefault"))app.store.setDefaultAccount(account.uid)
                }
                val channelDefaults=app.store.channelDefaultAccounts()
                listOf("wechat" to "isWechatDefault","alipay" to "isAlipayDefault").forEach { (channel,key) ->
                    if(input.has(key)) {
                        if(input.getBoolean(key))app.store.setChannelDefaultAccount(channel,account.uid)
                        else if(channelDefaults[channel]==account.uid)app.store.setChannelDefaultAccount(channel,null)
                    }
                }
                db.setTransactionSuccessful();account
            } finally { db.endTransaction() }
        }
        if (saved == null) {
            failure("账户余额已变动，请重新打开编辑并核对余额").put("balanceConflict", true).toString()
        } else {
            app.changed()
            JSONObject().put("ok", true).put("id", saved.id).toString()
        }
    } catch (error: InvalidInput) {
        failure(error.message ?: "账户数据无效").toString()
    } catch (_: JSONException) {
        failure("账户数据格式错误").toString()
    } catch (error: IllegalArgumentException) {
        failure(error.message?:"账户数据无效").toString()
    } catch (_: Exception) {
        failure("账户保存失败，内容已保留，请重试").toString()
    }

    @JavascriptInterface
    fun setDefaultAccount(uid:String):String = try {
        checkInput(uid.length==36,"账户标识无效")
        app.store.setDefaultAccount(uid);app.changed();JSONObject().put("ok",true).toString()
    } catch(error:Exception) { failure(error.message?:"默认账户设置失败").toString() }

    @JavascriptInterface
    fun setAccountPreference(channel:String,uid:String):String=try {
        checkInput(uid.isEmpty()||uid.length==36,"账户标识无效")
        synchronized(app.store) {
            when(channel) {
                "common"->app.store.setDefaultAccount(uid.takeIf { it.isNotEmpty() })
                "wechat","alipay"->app.store.setChannelDefaultAccount(channel,uid.takeIf { it.isNotEmpty() })
                else->throw InvalidInput("支付渠道无效")
            }
        }
        app.changed();JSONObject().put("ok",true).toString()
    }catch(error:Exception){failure(error.message?:"默认账户设置失败").toString()}

    @JavascriptInterface
    fun accountDetails(uid:String,month:String,filter:String,offset:Int):String=try {
        checkInput(uid.length==36,"账户标识无效")
        AccountDetailReadView(app.store).query(uid,month,filter,offset).put("ok",true).toString()
    }catch(error:Exception){failure(error.message?:"账户明细读取失败，请重试").toString()}

    private fun transferJson(value:AccountTransfer)=JSONObject().put("uid",value.uid).put("fromUid",value.fromUid)
        .put("toUid",value.toUid).put("amountCents",value.amountCents).put("occurredAt",value.occurredAt).put("note",value.note)

    @JavascriptInterface
    fun transferDetails(uid:String):String=try {
        checkInput(uid.length==36,"转账标识无效")
        JSONObject().put("ok",true).put("transfer",transferJson(requireNotNull(AccountTransfers(app.store).get(uid)){"转账记录已不存在"})).toString()
    }catch(error:Exception){failure(error.message?:"转账读取失败").toString()}

    @JavascriptInterface
    fun saveTransfer(json:String):String=try {
        checkInput(json.length<=MAX_INPUT_LENGTH,"转账数据过大")
        val input=JSONObject(json)
        val cents=Money.parseCents(string(input,"amount",32).trim())?:throw InvalidInput("请输入有效转账金额，最多两位小数")
        val value=AccountTransfer(uid=if(input.isNull("uid"))java.util.UUID.randomUUID().toString() else string(input,"uid",36),
            fromUid=string(input,"fromUid",36),toUid=string(input,"toUid",36),amountCents=cents,
            occurredAt=integer(input,"occurredAt",1,MAX_TIME),note=string(input,"note",500).trim())
        val saved=AccountTransfers(app.store).save(value);app.changed()
        JSONObject().put("ok",true).put("transfer",transferJson(saved)).toString()
    }catch(error:Exception){failure(error.message?:"转账保存失败，内容已保留").toString()}

    @JavascriptInterface
    fun deleteTransfer(uid:String):String=try {
        checkInput(uid.length==36,"转账标识无效")
        AccountTransfers(app.store).delete(uid);app.changed();JSONObject().put("ok",true).toString()
    }catch(error:Exception){failure(error.message?:"转账删除失败").toString()}

    @JavascriptInterface
    fun deleteAccount(id: Long): String = try {
        checkInput(id in 1..MAX_SAFE_INTEGER, "账户编号无效")
        synchronized(app.store) {
            checkInput(app.store.getAccount(id) != null, "账户已不存在，请刷新后重试")
            app.store.deleteAccount(id)
        }
        app.changed()
        JSONObject().put("ok", true).put("id", id).toString()
    } catch (error: InvalidInput) {
        failure(error.message ?: "账户编号无效").toString()
    } catch (error: IllegalArgumentException) {
        failure(error.message ?: "账户删除失败").toString()
    } catch (_: Exception) {
        failure("账户删除失败，请稍后重试").toString()
    }

    /** 分类上移/下移一格；一级与二级都支持，到头时 moved=false。 */
    @JavascriptInterface
    fun moveCategory(direction: String, path: String, delta: Int): String = try {
        val moved = app.store.moveCategory(Direction.valueOf(direction.uppercase()), path, delta)
        if (moved) app.changed()
        JSONObject().put("ok", true).put("moved", moved)
            .put("edge", !moved).toString()
    } catch (error: Exception) {
        JSONObject().put("ok", false).put("error", error.message ?: "排序保存失败").toString()
    }

    /** 恢复当前方向一级和全部二级分类的默认顺序。 */
    @JavascriptInterface
    fun resetCategoryOrder(direction: String): String = try {
        app.store.resetCategoryOrder(Direction.valueOf(direction.uppercase()))
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        JSONObject().put("ok", false).put("error", error.message ?: "恢复顺序失败").toString()
    }

    /** 拖拽结束后一次性保存同层级顺序；parent 为空表示一级分类。 */
    @JavascriptInterface
    fun saveCategoryOrder(direction: String, parent: String, pathsJson: String): String = try {
        val array = JSONArray(pathsJson)
        val paths = buildList { for (index in 0 until array.length()) add(array.getString(index)) }
        checkInput(paths.isNotEmpty(), "顺序数据无效")
        val saved = app.store.saveCategoryOrder(
            Direction.valueOf(direction.uppercase()), parent.ifBlank { null }, paths)
        checkInput(saved, "分类顺序已变化，请刷新后重试")
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: InvalidInput) {
        failure(error.message ?: "顺序保存失败").toString()
    } catch (error: Exception) {
        JSONObject().put("ok", false).put("error", error.message ?: "顺序保存失败").toString()
    }

    /** 封存 / 恢复某个分类：只影响选择器，历史账单的分类文本不改。 */
    @JavascriptInterface
    fun setCategoryDisabled(direction: String, path: String, disabled: Boolean): String = try {
        app.store.setCategoryDisabled(Direction.valueOf(direction.uppercase()), path, disabled)
        // 让 revison 变化，下一次快照才会重新下发分类树（否则 unchanged 短路会把旧树带回来）。
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        JSONObject().put("ok", false).put("error", error.message ?: "分类状态保存失败").toString()
    }

    @JavascriptInterface
    fun addCategory(name: String, direction: String, parent: String): String = try {
        val category = categoryInput(name, direction, parent)
        checkInput(app.store.addCategory(category), "分类已存在")
        app.changed()
        JSONObject().put("ok", true).put("added", true).toString()
    } catch (error: InvalidInput) {
        failure(error.message ?: "分类数据无效").toString()
    } catch (error: IllegalArgumentException) {
        failure(error.message ?: "分类名称无效").toString()
    } catch (_: Exception) {
        failure("分类保存失败，请重试").toString()
    }

    @JavascriptInterface
    fun editCategory(path: String, direction: String, name: String, icon: String): String = try {
        val input = categoryInput(name.ifEmpty { path.substringAfterLast('/') }, direction, "")
        app.store.editCategory(input.direction, path, input.name.takeIf { name.isNotEmpty() }, icon.ifEmpty { null })
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: IllegalArgumentException) {
        failure(error.message ?: "分类名称无效").toString()
    } catch (_: Exception) {
        failure("分类保存失败，请重试").toString()
    }

    @JavascriptInterface
    fun previewChange(requestJson: String): String = app.store.categoryOperations.previewChange(requestJson)

    @JavascriptInterface
    fun previewBills(filterJson: String): String = app.store.categoryOperations.previewBills(filterJson)

    @JavascriptInterface
    fun deleteBlockers(keyJson: String): String = app.store.categoryOperations.deleteBlockers(keyJson)

    @JavascriptInterface
    fun applyChange(confirmJson: String): String {
        val response = app.store.categoryOperations.applyChange(confirmJson)
        if (JSONObject(response).optBoolean("ok")) app.changed()
        return response
    }

    @JavascriptInterface
    fun deleteCategory(name: String, direction: String, parent: String): String =
        failure("请先预览分类引用，再确认删除").toString()

    private fun categoryInput(name: String, direction: String, parent: String): CustomCategory {
        checkInput(name.length <= 40 && name.isNotBlank(), "分类名称需为 1 至 40 个字符")
        val parsed = when (direction) {
            "expense" -> Direction.EXPENSE
            "income" -> Direction.INCOME
            else -> throw InvalidInput("分类收支类型无效")
        }
        // 空字符串表示一级；非空时必须是一个已有的上级名称。
        val trimmedParent = parent.trim().ifEmpty { null }
        checkInput(trimmedParent == null || trimmedParent.length <= 40, "上级分类无效")
        return CustomCategory(name.trim(), parsed, trimmedParent)
    }

    @JavascriptInterface
    fun importImage() = onMain { activity.importImage() }

    @JavascriptInterface
    fun setChannel(key: String, enabled: Boolean) {
        if (ChannelSettings.Channel.entries.none { it.key == key }) return
        onMain { activity.changeChannel(key, enabled) }
    }
    @JavascriptInterface
    fun configureWechatAuto()=onMain { activity.configureWechatAuto() }

    @JavascriptInterface
    fun setAutoApplication(packageName:String,enabled:Boolean):String = try {
        checkInput(PaymentApps.entries.any { it.packageName==packageName },"暂不支持此应用")
        checkInput(!enabled || runCatching { activity.packageManager.getApplicationInfo(packageName,0) }.isSuccess,"请先安装此应用")
        app.channels.setAutoPackage(packageName,enabled)
        if(!enabled)app.captureQueue.cancelAutomatic(packageName)
        onMain {
            if(app.channels.selectedAutoPackages().isEmpty()) {
                app.channels.setAutomaticEnabled(false)
                net.ankio.ledger.capture.ScreenCaptureService.current?.cancelAutomaticRecognition()
                if(!app.channels.captureEnabled())net.ankio.ledger.capture.CaptureRuntime.stopSafely()
            }
            net.ankio.ledger.capture.ScreenCaptureService.current?.checkPaymentPages()
            app.changed()
        }
        JSONObject().put("ok",true).toString()
    } catch(e:Exception) { failure(e.message?:"无法修改应用选择").toString() }

    /** An individual switch only commits its application after the shared setup completes. */
    @JavascriptInterface
    fun setPaymentApplication(packageName:String,enabled:Boolean)=onMain {
        if(packageName !in setOf("com.tencent.mm","com.eg.android.AlipayGphone"))return@onMain
        if(enabled) {
            if(runCatching { activity.packageManager.getApplicationInfo(packageName,0) }.isFailure) { activity.message("请先安装对应的支付应用");return@onMain }
            activity.permissionSetup.startAutomatic(packageName)
        } else {
            val name=if(packageName=="com.tencent.mm")"微信" else "支付宝"
            MintDialog.confirm(activity,"关闭${name}自动识别？","将停止${name}支付成功页自动记账，其他应用与摇一摇的设置保留。","关闭自动识别") {
                app.channels.setAutoPackage(packageName,false);app.captureQueue.cancelAutomatic(packageName)
                if(app.channels.selectedAutoPackages().isEmpty())app.channels.setAutomaticEnabled(false)
                net.ankio.ledger.capture.ScreenCaptureService.current?.checkPaymentPages()
                if(!app.channels.captureEnabled())net.ankio.ledger.capture.CaptureRuntime.stopSafely()
                app.changed()
            }
        }
    }

    @JavascriptInterface
    fun setPaymentDefaultCategory(packageName:String,category:String):String = try {
        checkInput(packageName in setOf(PaymentApps.WECHAT,PaymentApps.ALIPAY),"不支持的支付应用")
        app.store.guardedWrite {
            checkInput(category.isEmpty() || category in app.store.topLevelCategoryNames(Direction.EXPENSE),"请选择有效的支出类别")
            app.channels.setDefaultCategory(packageName,category.ifEmpty { null })
        }
        app.changed()
        JSONObject().put("ok",true).toString()
    } catch(e:Exception) { failure(e.message?:"无法保存默认类别").toString() }

    @JavascriptInterface
    fun repairCapture()=onMain { activity.repairCapture() }

    @JavascriptInterface
    fun setNotificationAuto(enabled: Boolean) = onMain {
        if (enabled && !app.channels.notificationListenerPermitted()) {
            val sheet = MintDialog(activity, "开启支付通知自动记账？", "无需无障碍，待机零耗电")
            sheet.content.addView(
                sheet.text(
                    "仅解析微信支付、支付宝、云闪付及主流银行 App 的支付通知以提取金额与商户，不读取普通聊天内容，数据完全留在本机。\n\n" +
                        "请在系统设置中允许「拾账 · 支付通知记账」的通知使用权。\n" +
                        "若开关显示为灰色受限（Android 13–16 侧载常见），请先点击下方「应用信息（允许受限设置）」，在右上角菜单开启「允许受限设置」后再返回打开。",
                    14,
                    MintDialog.MUTED,
                )
            )
            sheet.action("前往开启通知使用权", true) {
                sheet.dismiss()
                app.channels.setNotificationAutoEnabled(true)
                app.changed()
                activity.openNotificationAccessSettings()
            }
            sheet.action("应用信息（允许受限设置）") {
                sheet.dismiss()
                app.channels.setNotificationAutoEnabled(true)
                app.changed()
                activity.openAppDetailsSettings()
            }
            sheet.action("取消") { sheet.dismiss() }
            sheet.show()
        } else {
            app.channels.setNotificationAutoEnabled(enabled)
            if (enabled) {
                net.ankio.ledger.capture.PaymentNotificationListenerService.requestRebindIfPermitted(app)
                net.ankio.ledger.capture.ScreenshotContentObserver.sync(app)
                activity.message("已开启支付通知自动记账")
            } else {
                net.ankio.ledger.capture.ScreenshotContentObserver.sync(app)
                activity.message("已关闭支付通知自动记账")
            }
            app.changed()
        }
    }

    @JavascriptInterface
    fun openNotificationAccessSettings() = onMain { activity.openNotificationAccessSettings() }

    @JavascriptInterface
    fun rebindNotificationAuto() = onMain { activity.rebindNotificationAuto() }

    @JavascriptInterface
    fun openAppDetailsSettings() = onMain { activity.openAppDetailsSettings() }

    @JavascriptInterface
    fun setScreenshotWatch(enabled: Boolean) = onMain {
        if (enabled && !app.channels.mediaImagesPermitted()) {
            MintDialog.confirm(
                activity,
                "开启截屏自动记账？",
                "无需无障碍权限，不挂常驻后台服务。支付后使用系统三指下滑或按键截屏，拾账将由系统按需唤醒，在本地识别单笔支付账单并保留凭证与商户图标；普通聊天/网页截屏与密码页会静默跳过，不上传任何图片。\n\nAndroid 14+ 系统请在权限弹窗中选择「全部允许」，以便感知新生成的截屏。",
                "授予图片权限",
            ) {
                app.channels.setScreenshotWatchEnabled(true)
                app.changed()
                activity.requestMediaImagesPermission()
            }
        } else {
            app.channels.setScreenshotWatchEnabled(enabled)
            if (enabled) {
                val ready = net.ankio.ledger.capture.ScreenshotCaptureScheduler.sync(app, resetBaseline = true)
                if (ready) {
                    activity.message("已开启截屏自动记账：支付后系统截屏即可自动识图")
                } else {
                    activity.message("截屏触发器暂未注册成功，请稍后点状态重试")
                }
            } else {
                net.ankio.ledger.capture.ScreenshotCaptureScheduler.cancel(app)
                net.ankio.ledger.capture.ScreenshotContentObserver.unregister(app)
                activity.message("已关闭截屏自动记账")
            }
            app.changed()
        }
    }

    @JavascriptInterface
    fun requestMediaImagesPermission() = onMain { activity.requestMediaImagesPermission() }

    @JavascriptInterface
    fun openAssistantSettings() = onMain { activity.openAssistantSettings() }

    @JavascriptInterface
    fun disableLegacyAccessibility() = onMain { activity.disableLegacyAccessibility() }

    @JavascriptInterface
    fun requestAddQuickCaptureTile() = onMain { activity.requestAddQuickCaptureTile() }

    @JavascriptInterface
    fun setAutomaticEnabled(enabled:Boolean)=onMain {
        if(enabled) {
            if(app.channels.selectedAutoPackages().isEmpty()) { activity.message("请先选择至少一个允许自动识别的应用");return@onMain }
            activity.permissionSetup.startAutomatic()
        } else MintDialog.confirm(activity,"暂停自动识别？","将停止所选应用的支付页面自动识别。摇一摇补录及已有账单会保留。","暂停自动识别") {
            app.channels.setAutomaticEnabled(false)
            net.ankio.ledger.capture.ScreenCaptureService.current?.cancelAutomaticRecognition()
            if(app.channels.captureEnabled())runCatching { net.ankio.ledger.capture.CaptureRuntime.refreshHealth() }
            else net.ankio.ledger.capture.CaptureRuntime.stopSafely()
            app.changed()
        }
    }

    @JavascriptInterface
    fun setScreenshotRetention(days:Int):String = try {
        checkInput(days in setOf(7,30,90,0),"截图保留期限无效")
        val stats = app.store.setScreenshotRetentionDays(days)
        JSONObject().put("ok",true).put("storage",stats).toString()
    } catch(_:Exception) { failure("无法更新截图保留设置").toString() }

    @JavascriptInterface
    fun backup(action: String) {
        when (action) {
            "migration" -> onMain { activity.openMigrationWizard() }
            "export" -> onMain { activity.exportBackup() }
            "restore" -> onMain { activity.restoreBackup() }
        }
    }

    @JavascriptInterface
    fun openBackupMigration(requestId: String) = onMain { activity.openBackupMigration(requestId) }

    @JavascriptInterface
    fun discoverBackupMigration(requestId: String) = onMain { activity.discoverBackupMigration(requestId) }

    @JavascriptInterface
    fun selectBackupMigrationCandidate(requestId: String, discoveryRequestId: String, candidateId: String) =
        onMain { activity.selectBackupMigrationCandidate(requestId, discoveryRequestId, candidateId) }

    @JavascriptInterface
    fun openBackupRestore(requestId: String) = onMain { activity.restoreBackup(requestId) }

    @JavascriptInterface
    fun cancelBackupRequest(requestId: String) = onMain { activity.cancelBackupRequest(requestId) }

    // ---- 云端备份 ----

    /** 云备份配置与内存状态；密码只回传“是否已保存”，明文永不进入页面。 */
    private fun cloudBackupSnapshot(): JSONObject {
        val config = app.cloudBackupSettings.config()
        return JSONObject()
            .put("type", config.type.name)
            .put("webdav", JSONObject()
                .put("url", config.webdav.url)
                .put("username", config.webdav.username)
                .put("remoteDir", config.webdav.remoteDir)
                .put("hasSecret", config.webdav.hasSecret)
                .put("secretBroken", app.cloudBackupSettings.webDavSecretBroken()))
            .put("s3", JSONObject()
                .put("endpoint", config.s3.endpoint)
                .put("region", config.s3.region)
                .put("bucket", config.s3.bucket)
                .put("accessKey", config.s3.accessKey)
                .put("prefix", config.s3.prefix)
                .put("pathStyle", config.s3.pathStyle)
                .put("hasSecret", config.s3.hasSecret)
                .put("secretBroken", app.cloudBackupSettings.s3SecretBroken()))
            .put("ready", config.ready())
            .put("lastBackupAt", config.lastBackupAt)
            .put("lastBackupName", config.lastBackupName)
            .put("autoSchedule", config.autoSchedule)
            .put("wifiOnly", config.wifiOnly)
            .put("remindDays", config.remindDays)
            .put("lastAutoAt", config.lastAutoAt)
            .put("lastAutoResult", config.lastAutoResult)
            .put("staleBackup", config.remindDays > 0 && (config.lastBackupAt == 0L ||
                System.currentTimeMillis() - config.lastBackupAt >= config.remindDays * 86_400_000L))
            .put("daysSinceBackup", if (config.lastBackupAt > 0L) ((System.currentTimeMillis() - config.lastBackupAt) / 86_400_000L).coerceAtLeast(0L) else -1L)
            .put("busy", app.cloudBackupBusy)
            .put("message", app.cloudBackupMessage)
            .put("testing", app.cloudBackupTesting)
            .put("testResult", app.cloudBackupTestResult)
            .put("files", JSONArray().apply {
                app.cloudBackupFiles.forEach { file ->
                    put(JSONObject().put("name", file.name).put("size", file.size).put("modifiedAt", file.modifiedAt))
                }
            })
    }

    @JavascriptInterface
    fun saveCloudBackup(json: String): String = try {
        checkInput(json.length <= 4096, "配置过大")
        val input = JSONObject(json)
        when (input.optString("type")) {
            "WEBDAV" -> {
                val url = input.optString("url").trim()
                checkInput(url.isNotBlank(), "请填写 WebDAV 地址")
                val parsed = runCatching { java.net.URL(url) }.getOrNull()
                checkInput(parsed != null && parsed.protocol in setOf("http", "https"), "WebDAV 地址需以 http:// 或 https:// 开头")
                app.cloudBackupSettings.saveWebDav(url, input.optString("username"), input.optString("remoteDir"), input.optString("secret"))
            }
            "S3" -> {
                val endpoint = input.optString("endpoint").trim()
                checkInput(endpoint.isNotBlank(), "请填写 S3 服务地址")
                val parsed = runCatching { java.net.URL(endpoint) }.getOrNull()
                checkInput(parsed != null && parsed.protocol in setOf("http", "https"), "S3 服务地址需以 http:// 或 https:// 开头")
                checkInput(input.optString("bucket").isNotBlank(), "请填写存储桶")
                checkInput(input.optString("accessKey").isNotBlank(), "请填写 Access Key")
                checkInput(app.cloudBackupSettings.s3Secret() != null || input.optString("secret").isNotBlank(), "请填写 Secret Key")
                app.cloudBackupSettings.saveS3(endpoint, input.optString("region"), input.optString("bucket"),
                    input.optString("accessKey"), input.optString("prefix"), input.optBoolean("pathStyle", true), input.optString("secret"))
            }
            else -> throw InvalidInput("请选择备份类型")
        }
        net.ankio.ledger.backup.AutoBackupScheduler.sync(activity, app.cloudBackupSettings.config())
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "云备份设置保存失败").toString()
    }

    /** 云备份操作在后台执行。恢复入口只引导选择本地原 ZIP。 */
    @JavascriptInterface
    fun cloudBackupAction(action: String, name: String): String = try {
        if (action == "restore") {
            onMain { activity.showCloudMigrationGuide() }
            throw InvalidInput(CLOUD_MIGRATION_GUIDE)
        }
        checkInput(!app.cloudBackupBusy, "正在处理，请稍候")
        checkInput(app.cloudBackupSettings.config().ready(), "请先填写并保存云备份设置")
        when (action) {
            "test" -> {
                app.cloudBackupTesting = true; app.cloudBackupTestResult = ""; app.changed()
                app.scope.launch {
                    app.cloudBackupTestResult = runCatching { app.cloudBackup.check() }
                        .fold({ "连接成功" }, { it.message ?: "连接失败" })
                    app.cloudBackupTesting = false; app.changed()
                }
            }
            "list" -> runCloudAction {
                val files = app.cloudBackup.list()
                app.cloudBackupFiles = files
                if (files.isEmpty()) "云端还没有备份" else "找到 ${files.size} 份备份"
            }
            "backup" -> runCloudAction {
                val saved = app.cloudBackup.backup()
                app.cloudBackupFiles = app.cloudBackup.list()
                "已备份到云端：$saved"
            }
            "delete" -> {
                checkInput(name.endsWith(".zip"), "备份文件无效")
                runCloudAction {
                    app.cloudBackup.delete(name)
                    app.cloudBackupFiles = app.cloudBackup.list()
                    "已删除 $name"
                }
            }
            else -> throw InvalidInput("未知操作")
        }
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "云备份操作失败").toString()
    }

    /** 统一维护忙碌状态；失败也把原因写回页面，不用让用户猜。 */
    private fun runCloudAction(block: suspend () -> String) {
        app.cloudBackupBusy = true; app.cloudBackupMessage = ""; app.changed()
        app.scope.launch {
            val message = try { block() } catch (error: Exception) { error.message ?: "操作失败，请重试" }
            app.cloudBackupBusy = false
            app.cloudBackupMessage = message
            app.changed()
        }
    }

    @JavascriptInterface
    fun about() = onMain { activity.showAbout() }

    @JavascriptInterface
    fun aboutFrom(json:String) = withPageOrigin(json) { bounds,radius -> activity.showAbout(bounds,radius) }

    /** Only finite geometry inside the visible WebView may influence a native surface. */
    private fun withPageOrigin(json:String,open:(android.graphics.RectF,Float?)->Unit) {
        if(json.length>1024)return
        val bounds=runCatching { JSONObject(json) }.getOrNull()?:return
        onMain {
            val viewport=bounds.optDouble("viewportWidth",0.0).toFloat()
            if(!viewport.isFinite() || viewport<=0)return@onMain
            if(activity.webView.width<=0 || activity.webView.height<=0)return@onMain
            val scale=activity.webView.width/viewport
            val location=IntArray(2);activity.webView.getLocationOnScreen(location)
            val x=bounds.optDouble("left",Double.NaN).toFloat()*scale
            val y=bounds.optDouble("top",Double.NaN).toFloat()*scale
            val w=bounds.optDouble("width",Double.NaN).toFloat()*scale
            val h=bounds.optDouble("height",Double.NaN).toFloat()*scale
            if(!listOf(x,y,w,h).all { it.isFinite() } || x<0 || y<0 || w<=0 || h<=0 || x+w>activity.webView.width+1 || y+h>activity.webView.height+1)return@onMain
            val radius=if(bounds.has("radius"))bounds.optDouble("radius",Double.NaN).toFloat()*scale else null
            if(radius!=null && (!radius.isFinite() || radius<0))return@onMain
            open(android.graphics.RectF(x+location[0],y+location[1],x+w+location[0],y+h+location[1]),radius?.coerceAtMost(minOf(w,h)/2f))
        }
    }

    @JavascriptInterface
    fun openPopupEditor() = onMain { activity.openPopupEditor() }

    @JavascriptInterface
    fun previewSavedPopup() = onMain { activity.previewSavedPopup() }

    @JavascriptInterface
    fun privacy() = onMain { activity.privacy() }

    @JavascriptInterface
    fun privacyFrom(json:String) = withPageOrigin(json) { bounds,radius -> activity.privacy(bounds,radius) }

    @JavascriptInterface
    fun openDiagnostics() = onMain { activity.showDiagnostics() }

    @JavascriptInterface
    fun shakeStatus()=onMain { activity.showShakeStatus() }

    /** Technical metadata only; no bill text, images or model credentials. */
    @JavascriptInterface
    fun captureDiagnostics():String=net.ankio.ledger.data.RecognitionDiagnostics.permissions(app).toString()


    @JavascriptInterface
    fun setupAction(action:String) { if(action in setOf("open","check","close","restricted","back","skip","view:battery","view:autostart","view:task_lock","reset:autostart","reset:task_lock","open:accessibility","open:battery_oem","open:battery","open:task_lock","open:autostart"))onMain { activity.permissionSetup.action(action) } }

    @JavascriptInterface
    fun setupDefaultCategory(category:String)=onMain { activity.permissionSetup.selectCategory(category) }

    @JavascriptInterface
    fun revokeChannel(key: String) = onMain { activity.revokeChannel(key) }

    @JavascriptInterface
    fun remember(json: String) {
        if (json.length > 65_536) return
        try {
            val validated = JSONObject(json).toString()
            onMain { activity.rememberPage(validated) }
        } catch (_: JSONException) {
            // A malformed transient page state must not replace the last valid draft.
        }
    }

    private fun onMain(action: () -> Unit) {
        activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) action() }
    }

    private fun string(input: JSONObject, key: String, maxLength: Int): String {
        val value = input.get(key) as? String ?: throw InvalidInput("字段格式错误：$key")
        checkInput(value.length <= maxLength, "字段过长：$key")
        return value
    }

    private fun integer(input: JSONObject, key: String, minimum: Long, maximum: Long): Long {
        val value = input.get(key)
        checkInput(value is Int || value is Long, "字段必须是整数：$key")
        return (value as Number).toLong().also {
            checkInput(it in minimum..maximum, "字段超出范围：$key")
        }
    }

    // ---- 账本助手 ----

    /** 助手配置、会话列表与运行状态；服务凭据只给掩码状态。 */
    @JavascriptInterface
    fun assistantSnapshot(): String = JSONObject().apply {
        val shared = app.visionSettings
        val (config, service) = synchronized(shared) {
            val svc = shared.config()
            app.assistant.settings.resolvedConfig(svc) to svc
        }
        val sameAddress = service.baseUrl.isNotBlank() && config.consentBaseUrl == service.baseUrl
        val chat = app.assistant.settings.allowsChat(config, service)
        put("enabled", config.enabled)
        put("assistantEnabled", config.enabled)
        put("policyRevision", config.policyRevision)
        put("canUseLocal", false)
        put("canUseChatModel", chat)
        put("canSendSummary", chat && config.summaryConsent)
        put("chatConsent", sameAddress && config.chatConsent)
        put("summaryConsent", sameAddress && config.summaryConsent)
        put("model", config.model)
        put("consentBaseUrl", config.consentBaseUrl)
        put("baseUrl", service.baseUrl)
        put("provider", service.provider)
        put("aiEnabled", service.enabled)
        put("hasApiKey", service.hasApiKey)
        // 凭据解密只发生在实际请求路径，页面快照不读 Key。
        put("allowed", chat && config.summaryConsent)
        put("runningSession", app.assistant.runningSession ?: JSONObject.NULL)
        put("historyLimit", net.ankio.ledger.assistant.MAX_HISTORY_TURNS)
        put("progress", app.assistant.progressSnapshot() ?: JSONObject.NULL)
        put("testing", app.assistantTesting)
        put("testResult", app.assistantTestResult)
        put("sessions", org.json.JSONArray(app.assistant.sessions.sessions()))
    }.toString()

    /** 单个会话全文，含历史卡片快照；断网也能读。 */
    @JavascriptInterface
    fun assistantSession(id: String): String = try {
        app.assistant.sessionForPage(id)?.toString() ?: failure("会话不存在").toString()
    } catch (error: Exception) {
        failure(error.message ?: "会话读取失败").toString()
    }

    @JavascriptInterface
    fun assistantNew(): String = try {
        JSONObject().put("ok", true).put("session", app.assistant.sessions.create()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "新建会话失败").toString()
    }

    /** 明细沿用报告的筛选条件，不能退化成按月份和关键词搜索。 */
    @JavascriptInterface
    fun assistantReportRecords(detail: String, grouped: Boolean, category: String, beforeAt: Long, beforeId: Long): String = try {
        checkInput(detail.length <= 8192 && category.length <= 1024, "报告筛选无效")
        app.assistant.reportRecords(JSONObject(detail), category.takeIf { grouped }, beforeAt, beforeId).toString()
    } catch (error: Exception) {
        if (error is IllegalArgumentException && error.message == "账本已更新，请重新分析") {
            failure("账本已更新，请重新分析").put("stale", true).toString()
        } else failure("明细读取失败，请重试").toString()
    }

    private data class StatisticsAnalysis(val id: String, val revision: String)
    private var statisticsAnalysis: StatisticsAnalysis? = null

    @JavascriptInterface
    fun assistantLocalSuggestions(json: String): String = try {
        checkInput(json.length <= 4096, "统计范围无效")
        val input = JSONObject(json)
        val revision = currentStatisticsRevision()
        require(input.opt("revision") == revision.token)
        val result = app.assistant.localSuggestions(input.put("revision", revision.appRevision.toString()))
        check(statisticsRevision() == revision.token)
        result.put("revision", revision.token).toString()
    } catch (_: Exception) {
        failure("本地建议暂不可用").toString()
    }

    @JavascriptInterface
    @Synchronized
    fun assistantAnalyze(json: String): String = try {
        checkInput(json.length <= 4096, "统计范围无效")
        val input = JSONObject(json)
        val revision = currentStatisticsRevision()
        require(input.opt("revision") == revision.token)
        val id = app.assistant.analyze(input.put("revision", revision.appRevision.toString()))
        if (id == null) {
            failure("解读不可用").toString()
        } else {
            statisticsAnalysis = StatisticsAnalysis(id, revision.token)
            if (statisticsRevision() == revision.token) {
                JSONObject().put("ok", true).put("id", id).toString()
            } else {
                assistantCancelAnalysis(id)
                failure("解读已过期").toString()
            }
        }
    } catch (_: Exception) {
        failure("解读不可用").toString()
    }

    @JavascriptInterface
    @Synchronized
    fun assistantAnalysisResult(id: String): String {
        val analysis = statisticsAnalysis?.takeIf { it.id == id } ?: return failure("解读已过期").toString()
        if (statisticsRevision() != analysis.revision) {
            assistantCancelAnalysis(id)
            return failure("解读已过期").toString()
        }
        val result = app.assistant.analysisResult(id)
        if (statisticsRevision() != analysis.revision) {
            assistantCancelAnalysis(id)
            return failure("解读已过期").toString()
        }
        if (result?.optBoolean("pending") != true) statisticsAnalysis = null
        return (result ?: failure("解读已过期")).toString()
    }

    @JavascriptInterface
    @Synchronized
    fun assistantCancelAnalysis(id: String) {
        if (statisticsAnalysis?.id == id) statisticsAnalysis = null
        app.assistant.cancelAnalysis(id)
    }

    @JavascriptInterface
    fun assistantAsk(sessionId: String, question: String): String = try {
        checkInput(question.length <= 1000, "问题过长")
        val error = app.assistant.ask(sessionId, question)
        if (error == null) JSONObject().put("ok", true).toString()
        else failure(error).toString()
    } catch (error: Exception) {
        failure(error.message ?: "发送失败").toString()
    }

    @JavascriptInterface
    fun assistantChoose(sessionId: String, field: String, value: String): String = try {
        checkInput(value.length <= 100, "选择内容过长")
        val error = app.assistant.choose(sessionId, field, value)
        if (error == null) JSONObject().put("ok", true).toString()
        else failure(error).toString()
    } catch (error: Exception) {
        failure(error.message ?: "选择失败").toString()
    }

    @JavascriptInterface
    fun assistantCancel(): String = try {
        app.assistant.cancel()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "取消失败").toString()
    }

    @JavascriptInterface
    fun assistantRename(id: String, title: String): String = try {
        val text = title.trim()
        checkInput(text.isNotEmpty(), "标题不能为空")
        checkInput(text.length <= 24, "标题最多 24 个字")
        if (app.assistant.sessions.rename(id, text)) JSONObject().put("ok", true).toString()
        else failure("会话不存在").toString()
    } catch (error: Exception) {
        failure(error.message ?: "改名失败").toString()
    }

    @JavascriptInterface
    fun assistantDelete(id: String): String = try {
        app.assistant.cancelSession(id)
        app.assistant.sessions.delete(id)
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "删除失败").toString()
    }

    @JavascriptInterface
    fun assistantClear(): String = try {
        app.assistant.cancel()
        app.assistant.sessions.clear()
        app.changed()
        JSONObject().put("ok", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "清空失败").toString()
    }

    /** 助手授权单独保存，服务地址、模型与 Key 统一复用「我的 → AI」。 */
    @JavascriptInterface
    fun saveAssistant(json: String): String = try {
        checkInput(json.length <= 4096, "配置过大")
        val input = JSONObject(json)
        val enabled = input.optBoolean("enabled", false)
        val consent = input.opt("chatConsent") == true
        val summaryConsent = input.opt("summaryConsent") == true
        val mode = when (input.optString("mode")) {
            "auto" -> net.ankio.ledger.assistant.AssistantMode.AUTO
            "local" -> net.ankio.ledger.assistant.AssistantMode.LOCAL_ONLY
            else -> throw IllegalArgumentException("请选择助手模式")
        }
        val shared = app.visionSettings
        val saved = synchronized(shared) {
            val service = shared.config()
            val settings = app.assistant.settings
            if (input.opt("baseUrl") != service.baseUrl || input.opt("policyRevision") != settings.config().policyRevision) {
                return@synchronized false
            }
            val model = settings.resolvedConfig(service).model
            if (enabled && consent) {
                checkInput(service.baseUrl.isNotBlank() && service.hasApiKey && model.isNotBlank(), "请先在「我的 → AI 中心」填写模型服务")
            }
            checkInput(!summaryConsent || consent, "发送统计摘要前请先授权对话")
            settings.save(enabled, consent, model, service.baseUrl, summaryConsent)
            settings.setMode(mode)
            true
        }
        if (saved) {
            app.assistant.cancel()
            app.changed()
            JSONObject().put("ok", true).toString()
        } else {
            failure("服务地址已变更，请核对新地址后重新同意").put("addressChanged", true).toString()
        }
    } catch (error: Exception) {
        failure(error.message ?: "助手设置保存失败").toString()
    }

    /** 连接测试与工具能力探针分开反馈；探针只用固定合成输入，不查询账本。 */
    @JavascriptInterface
    fun testAssistant(withTools: Boolean) = onMain { app.assistant.testService(withTools) }

    @JavascriptInterface
    fun setCategoryBudget(category: String, amount: String): String = try {
        val cents = if (amount.isBlank()) 0L else Money.parseCents(amount)
            ?.takeIf { it > 0 } ?: throw IllegalArgumentException("请输入大于零、最多两位小数的金额")
        app.store.guardedWrite { app.monthlyBudget.setCategoryLimit(category, cents) }
        app.changed()
        JSONObject().put("ok", true).put("categoryBudgets", app.monthlyBudget.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "分类预算保存失败").toString()
    }

    @JavascriptInterface
    fun setBudgetAlertThreshold(percent: Int): String = try {
        app.store.guardedWrite { app.monthlyBudget.setAlertThreshold(percent) }
        app.changed()
        JSONObject().put("ok", true).put("alertThreshold", app.monthlyBudget.alertThreshold()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "预警阈值保存失败").toString()
    }

    @JavascriptInterface
    fun settleReimbursements(json: String): String = try {
        checkInput(json.length <= 16_384, "请求过大")
        val input = JSONObject(json)
        val settle = input.optBoolean("settled", true)
        val arr = input.optJSONArray("uids") ?: JSONArray()
        val uids = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        checkInput(uids.isNotEmpty(), "请先选择要处理的报销账单")
        val count = app.store.guardedWrite {
            if (settle) app.reimbursements.settle(uids, input.optString("note", ""), input.optString("linkedIncomeUid", ""))
            else app.reimbursements.unsettle(uids)
        }
        app.changed()
        JSONObject().put("ok", true).put("count", count).put("reimbursementSettlements", app.reimbursements.settledMap()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "报销状态更新失败").toString()
    }

    @JavascriptInterface
    fun batchUpdateRecords(json: String): String = try {
        checkInput(json.length <= 16_384, "批量操作过大")
        val input = JSONObject(json)
        val action = input.optString("action")
        val idsArr = input.optJSONArray("ids") ?: JSONArray()
        val ids = (0 until idsArr.length()).mapNotNull { idsArr.optLong(it, 0L).takeIf { id -> id > 0L } }.distinct()
        checkInput(ids.isNotEmpty(), "请先选择账单")
        var updated = 0
        app.store.guardedWrite {
            for (id in ids) {
                val record = app.store.get(id) ?: continue
                when (action) {
                    "delete" -> {
                        app.store.delete(id)
                        updated++
                    }
                    "category" -> {
                        val category = input.optString("category").trim()
                        checkInput(category.isNotEmpty(), "请选择目标分类")
                        val targetDir = input.optString("direction").takeIf { it in setOf("EXPENSE", "INCOME") }
                        if (targetDir != null && record.bill.direction?.name != targetDir) continue
                        app.store.saveEdited(record.copy(bill = record.bill.copy(category = category)))
                        updated++
                    }
                    "account" -> {
                        val accountUid = input.optString("accountUid").trim().ifBlank { null }
                        app.store.saveEdited(record, selectedAccountUid = accountUid, accountSelectionSpecified = true)
                        updated++
                    }
                    "reimbursement" -> {
                        val required = input.optBoolean("requiresReimbursement", true)
                        app.store.saveEdited(record.copy(requiresReimbursement = required))
                        updated++
                    }
                    else -> throw InvalidInput("不支持的批量操作")
                }
            }
        }
        app.changed()
        JSONObject().put("ok", true).put("updated", updated).toString()
    } catch (error: Exception) {
        failure(error.message ?: "批量操作失败").toString()
    }

    @JavascriptInterface
    fun saveRecurringBill(json: String): String = try {
        checkInput(json.length <= 4096, "规则数据过大")
        val rule = app.store.guardedWrite { app.recurringBills.save(JSONObject(json)) }
        app.changed()
        JSONObject().put("ok", true).put("id", rule.id).put("recurringBills", app.recurringBills.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "周期账单保存失败").toString()
    }

    @JavascriptInterface
    fun deleteRecurringBill(id: String): String = try {
        app.store.guardedWrite { app.recurringBills.delete(id) }
        app.changed()
        JSONObject().put("ok", true).put("recurringBills", app.recurringBills.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "周期账单删除失败").toString()
    }

    @JavascriptInterface
    fun postRecurringBill(id: String): String = try {
        val saved = app.store.guardedWrite { app.recurringBills.postNow(id, app.store) }
        app.changed()
        JSONObject().put("ok", true).put("recordId", saved.id).put("recurringBills", app.recurringBills.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "周期账单入账失败").toString()
    }

    @JavascriptInterface
    fun saveQuickTemplate(json: String): String = try {
        checkInput(json.length <= 2048, "模板过大")
        app.store.guardedWrite { app.quickTemplates.save(JSONObject(json)) }
        app.changed()
        JSONObject().put("ok", true).put("quickTemplates", app.quickTemplates.list()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "模板保存失败").toString()
    }

    @JavascriptInterface
    fun deleteQuickTemplate(id: String): String = try {
        app.store.guardedWrite { app.quickTemplates.delete(id) }
        app.changed()
        JSONObject().put("ok", true).put("quickTemplates", app.quickTemplates.list()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "模板删除失败").toString()
    }

    @JavascriptInterface
    fun saveCloudBackupSchedule(json: String): String = try {
        checkInput(json.length <= 1024, "配置过大")
        val input = JSONObject(json)
        app.cloudBackupSettings.saveSchedule(
            schedule = input.optString("autoSchedule", "OFF"),
            wifiOnly = input.optBoolean("wifiOnly", true),
            remindDays = input.optInt("remindDays", 7),
        )
        net.ankio.ledger.backup.AutoBackupScheduler.sync(activity, app.cloudBackupSettings.config())
        app.changed()
        JSONObject().put("ok", true).put("cloudBackup", cloudBackupSnapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "定时备份保存失败").toString()
    }

    @JavascriptInterface
    fun savePrivacyLock(json: String): String = try {
        checkInput(json.length <= 1024, "配置过大")
        val input = JSONObject(json)
        app.privacyLock.configure(
            enabled = input.optBoolean("enabled", false),
            useBiometric = input.optBoolean("useBiometric", true),
            hideInRecents = input.optBoolean("hideInRecents", false),
            newPin = input.optString("pin", ""),
        )
        activity.applyPrivacyWindowFlags()
        app.changed()
        JSONObject().put("ok", true).put("privacyLock", app.privacyLock.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "隐私锁设置失败").toString()
    }

    @JavascriptInterface
    fun saveAiTokenBudget(json: String): String = try {
        checkInput(json.length <= 1024, "配置过大")
        val input = JSONObject(json)
        app.tokenUsage.savePricingAndCap(
            inputPricePer1M = input.optDouble("inputPer1M", 0.0),
            outputPricePer1M = input.optDouble("outputPer1M", 0.0),
            monthlyTokenCap = input.optLong("monthlyCap", 0L),
            peakOffPeakEnabled = if (input.has("peakOffPeakEnabled")) input.optBoolean("peakOffPeakEnabled", true) else null,
        )
        app.changed()
        JSONObject().put("ok", true).put("tokenUsage", app.tokenUsage.snapshot()).toString()
    } catch (error: Exception) {
        failure(error.message ?: "Token 预算设置失败").toString()
    }

    @JavascriptInterface
    fun parseQuickEntry(sentence: String): String = try {
        val text = sentence.trim()
        checkInput(text.isNotEmpty() && text.length <= 300, "请输入要记账的一句话")
        val service = app.visionSettings.config()
        val apiKey = app.visionSettings.apiKey()
        val expenseCats = app.store.catalogPaths(Direction.EXPENSE)
        val incomeCats = app.store.catalogPaths(Direction.INCOME)
        val accountNames = app.store.accounts().map { it.name }
        app.scope.launch {
            val payload = runCatching {
                val draft = app.quickAiParser.parse(text, service, apiKey, expenseCats, incomeCats, accountNames)
                JSONObject().put("ok", true).put("draft", draft.toJson())
            }.getOrElse { error ->
                failure(error.message ?: "解析失败，请重试")
            }
            activity.runOnUiThread {
                activity.dispatch("quickEntryParsed", payload.toString())
            }
        }
        JSONObject().put("ok", true).put("pending", true).toString()
    } catch (error: Exception) {
        failure(error.message ?: "解析失败").toString()
    }

    private fun checkInput(valid: Boolean, message: String) {
        if (!valid) throw InvalidInput(message)
    }

    private fun failure(message: String) = JSONObject().put("ok", false).put("error", message)
    private class InvalidInput(message: String) : IllegalArgumentException(message)

    private companion object {
        const val MAX_INPUT_LENGTH = 16_384
        const val MAX_TIME = 4_102_444_800_000L
        // WebView's JavaScript numbers must represent record IDs without rounding.
        const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
        val DECIMAL = Regex("[0-9]+(?:\\.[0-9]{1,2})?")
    }
}


internal class BackupRequestSlot {
    class Token(val id: String?)

    private var active: Token? = null

    fun begin(id: String?) = Token(id).also { active = it }
    fun isCurrent(token: Token) = active === token
    fun clear() { active = null }
    fun cancel(id: String): Boolean {
        if (active?.id != id) return false
        clear()
        return true
    }
}

internal data class BackupDisplayRow(
    val id: String, val displayName: String, val size: Long?, val modifiedAt: Long?, val source: DiscoverySource
)

internal class BackupCandidateRound<T>(rows: Map<String, T>, unavailable: Set<DiscoverySource> = emptySet(),
                                       private val source: (T) -> DiscoverySource) {
    private val candidates = rows.toMutableMap()
    private val unavailableSet = unavailable.toMutableSet()
    val rows: Map<String, T> get() = candidates
    val unavailableSources: Set<DiscoverySource> get() = unavailableSet

    fun invalidate(id: String, treeRevoked: Boolean) {
        val row = candidates[id] ?: return
        if (treeRevoked && source(row) == DiscoverySource.SAF_TREE) {
            candidates.values.removeAll { source(it) == DiscoverySource.SAF_TREE }
            unavailableSet += DiscoverySource.SAF_TREE
        } else candidates.remove(id)
    }
}

internal val MigrationErrorCode.backupNotice: String get() = when (this) {
    MigrationErrorCode.E_BAD_UTF8 -> "备份包含损坏的 UTF-8 字节，请重新从旧版导出。"
    MigrationErrorCode.E_BAD_ZIP -> "ZIP 备份已损坏或校验失败，请重新导出原始 ZIP。"
    MigrationErrorCode.E_CSV -> "CSV 只包含账单汇总，请选择旧版导出的完整备份。"
    MigrationErrorCode.E_RAW_DB -> "裸 SQLite 数据库无法直接预览，请选择旧版导出的完整备份。"
    MigrationErrorCode.E_BAD_IMAGE -> "备份图片无法通过校验，请重新导出备份。"
    MigrationErrorCode.E_REVOKED -> "备份已不可访问，请刷新列表或手动选取文件。"
    MigrationErrorCode.E_TREE_REVOKED -> "目录授权已失效，请重新授权或手动选取文件。"
    MigrationErrorCode.E_LOCKED -> "迁移已锁定，请保留原始备份，重新启动后复核。"
    MigrationErrorCode.E_BAD_RECEIPT -> "迁移回执无法核验，请保留原始备份，等待恢复复核。"
    MigrationErrorCode.E_PENDING_RECEIPT -> "迁移待恢复，请保留原始备份，重新启动后复核。"
    MigrationErrorCode.E_INVALID -> "备份无法校验，请选择旧版原始 ZIP 或 JSON。"
    MigrationErrorCode.E_UNAVAILABLE -> "暂时无法核验迁移回执，请稍后重试。"
}

internal data class BackupPreviewOutcome(val status: String, val error: MigrationErrorCode?)

internal fun backupReceiptPreviewOutcome(receipt: ReceiptLookup): BackupPreviewOutcome = BackupPreviewOutcome(
    when (receipt) {
        ReceiptLookup.Absent -> "ZIP_PREVIEW"
        is ReceiptLookup.Committed -> "HISTORICAL_COMMITTED"
        ReceiptLookup.Pending -> "PENDING_RECEIPT"
        is ReceiptLookup.BadReceipt -> "BAD_RECEIPT"
        ReceiptLookup.Invalid, ReceiptLookup.Unavailable -> "ERROR"
    }, receipt.errorCode
)

internal fun backupPreviewPayload(requestId: String, status: String, summary: JSONObject? = null,
                                  error: MigrationErrorCode? = null): JSONObject =
    JSONObject().put("requestId", requestId).put("status", status).apply {
        if (summary != null) put("summary", summary)
        if (error != null) put("errorCode", error.name)
        if (error == MigrationErrorCode.E_TREE_REVOKED) {
            put("unavailableSources", org.json.JSONArray(listOf(DiscoverySource.SAF_TREE.name)))
        }
    }

internal fun backupDiscoveryPayload(
    requestId: String, status: String, oldAppVisible: Boolean? = null,
    rows: List<BackupDisplayRow>? = null, unavailableSources: Set<DiscoverySource>? = null
): JSONObject = JSONObject().put("requestId", requestId).put("status", status).apply {
    if (oldAppVisible != null) put("oldAppVisible", oldAppVisible)
    if (rows != null) put("rows", org.json.JSONArray(rows.map { row ->
        JSONObject().put("id", row.id).put("displayName", row.displayName)
            .put("size", row.size ?: JSONObject.NULL).put("modifiedAt", row.modifiedAt ?: JSONObject.NULL)
            .put("source", row.source.name)
    }))
    if (unavailableSources != null) put("unavailableSources", org.json.JSONArray(unavailableSources.map { it.name }))
}
