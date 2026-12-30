package net.ankio.ledger.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.ankio.ledger.LedgerApp
import org.json.JSONArray
import org.json.JSONObject

/**
 * 助手在本机的唯一运行入口：全应用同时最多一轮，
 * 负责授权检查、历史裁剪、卡片收集与轮次落盘。
 */
class AssistantController(private val app: LedgerApp) {
    val settings by lazy { AssistantSettings(app) }
    val sessions by lazy { AssistantSessionStore(app) }
    private val query by lazy { AssistantQueryService(app.store).apply { budgetSnapshot = app.monthlyBudget::snapshot } }
    private val taskMemory = AssistantTaskMemory()
    private var progress: JSONObject? = null
    private var progressRevision = 0L

    @Synchronized fun progressSnapshot(): JSONObject? = progress?.takeIf {
        progressRevision == app.revision.value && it.optString("sessionId") == runningSession
    }
    // 测试可替换为假传输。
    @Volatile var transport: AssistantTransport = HttpAssistantTransport()

    @Volatile private var job: Job? = null
    @Volatile var runningSession: String? = null
        private set

    val isRunning: Boolean get() = job != null
    private var requestNumber = 0L
    private var analysisRevision: Long? = null
    private var analysisAnswer: JSONObject? = null

    @Synchronized fun cancel() {
        ++requestNumber
        progress = null
        analysisRevision = null
        analysisAnswer = null
        val session = runningSession
        job?.cancel()
        job = null
        app.assistantTesting = false
        runningSession = null
        if (session != null) {
            interrupt(session)
            app.changed()
        }
    }

    @Synchronized fun cancelSession(id: String) {
        if (runningSession == id) cancel()
    }

    @Synchronized fun cancelAnalysis(id: String) {
        if (analysisRevision != null && requestNumber.toString() == id) cancel()
    }

