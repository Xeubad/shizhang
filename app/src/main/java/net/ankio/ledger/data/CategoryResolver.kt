package net.ankio.ledger.data

import net.ankio.ledger.core.Direction

/**
 * 识别结果的分类决策链：商户记忆 > 商户历史 > AI 建议 > 本地规则 > 兜底。
 * 纯函数，方便 JVM 单测；合法分类由调用方按当前账本（含自定义分类）传入。
 */
object CategoryResolver {
    const val MEMORY = "memory"
    const val HISTORY = "history"
    const val AI = "ai"
    const val LOCAL = "local"
    const val FALLBACK = "fallback"

    /** 兜底分类不写进商户档案，否则「其他支出」会永久挡住 AI 和本地规则。 */
    fun isFallback(category: String): Boolean = category in setOf("", "其他", "其他支出", "其他收益")

    data class Decision(val category: String, val source: String, val choiceSource: ChoiceSource)

    fun resolve(
        direction: Direction,
        memory: String?,
        history: Map<String, Int>?,
        aiSuggestion: String?,
        localCategory: String?,
        validCategories: Set<String>,
    ): Decision {
        // 旧接口的调用者已经按商户筛过候选，不把旧档案标成手选。
        return resolve(DecisionInput(direction, "legacy", validCategories, history = history.orEmpty(),
            ai = aiSuggestion, local = localCategory, legacyMemory = memory))
    }

    fun resolve(input: DecisionInput): Decision {
        val result = decide(input)
        val source = when (result.source) {
            ChoiceSource.USER, ChoiceSource.BRAND, ChoiceSource.SCENE -> MEMORY
            ChoiceSource.HISTORY -> if (input.validPath(input.legacyMemory) != null) MEMORY else HISTORY
            ChoiceSource.AI -> AI
            ChoiceSource.LOCAL -> LOCAL
            ChoiceSource.CHANNEL -> "channel"
            ChoiceSource.FALLBACK -> FALLBACK
        }
        return Decision(result.path, source, result.source)
    }
}
