package net.ankio.ledger.assistant

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MAX_HISTORY_TURNS = 6
private const val MAX_REPLAY_CHARS = 6_000
private val statuses = setOf("ok", "no_match", "invalid_filter", "unavailable", "unsupported", "needs_clarification")
internal fun historyStatus(raw: String) = raw.takeIf { it in statuses } ?: "unavailable"

/** Only replay complete, approved questions. Local carry and old answers stay out of the prompt. */
internal fun replayQuestions(history: List<Pair<String, String>>, question: String): String {
    val heading = "最近对话（供理解追问）：\n"
    val suffix = "本轮问题：$question"
    val lines = ArrayDeque<String>()
    var remaining = MAX_REPLAY_CHARS - heading.length - suffix.length
    for ((q, status) in history.takeLast(MAX_HISTORY_TURNS).asReversed()) {
        val line = "- 用户：$q（结果：${historyStatus(status)}）\n"
        if (line.length > remaining) break
        remaining -= line.length
        lines.addFirst(line)
    }
    return if (lines.isEmpty()) question else lines.joinToString("", heading, suffix)
}

/** 保留近期多轮「用户问句 + 脱敏后的小拾回答摘要」，供模型理解追问与分析上下文。 */
internal fun replayConversation(history: List<Pair<String, String>>, question: String): String {
    val heading = "最近对话上下文（供理解追问）：\n"
    val suffix = "本轮问题：$question"
    val blocks = ArrayDeque<String>()
    var remaining = MAX_REPLAY_CHARS - heading.length - suffix.length
    for ((q, answer) in history.takeLast(MAX_HISTORY_TURNS).asReversed()) {
        val block = buildString {
            append("- 用户：").append(q).append('\n')
            if (answer.isNotBlank()) append("  小拾：").append(answer.replace('\n', ' ')).append('\n')
        }
        if (block.length > remaining) break
        remaining -= block.length
        blocks.addFirst(block)
    }
    return if (blocks.isEmpty()) question else blocks.joinToString("", heading, suffix)
}

/** One per run. The ledger revision, carry and local choice are fixed for the lifetime of this cache. */
internal class AssistantRunGuard(
    private val maxModelRequests: Int = 16,
    private val maxToolCalls: Int = 15,
) {
    private data class Request(val name: String, val args: Map<String, Any?>)
    private val lock = Mutex()
    private val results = mutableMapOf<Request, Any>()
    val hasResults get() = results.isNotEmpty()
    private var requests = 0
    private var tools = 0
    private var consecutiveHits = 0
    @Volatile var stopReason: String? = null
        private set

    @Synchronized fun beforeModelRequest(): Boolean {
        if (requests >= maxModelRequests) stopReason = "本轮模型请求已达上限"
        if (stopReason != null) return false
        requests++
        return true
    }

    // Serialize local reads and result callbacks even when the model batches parallel calls.
    suspend fun execute(name: String, args: Map<String, Any?>, action: suspend () -> Any): Any = lock.withLock {
        currentCoroutineContext().ensureActive()
        val blocked = mapOf("status" to "unavailable")
        if (stopReason != null) return@withLock blocked
        if (++tools > maxToolCalls) {
            stopReason = "本轮查询步骤已达上限"
            return@withLock blocked
        }
        val key = Request(name, args.mapValues { (k, v) ->
            when {
                v is String && k in setOf("category", "merchant", "account", "keyword") -> v.trim()
                v is List<*> && k in setOf("tags", "exclude") -> v.map { it.toString().trim() }.sorted()
                v is Int -> v.toLong()
                else -> v
            }
        })
        results[key]?.let { cached ->
            if (++consecutiveHits >= 2) stopReason = "已停止重复查询"
            return@withLock cached
        }
        val result = action()
        currentCoroutineContext().ensureActive()
        results[key] = result
        consecutiveHits = 0
        if ((result as? Map<*, *>)?.get("status") == "needs_clarification") {
            stopReason = "请选择要查询的对象"
        }
        result
    }
}

internal class AssistantRunStopped : IllegalStateException()

/** A snapshot of real work only. No model text or raw tool arguments. */
data class AssistantProgress(val seq: Int, val stage: String, val completed: List<String>, val unavailable: List<String>)

internal class AssistantProgressTracker(private val emit: (AssistantProgress) -> Unit) {
    private var sequence = 0
    private val completed = linkedSetOf<String>()
    private val unavailable = linkedSetOf<String>()

    fun start(stage: String) {
        completed.remove(stage)
        unavailable.remove(stage)
        publish(stage)
    }

    fun finish(stage: String, success: Boolean) {
        (if (success) completed else unavailable).add(stage)
        publish("composing")
    }

    private fun publish(stage: String) {
        emit(AssistantProgress(++sequence, stage, completed.toList(), unavailable.toList()))
    }
}
