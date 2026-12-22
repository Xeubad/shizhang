package net.ankio.ledger.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.ledger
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
            Triple(settings.resolvedConfig(svc), svc, shared.apiKey())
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

    // 沿用桥的字符串参数，首参携带本次确认的会话、目的地、问句与回放内容。
    fun ask(approval: String, question: String): String? = start(approval, question)

    fun choose(approval: String, field: String, value: String): String? = start(approval, null, field, value)

    @Synchronized private fun start(
        approval: String, question: String?, field: String? = null, value: String? = null,
    ): String? {
        if (isRunning) return "正在查询，请稍候"
        val shared = app.visionSettings
        // 校验和发送使用同一份目的地快照，设置页并发变更时不会把旧授权用于新地址。
        val (config, service, apiKey) = synchronized(shared) {
            val svc = shared.config()
            Triple(settings.resolvedConfig(svc), svc, shared.apiKey())
        }
        if (!settings.allows(config, service.baseUrl, apiKey)) return "请先在设置中开启账本助手并同意发送对话与统计汇总"
        if (apiKey == null) return "API Key 无法读取，请重新填写"
        val expired = "发送内容或服务已变化，请重新确认"
        val preview = runCatching { JSONObject(approval) }.getOrNull() ?: return expired
        if (preview.opt("consent") != true || preview.opt("model") != config.model ||
            preview.opt("baseUrl") != service.baseUrl) return expired
        val sessionId = preview.opt("sessionId") as? String ?: return expired
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val history = history(session).takeLast(MAX_HISTORY_TURNS)
        val shown = preview.optJSONArray("history") ?: return expired
        if (shown.length() != history.size) return expired
        history.forEachIndexed { i, (prompt, status) ->
            val pair = shown.optJSONArray(i) ?: return expired
            if (pair.opt(0) != prompt || pair.opt(1) != status) return expired
        }
        val text = preview.opt("question") as? String ?: return expired
        if (text.isBlank()) return "请输入问题"
        if (text.length > MAX_QUESTION) return "问题过长"
        val selection = if (question != null) {
            if (question != text || preview.has("choiceIndex")) return expired
            null
        } else {
            if (field != "merchant" && field != "account") return expired
            val choiceIndex = preview.opt("choiceIndex") as? Int ?: return expired
            val turn = session.optJSONArray("turns")?.optJSONObject(choiceIndex) ?: return expired
            val choice = turn.optJSONObject("choice") ?: return expired
            val candidates = choice.optJSONArray("candidates") ?: return expired
            if (turn.opt("question") != text || choice.opt("field") != field || value.isNullOrBlank() ||
                (0 until candidates.length()).none { candidates.opt(it) == value }) return expired
            JSONObject().put("filters", JSONObject().put(field, value))
        }
        val followUp = if (preview.has("insightSelection")) {
            if (selection != null) return expired
            resolveInsightSelection(session, preview.optJSONObject("insightSelection") ?: return expired, text) ?: return expired
        } else null
        val index = sessions.startTurn(sessionId, text)
        if (index < 0) return "会话不存在"

        // 追问继承：取最近一轮已完成查询的条件，条件只在本地使用。
        val previous = followUp?.carry ?: lastCarry(session)
        val collected = JSONArray()
        // 本轮用于作答的查询条件独立于展示，未选卡也能继续追问。
        var carry: JSONObject? = null
        var choice: JSONObject? = null
        val number = ++requestNumber
        analysisRevision = null
        analysisAnswer = null
        val revision = app.revision.value
        progress = null
        progressRevision = revision
        runningSession = sessionId
        fun current() = synchronized(this@AssistantController) {
            requestNumber == number && runningSession == sessionId && app.revision.value == revision
        }
        fun report(step: AssistantProgress) = synchronized(this@AssistantController) {
            if (current() && step.seq > (progress?.optInt("seq") ?: 0)) {
                progress = JSONObject().put("sessionId", sessionId).put("turnIndex", index)
                    .put("seq", step.seq).put("stage", step.stage)
                    .put("completed", JSONArray(step.completed)).put("unavailable", JSONArray(step.unavailable))
            }
        }
        job = app.scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                if (followUp != null) {
                    report(AssistantProgress(1, "comparing", emptyList(), emptyList()))
                    val result = withTimeout(90_000L) { runInterruptible { followUp.run(query) } }
                    val card = result.optJSONObject("card")
                    if (card == null) AssistantResult(result.optString("status", "unavailable"),
                        explanation = result.optString("message", "暂时无法分析"))
                    else {
                        collected.put(card)
                        carry = card.getJSONObject("detail").getJSONObject("carry")
                        AssistantResult("ok", card.getString("explanation"))
                    }
                } else AssistantRuntime(query, transport) { model, usage ->
                    app.tokenUsage.record(net.ankio.ledger.ocr.AiTokenUsageStore.FEATURE_ASSISTANT, model, usage)
                }.run(
                    baseUrl = service.baseUrl,
                    apiKey = apiKey,
                    model = config.model,
                    question = text,
                    history = history,
                    previous = previous,
                    selection = selection,
                    onCard = { collected.put(it) },
                    onCarry = { latest -> carry = latest },
                    onChoice = { latest -> choice = latest },
                    onProgress = ::report,
                    isCurrent = ::current,
                )
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                // 总预算超时也走失败态，否则轮次会一直停在运行中。
                AssistantResult(status = "failed", error = "模型服务响应超时，请重试", detail = "Timeout")
            } catch (_: CancellationException) {
                synchronized(this@AssistantController) {
                    if (requestNumber == number) cancel()
                }
                return@launch
            } catch (error: Exception) {
                // 原始异常只进日志，页面只看到按类型翻译过的文案，避免暴露传输层术语。
                android.util.Log.w("Assistant", "查询失败: ${error.javaClass.simpleName}", error)
                AssistantResult(status = "failed", error = failureText(error), detail = diagnostic(error))
            }
            val state = when {
                result.status == "failed" -> "failed"
                else -> "completed"
            }
            val turn = JSONObject()
                .put("question", text)
                .put("state", state)
                .put("status", result.status)
                .put("cards", collected)
                // 追问条件跟着轮次保存，明细不出卡时也能继承。
                .put("carry", carry ?: JSONObject.NULL)
                // 澄清候选跟着轮次保存，页面刷新后仍能点选。
                .put("choice", choice ?: JSONObject.NULL)
                .put("answerVersion", 2)
                .put("explanation", result.explanation)
                .put("error", result.error)
                .put("errorDetail", result.detail)
                .put("createdAt", System.currentTimeMillis())
            synchronized(this@AssistantController) {
                if (number != requestNumber || runningSession != sessionId) return@launch
                try {
                    if (app.revision.value == revision) sessions.finishTurn(sessionId, index, turn)
                    else interrupt(sessionId)
                } finally {
                    progress = null
                    runningSession = null
                    job = null
                    app.changed()
                }
            }
        }
        job?.start()
        return null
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

    /** 可回放上下文：只保留问句与受控状态。 */
    private fun history(session: JSONObject): List<Pair<String, String>> {
        val turns = session.optJSONArray("turns") ?: return emptyList()
        return (0 until turns.length()).mapNotNull { i ->
            val turn = turns.optJSONObject(i) ?: return@mapNotNull null
            if (turn.optString("state") != "completed") return@mapNotNull null
            turn.optString("question").takeIf { it.isNotBlank() }?.let { it to historyStatus(turn.optString("status", "ok")) }
        }
    }

    /** 最近一轮保存的继承条件；旧会话没有该字段时回退到卡片里的 carry。 */
    private fun lastCarry(session: JSONObject): JSONObject? {
        val turns = session.optJSONArray("turns") ?: return null
        for (i in turns.length() - 1 downTo 0) {
            val turn = turns.optJSONObject(i) ?: continue
            if (turn.optString("state") != "completed" || turn.optString("status", "ok") != "ok") continue
            turn.optJSONObject("carry")?.let { return it }
            val cards = turn.optJSONArray("cards") ?: continue
            val card = cards.optJSONObject(cards.length() - 1) ?: continue
            card.optJSONObject("detail")?.optJSONObject("carry")?.let { return it }
        }
        return null
    }

    private companion object {
        const val MAX_QUESTION = 500
    }
}