    /** 临时解读与聊天互斥，不建会话、不写历史，也不因自身状态更新推进账本版本。 */
    @Synchronized fun analyze(input: JSONObject): String? {
        val revision = app.revision.value
        if (isRunning || input.opt("consent") != true || input.opt("revision") != revision.toString()) return null
        val shared = app.visionSettings
        val (config, service, apiKey) = synchronized(shared) {
            val svc = shared.config()
            val config = settings.resolvedConfig(svc)
            val key = if (settings.allowsChat(config, svc) && config.summaryConsent) shared.apiKey() else null
            Triple(config, svc, key)
        }
        if (apiKey == null || !settings.allows(config, service.baseUrl, apiKey)) return null
        if (input.opt("baseUrl") != service.baseUrl || input.opt("model") != config.model) return null
        val number = ++requestNumber
        analysisRevision = revision
        analysisAnswer = null
        val runtime = AssistantRuntime(query, transport) { model, usage ->
            app.tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_ASSISTANT, model, usage)
        }
        job = app.scope.launch(start = CoroutineStart.LAZY) {
            val answer = try {
                if (app.revision.value == revision) runtime.analyze(service.baseUrl, apiKey, config.model, input) else null
            } catch (_: Exception) {
                null
            }
            synchronized(this@AssistantController) {
                if (requestNumber != number) return@launch
                if (app.revision.value == revision) analysisAnswer = answer
                job = null
            }
        }
        job?.start()
        return number.toString()
    }

    /** 用户主动测试。与其它任务互斥，只发送固定合成内容。 */
    @Synchronized internal fun testService(withTools: Boolean) {
        if (isRunning) return
        val shared = app.visionSettings
        val (config, service, apiKey) = synchronized(shared) {
            val svc = shared.config()
            val c = settings.resolvedConfig(svc)
            val key = if (settings.allowsChat(c, svc) && (!withTools || c.summaryConsent)) shared.apiKey() else null
            Triple(c, svc, key)
        }
        if (apiKey == null) {
            app.assistantTestResult = "请先配置并授权当前模型服务。"
            return
        }
        val number = ++requestNumber
        app.assistantTestResult = ""
        app.assistantTesting = true
        job = app.scope.launch(start = CoroutineStart.LAZY) {
            val body = AssistantOutbound.chatBody(config.model, if (withTools) "查询本月支出（合成测试）" else "你好（连接测试）")
            if (withTools) body.put("tools", JSONArray(AssistantTools.declarations().map {
                JSONObject().put("type", "function").put("function", AssistantOutbound.function(it))
            }))
            val message = try {
                currentCoroutineContext().ensureActive()
                if (settings.config().policyRevision != config.policyRevision) throw CancellationException("授权已变化")
                val response = transport.complete(service.baseUrl.trimEnd('/') + "/chat/completions", apiKey, body)
                extractUsage(config.model, body, response)
                val answer = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                if (answer == null || !response.isNull("error")) "模型没有返回有效响应。"
                else if (withTools && answer.optJSONArray("tool_calls")?.length()?.let { it > 0 } != true) "模型已连接，但未返回工具调用。"
                else if (withTools) "模型支持工具调用" else "连接成功"
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                failureText(error)
            }
            synchronized(this@AssistantController) {
                if (requestNumber != number) return@launch
                app.assistantTestResult = message
                app.assistantTesting = false
                job = null
            }
        }
        job?.start()
    }

    @Synchronized fun analysisResult(id: String): JSONObject? {
        if (analysisRevision == null || requestNumber.toString() != id) return null
        if (analysisRevision != app.revision.value) {
            cancel()
            return null
        }
        val result = JSONObject().put("ok", true).put("id", id)
        if (isRunning) return result.put("pending", true)
        result.put("answer", analysisAnswer ?: JSONObject.NULL)
        analysisRevision = null
        analysisAnswer = null
        return result
    }

    fun ask(approval: String, question: String): String? = start(approval, question)

    fun choose(approval: String, field: String, value: String): String? = start(approval, null, field, value)

    @Synchronized private fun start(
        approval: String, question: String?, field: String? = null, value: String? = null,
    ): String? {
        if (isRunning) return "小拾还在处理上一轮。"
        val initial = settings.config()
        if (!initial.enabled) return "请先开启本机账本助手。"
        val expired = "会话或助手设置已变化，请重新试一下。"
        if (approval.length > 4096) return expired
        val input = runCatching { JSONObject(approval) }.getOrNull() ?: return expired
        if (input.opt("policyRevision") != initial.policyRevision) return expired
        if (input.keys().asSequence().any { it !in supportedInput }) return expired
        val sessionId = input.opt("sessionId") as? String ?: return expired
        val session = sessions.load(sessionId) ?: return "会话不存在"
        if (input.opt("sessionRevision") != session.optString("sessionRevision", "legacy")) return expired
        val text = input.opt("question") as? String ?: return expired
        if (text.isBlank()) return "请输入问题"
        if (text.length > MAX_QUESTION) return "问题过长"
        val turns = session.optJSONArray("turns") ?: return expired
        val hasChoice = input.has("choiceIndex")
        val hasReport = input.has("insightSelection")
        val hasRetry = input.has("retryIndex")
        if (listOf(hasChoice, hasReport, hasRetry).count { it } > 1) return expired
        var selection: JSONObject? = null
        var choicePlan: LocalQuery? = null
        var choiceScope: JSONObject? = null
        var balanceName: String? = null
        if (question != null) {
            if (question != text || hasChoice) return expired
        } else {
            if (field !in setOf("merchant", "account") || value.isNullOrBlank()) return expired
            val choiceIndex = input.opt("choiceIndex") as? Int ?: return expired
            val turn = turns.optJSONObject(choiceIndex) ?: return expired
            val choice = turn.optJSONObject("choice") ?: return expired
            val candidates = choice.optJSONArray("candidates") ?: return expired
            if (choiceIndex != turns.length() - 1 || turn.opt("question") != text || choice.opt("field") != field ||
                (0 until candidates.length()).none { candidates.opt(it) == value }) return expired
            if (choice.optString("tool") == "account_balance") balanceName = value
            else {
                val args = choice.optJSONObject("args") ?: return expired
                choicePlan = LocalQuery(choice.getString("tool"), localArguments(args))
                selection = JSONObject().put("filters", JSONObject().put(requireNotNull(field), value))
                choiceScope = choice.optJSONObject("scope")
            }
        }
        val followUp = if (hasReport) {
            resolveInsightSelection(session, input.optJSONObject("insightSelection") ?: return expired, text) ?: return expired
        } else if (question != null && !hasRetry) uniqueReportSelection(session, text) else null
        val retryDestination = if (hasRetry) {
            val retryIndex = input.opt("retryIndex") as? Int ?: return expired
            val turn = turns.optJSONObject(retryIndex) ?: return expired
            val stamped = turn.optString("retryDestination")
            if (retryIndex != turns.length() - 1 || turn.opt("question") != text ||
                turn.optString("state") != "failed" || turn.optString("errorDetail") != "ChatUnavailable" ||
                stamped.isBlank() || stamped != initial.destinationId || initial.localOnly || !initial.chatConsent) return expired
            stamped
        } else null
        val revision = app.revision.value
        val accepted = taskMemory.accepted(session, text, revision, System.currentTimeMillis())
        val reset = taskMemory.resets(text)
        val previous = if (hasChoice) choiceScope else previousLedgerTask(session)
        val index = sessions.startTurn(sessionId, text)
        if (index < 0) return "会话不存在"
        val number = ++requestNumber
        analysisRevision = null
        analysisAnswer = null
        progress = null
        progressRevision = revision
        runningSession = sessionId

        fun current() = synchronized(this) {
            requestNumber == number && runningSession == sessionId && app.revision.value == revision &&
                settings.config().policyRevision == initial.policyRevision
        }
        fun report(step: AssistantProgress) = synchronized(this) {
            if (current() && step.seq > (progress?.optInt("seq") ?: 0)) {
                progress = JSONObject().put("sessionId", sessionId).put("turnIndex", index)
                    .put("seq", step.seq).put("stage", step.stage)
                    .put("completed", JSONArray(step.completed)).put("unavailable", JSONArray(step.unavailable))
            }
        }
        var destination: String? = null
        var delivered = false
        var requests = 0
        var remoteUrl: String? = null
        val rawTransport = transport
        fun authorizeRequest(url: String) {
            if (!current() || url != remoteUrl) throw CancellationException("发送授权已经变化")
            val shared = app.visionSettings
            synchronized(shared) {
                val svc = shared.config()
                val config = settings.resolvedConfig(svc)
                if (config.policyRevision != initial.policyRevision || !settings.allowsChat(config, svc) ||
                    url != svc.baseUrl.trimEnd('/') + "/chat/completions") {
                    throw CancellationException("发送授权已经变化")
                }
                check(++requests <= MAX_MODEL_REQUESTS) { "模型请求次数已达上限" }
            }
        }
        val scopedTransport = object : AssistantTransport {
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                currentCoroutineContext().ensureActive()
                authorizeRequest(url)
                return rawTransport.complete(url, apiKey, body).also { response ->
                    if (response.isNull("error") && response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") != null) {
                        delivered = true
                    }
                }
            }

            override fun stream(url: String, apiKey: String, body: JSONObject): kotlinx.coroutines.flow.Flow<JSONObject> =
                kotlinx.coroutines.flow.flow {
                    currentCoroutineContext().ensureActive()
                    authorizeRequest(url)
                    rawTransport.stream(url, apiKey, body).collect { chunk ->
                        if (chunk.isNull("error")) delivered = true
                        emit(chunk)
                    }
                }
        }
        fun access(): HarnessModel? {
            if (!current() || initial.localOnly || initial.chatConsent.not()) return null
            val shared = app.visionSettings
            return synchronized(shared) {
                val service = shared.config()
                val config = settings.resolvedConfig(service)
                if (config.policyRevision != initial.policyRevision || !settings.allowsChat(config, service)) return@synchronized null
                val key = shared.apiKey() ?: return@synchronized null
                val id = settings.destinationId()
                if (id.isBlank() || retryDestination != null && retryDestination != id) return@synchronized null
                destination = id
                remoteUrl = service.baseUrl.trimEnd('/') + "/chat/completions"
                val history = deliveredHistory(session, id)
                HarnessModel(AssistantModelAccess(service.baseUrl, key, config.model, config.summaryConsent), history)
            }
        }
        job = app.scope.launch(start = CoroutineStart.LAZY) {
            val task = try {
                val zone = java.time.ZoneId.systemDefault()
                val today = java.time.LocalDate.now(zone)
                val turnQuery = AssistantQueryService(app.store, zone) { today }.apply { budgetSnapshot = app.monthlyBudget::snapshot }
                if (followUp != null) {
                    // 洞察卡片内「只看这个分类 / 排除这项再算」为确定性本地按钮，直接本机重算。
                    val localData = kotlinx.coroutines.runInterruptible { followUp.run(turnQuery) }
                    val card = localData.optJSONObject("card")
                    val status = localData.optString("status", "unavailable")
                    val carry = card?.optJSONObject("detail")?.optJSONObject("carry")?.put("primaryTool", "ledger_insight")
                    val explanation = card?.optString("explanation").orEmpty()
                        .ifBlank { localData.optString("message", "已按所选分类重新计算。") }
                    HarnessTurn(AssistantResult(status, explanation), listOfNotNull(card), carry, source = "local")
                } else {
                    val modelAccess = access()
                    if (modelAccess == null) {
                        HarnessTurn(AssistantResult("failed", error = "请先在「我的 → AI 中心」配置模型并开启账本助手授权后再提问。"))
                    } else {
                        val redactor = AssistantPrivacyRedactor()
                        val cards = mutableListOf<JSONObject>()
                        var carry: JSONObject? = null
                        var choice: JSONObject? = null
                        val conversation = deliveredConversation(session, destination.orEmpty(), redactor)
                        val runtime = AssistantRuntime(turnQuery, scopedTransport) { modelName, usage ->
                            app.tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_ASSISTANT, modelName, usage)
                        }
                        val result = runtime.run(
                            baseUrl = modelAccess.access.baseUrl,
                            apiKey = modelAccess.access.apiKey,
                            model = modelAccess.access.model,
                            question = text,
                            history = modelAccess.history,
                            previous = if (reset) null else previous,
                            selection = selection,
                            onCard = { cards += it },
                            onCarry = { carry = it },
                            onChoice = { choice = it },
                            onProgress = ::report,
                            isCurrent = ::current,
                            allowDataTools = modelAccess.access.canSendSummary,
                            today = today,
                            conversationHistory = conversation,
                            redactor = redactor,
                        )
                        HarnessTurn(result, cards, carry, choice, source = "model", resetScope = reset)
                    }
                }
            } catch (_: CancellationException) {
                synchronized(this@AssistantController) { if (requestNumber == number) cancel() }
                return@launch
            } catch (error: Exception) {
                android.util.Log.w("Assistant", "任务执行失败：${error.javaClass.simpleName}")
                app.executionLog.recordRing(
                    "assistant",
                    "turn",
                    "failed",
                    JSONObject().put("errorType", error.javaClass.simpleName)
                )
                HarnessTurn(AssistantResult("failed", error = "小拾这次没能查完。" + failureText(error), detail = diagnostic(error)))
            }
            val result = task.result
            val turn = JSONObject().put("question", text).put("state", if (result.status == "failed") "failed" else "completed")
                .put("status", result.status).put("cards", JSONArray(task.cards)).put("carry", task.carry ?: JSONObject.NULL)
                .put("choice", task.choice ?: JSONObject.NULL).put("answerVersion", 2).put("taskVersion", 1)
                .put("source", task.source).put("resetScope", task.resetScope)
                .put("explanation", result.explanation).put("error", result.error).put("errorDetail", result.detail)
                .put("createdAt", System.currentTimeMillis())
            task.offer?.let { offer -> turn.put("pendingAction", taskMemory.remember(offer, revision, task.offerLabel, System.currentTimeMillis())) }
            destination?.let { id ->
                if (delivered && result.status != "failed") turn.put("delivery", JSONObject()
                    .put("destinationId", id).put("originalQuestionDelivered", true))
                if (requests > 0 && result.detail == "ChatUnavailable") {
                    turn.put("retryDestination", id).put("retryable", true)
                }
            }
            synchronized(this@AssistantController) {
                if (number != requestNumber || runningSession != sessionId) return@launch
                try {
                    if (current()) sessions.finishTurn(sessionId, index, turn) else interrupt(sessionId)
                } finally {
                    progress = null
                    runningSession = null
                    job = null
                }
            }
        }
        job?.start()
        return null
    }

    private fun extractUsage(configuredModel: String, request: JSONObject, response: JSONObject) {
        net.ankio.ledger.ocr.extractAiTokenUsage(response, request.toString().length, response.toString().length)?.let {
            app.tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_ASSISTANT, configuredModel, it)
        }
    }

    /** 页面只用到建议按钮，不需要知道其内部计划或历史发送对象。 */
    fun sessionForPage(id: String): JSONObject? {
        val session = sessions.load(id) ?: return null
        if (!session.has("sessionRevision")) session.put("sessionRevision", "legacy")
        val turns = session.optJSONArray("turns") ?: return session
        for (i in 0 until turns.length()) {
            val turn = turns.optJSONObject(i) ?: continue
            turn.remove("delivery")
            val action = turn.optJSONObject("pendingAction")
            if (action != null && i == turns.length() - 1 &&
                taskMemory.accepted(session, action.optString("question"), app.revision.value, System.currentTimeMillis()) != null) {
                turn.put("pendingAction", JSONObject().put("label", action.getString("label")).put("question", action.getString("question")))
            } else turn.remove("pendingAction")
            val retry = turn.remove("retryDestination") as? String
            val config = settings.config()
            if (retry == null || retry != config.destinationId || config.localOnly || !config.chatConsent) turn.remove("retryable")
            turn.optJSONObject("choice")?.apply { remove("args"); remove("scope"); remove("tool") }
        }
        return session
    }

    fun localSuggestions(input: JSONObject): JSONObject {
        val revision = app.revision.value.toString()
        require(input.opt("revision") == revision)
        val result = AssistantRuntime(query, transport).localSuggestions(input, app.monthlyBudget.cents())
        check(app.revision.value.toString() == revision)
        return result.put("revision", revision).put("ok", true)
    }

    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject =
        query.reportRecords(detail, category, beforeAt, beforeId)

    /** 取消后本轮标记为已中断，晚到结果不会写回。 */
    fun interrupt(sessionId: String) {
        val session = sessions.load(sessionId) ?: return
        val turns = session.optJSONArray("turns") ?: return
        if (turns.length() == 0) return
        val last = turns.optJSONObject(turns.length() - 1) ?: return
        if (last.optString("state") != "running") return
        sessions.finishTurn(sessionId, turns.length() - 1, JSONObject(last.toString()).put("state", "interrupted"))
    }

    /** 把底层异常翻译成用户能照着处理的一句话；细节仍只进日志。 */
    private fun failureText(error: Exception): String = when (error) {
        is AssistantHttpException -> when (error.code) {
            401, 403 -> "模型服务拒绝访问，请检查 API Key"
            404 -> "服务地址或模型名不对，请到 AI 设置中核对"
            408 -> "模型服务响应超时，请重试"
            429 -> "模型服务请求太频繁，稍后再试"
            in 500..599 -> "模型服务暂时不可用，稍后再试"
            else -> "模型服务返回错误（HTTP ${error.code}）"
        }
        is AssistantServiceException -> "模型服务返回错误，请检查配置或稍后重试"
        is AssistantProtocolException -> "返回内容无法识别，请检查 API 地址是否以 /v1 结尾"
        is com.google.adk.kt.agents.LlmCallsLimitExceededException ->
            "查询步骤太多，没能给出结论，换个更具体的问法试试"
        is java.net.SocketTimeoutException -> "模型服务响应超时，请重试"
        is java.net.UnknownHostException, is java.net.ConnectException -> "网络不通，请检查网络或服务地址"
        is java.io.IOException -> "网络连接中断，请重试"
        else -> "查询中断，请重试"
    }

    /** 诊断码：异常类名加上项目内的第一个栈帧，页面一屏就能看全。 */
    private fun diagnostic(error: Exception): String {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("net.ankio") }
            ?: error.stackTrace.firstOrNull()
        val at = frame?.let { "${it.fileName ?: it.className}:${it.lineNumber}" }.orEmpty()
        return (error.javaClass.simpleName + if (at.isBlank()) "" else " @ $at").take(80)
    }

    private companion object {
        const val MAX_QUESTION = 500
        const val MAX_MODEL_REQUESTS = 16
        val supportedInput = setOf("sessionId", "question", "policyRevision", "sessionRevision", "choiceIndex", "insightSelection", "retryIndex")
    }
}
