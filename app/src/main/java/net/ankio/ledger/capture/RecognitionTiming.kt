package net.ankio.ledger.capture

import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 每次采集独立计时。仅保留阶段和相对耗时，内部唤醒没有事件起点。 */
internal class RecognitionTiming(eventAt: Long?, firstCheckAt: Long, private val now: () -> Long) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecognitionTiming>

    // 只匹配触发本轮检查的事件。无归属的全局窗口变化只能解释紧接着的第一次检查。
    class Trigger(private val at: Long, private val pkg: String?, private val windowId: Int) {
        fun startFor(owner: String, window: Int, attempt: Int): Long? = when {
            pkg != null && pkg != owner -> null
            windowId >= 0 && windowId != window -> null
            pkg == null && windowId < 0 && attempt > 0 -> null
            else -> at
        }
    }

    enum class Stage {
        FIRST_CHECK, DETECTION, PREFLIGHT, SCREENSHOT, PREPARE, QUEUE, LOAD, LOCAL,
        MODEL_WAIT, DECODE, INITIALIZATION, INFERENCE, RELEASE_AND_CONVERT, PARSE,
        POST_PARSE, CATEGORY, SAVE, FEEDBACK, NATIVE_ACCEPTED, VISIBLE, STOPPED;

        // 延迟交接的结果卡不是首次金额反馈，不能把系统已接收改成可见。
        val terminal get() = this == VISIBLE || this == NATIVE_ACCEPTED || this == STOPPED
    }

    data class Sample(val state: Stage, val durationsMs: Map<Stage, Long>) {
        private fun totalFor(endpoint: Stage): Long? = if (state == endpoint && Stage.FIRST_CHECK in durationsMs)
            durationsMs.values.sum() else null
        val endToEndMs: Long? get() = totalFor(Stage.VISIBLE)

        fun toJson() = JSONObject().apply {
            put("state", state.name)
            put("durationsMs", JSONObject().also { json ->
                durationsMs.forEach { (stage, ms) -> json.put(stage.name, ms) }
            })
            put("endToEndMs", endToEndMs ?: JSONObject.NULL)
            put("nativeAcceptedMs", totalFor(Stage.NATIVE_ACCEPTED) ?: JSONObject.NULL)
        }
    }

    private val durations = linkedMapOf<Stage, Long>()
    private var stage = Stage.PREFLIGHT
    private var since = now()
    private var finished: ((Sample) -> Unit)? = null

    init {
        if (eventAt != null) durations[Stage.FIRST_CHECK] = firstCheckAt - eventAt
        durations[Stage.DETECTION] = since - firstCheckAt
    }

    /** 入队时订阅一次。回调只投递后台工作，不能在帧提交线程做 IO。 */
    @Synchronized fun onFinished(listener: (Sample) -> Unit) {
        finished = listener
    }

    @Synchronized fun enter(next: Stage) {
        if (stage.terminal || stage == next) return
        val at = now()
        durations[stage] = at - since
        since = at
        stage = next
        if (stage.terminal) {
            val listener = finished
            finished = null
            listener?.invoke(snapshot())
        }
    }

    fun stop() = enter(Stage.STOPPED)
    fun visible() = enter(Stage.VISIBLE)
    @Synchronized fun snapshot() = Sample(stage, durations.toMap())
}
