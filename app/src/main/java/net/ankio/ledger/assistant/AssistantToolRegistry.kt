package net.ankio.ledger.assistant

import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

/** 本机与模型复用同一组只读工具定义。只有本机规划器能发起内部聚合步骤。 */
internal class AssistantToolRegistry(private val query: AssistantQueryService) {
    suspend fun execute(
        tool: String, args: Map<String, Any?>, previous: JSONObject?, selection: JSONObject? = null,
        internalStep: Boolean = false,
    ): JSONObject {
        if (!(internalStep && tool in internalTools) && !validToolArguments(tool, args)) {
            return JSONObject().put("status", "invalid_filter").put("message", "查询条件有冲突，请确认时间与范围。")
        }
        return runInterruptible { query.execute(tool, JSONObject(args), previous, selection) }
    }

    companion object {
        private val internalTools = setOf("local_savings_snapshot", "local_income_sources")
    }
}
