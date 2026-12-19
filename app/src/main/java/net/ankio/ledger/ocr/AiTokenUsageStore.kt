package net.ankio.ledger.ocr

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 单次 AI 请求的 Token 消耗采样。 */
data class AiTokenSample(
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val estimated: Boolean = false,
)

/** 从 OpenAI 兼容响应提取真实 usage；若中转站未回传 usage，则按字符数给出保守估算。 */
fun extractAiTokenUsage(
    response: JSONObject?,
    fallbackPromptChars: Int = 0,
    fallbackCompletionChars: Int = 0,
    imageCount: Int = 0,
): AiTokenSample? {
    val usage = response?.optJSONObject("usage")
    if (usage != null) {
        val prompt = usage.optLong("prompt_tokens", usage.optLong("input_tokens", 0L)).coerceAtLeast(0L)
        val completion = usage.optLong("completion_tokens", usage.optLong("output_tokens", 0L)).coerceAtLeast(0L)
        val rawTotal = usage.optLong("total_tokens", 0L).coerceAtLeast(0L)
        val total = if (rawTotal > 0L) rawTotal else prompt + completion
        if (total > 0L) return AiTokenSample(prompt, completion, total, estimated = false)
    }
    if (fallbackPromptChars <= 0 && fallbackCompletionChars <= 0 && imageCount <= 0) return null
    val estPrompt = ((fallbackPromptChars / 3L).coerceAtLeast(if (fallbackPromptChars > 0) 1L else 0L)) + imageCount * 765L
    val estCompletion = (fallbackCompletionChars / 3L).coerceAtLeast(if (fallbackCompletionChars > 0) 1L else 0L)
    val estTotal = estPrompt + estCompletion
    return if (estTotal > 0L) AiTokenSample(estPrompt, estCompletion, estTotal, estimated = true) else null
}

/** 本地 AI Token 消耗统计，覆盖视觉识别与账本助手，不上传任何统计记录。 */
class AiTokenUsageStore(
    context: Context,
    private val todayProvider: () -> LocalDate = { LocalDate.now() },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val prefs = context.applicationContext.getSharedPreferences("ai_token_usage", Context.MODE_PRIVATE)

    @Synchronized
    fun record(feature: String, model: String, sample: AiTokenSample) {
        val prompt = sample.promptTokens.coerceAtLeast(0L)
        val completion = sample.completionTokens.coerceAtLeast(0L)
        val total = sample.totalTokens.coerceAtLeast(prompt + completion)
        if (total <= 0L) return
        val today = todayProvider()
        val dayKey = today.format(DAY_FORMAT)
        val monthKey = today.format(MONTH_FORMAT)
        val cleanFeature = if (feature == FEATURE_ASSISTANT) FEATURE_ASSISTANT else FEATURE_VISION
        val cleanModel = model.trim().ifBlank { "未命名模型" }

        val sameDay = prefs.getString("today_date", "") == dayKey
        val sameMonth = prefs.getString("month_key", "") == monthKey

        val dailyMap = readDailyMap()
        val dayObj = dailyMap.optJSONObject(dayKey) ?: JSONObject()
        dayObj.put("prompt", dayObj.optLong("prompt", 0L) + prompt)
        dayObj.put("completion", dayObj.optLong("completion", 0L) + completion)
        dayObj.put("total", dayObj.optLong("total", 0L) + total)
        dayObj.put("requests", dayObj.optLong("requests", 0L) + 1L)
        dailyMap.put(dayKey, dayObj)
        pruneDailyMap(dailyMap, today)

        val modelsMap = readModelsMap()
        val modelObj = modelsMap.optJSONObject(cleanModel) ?: JSONObject()
        modelObj.put("prompt", modelObj.optLong("prompt", 0L) + prompt)
        modelObj.put("completion", modelObj.optLong("completion", 0L) + completion)
        modelObj.put("total", modelObj.optLong("total", 0L) + total)
        modelObj.put("requests", modelObj.optLong("requests", 0L) + 1L)
        modelsMap.put(cleanModel, modelObj)

        val nowMs = clock()
        val offPeak = PeakOffPeakPricing.multiplier(
            model = cleanModel,
            enabled = prefs.getBoolean("peak_offpeak_enabled", true),
            at = java.time.Instant.ofEpochMilli(nowMs),
        ) < 1.0
        val editor = prefs.edit()
            .putLong("total_requests", prefs.getLong("total_requests", 0L) + 1L)
            .putLong("total_prompt", prefs.getLong("total_prompt", 0L) + prompt)
            .putLong("total_completion", prefs.getLong("total_completion", 0L) + completion)
            .putLong("total_tokens", prefs.getLong("total_tokens", 0L) + total)
            .putLong("total_offpeak_prompt", prefs.getLong("total_offpeak_prompt", 0L) + if (offPeak) prompt else 0L)
            .putLong("total_offpeak_completion", prefs.getLong("total_offpeak_completion", 0L) + if (offPeak) completion else 0L)
            .putString("today_date", dayKey)
            .putLong("today_requests", (if (sameDay) prefs.getLong("today_requests", 0L) else 0L) + 1L)
            .putLong("today_prompt", (if (sameDay) prefs.getLong("today_prompt", 0L) else 0L) + prompt)
            .putLong("today_completion", (if (sameDay) prefs.getLong("today_completion", 0L) else 0L) + completion)
            .putLong("today_tokens", (if (sameDay) prefs.getLong("today_tokens", 0L) else 0L) + total)
            .putLong("today_offpeak_prompt", (if (sameDay) prefs.getLong("today_offpeak_prompt", 0L) else 0L) + if (offPeak) prompt else 0L)
            .putLong("today_offpeak_completion", (if (sameDay) prefs.getLong("today_offpeak_completion", 0L) else 0L) + if (offPeak) completion else 0L)
            .putString("month_key", monthKey)
            .putLong("month_requests", (if (sameMonth) prefs.getLong("month_requests", 0L) else 0L) + 1L)
            .putLong("month_prompt", (if (sameMonth) prefs.getLong("month_prompt", 0L) else 0L) + prompt)
            .putLong("month_completion", (if (sameMonth) prefs.getLong("month_completion", 0L) else 0L) + completion)
            .putLong("month_tokens", (if (sameMonth) prefs.getLong("month_tokens", 0L) else 0L) + total)
            .putLong("month_offpeak_prompt", (if (sameMonth) prefs.getLong("month_offpeak_prompt", 0L) else 0L) + if (offPeak) prompt else 0L)
            .putLong("month_offpeak_completion", (if (sameMonth) prefs.getLong("month_offpeak_completion", 0L) else 0L) + if (offPeak) completion else 0L)
            .putLong("${cleanFeature}_requests", prefs.getLong("${cleanFeature}_requests", 0L) + 1L)
            .putLong("${cleanFeature}_prompt", prefs.getLong("${cleanFeature}_prompt", 0L) + prompt)
            .putLong("${cleanFeature}_completion", prefs.getLong("${cleanFeature}_completion", 0L) + completion)
            .putLong("${cleanFeature}_tokens", prefs.getLong("${cleanFeature}_tokens", 0L) + total)
            .putString("last_feature", cleanFeature)
            .putString("last_model", cleanModel)
            .putLong("last_prompt", prompt)
            .putLong("last_completion", completion)
            .putLong("last_total", total)
            .putBoolean("last_estimated", sample.estimated)
            .putLong("last_at", nowMs)
            .putBoolean("has_estimated", prefs.getBoolean("has_estimated", false) || sample.estimated)
            .putString("daily_json", dailyMap.toString())
            .putString("models_json", modelsMap.toString())
        editor.commit()
    }

    @Synchronized
    fun savePricingAndCap(
        inputPricePer1M: Double,
        outputPricePer1M: Double,
        monthlyTokenCap: Long,
        peakOffPeakEnabled: Boolean? = null,
    ) {
        require(inputPricePer1M.isFinite() && inputPricePer1M in 0.0..10_000.0) { "输入单价无效" }
        require(outputPricePer1M.isFinite() && outputPricePer1M in 0.0..10_000.0) { "输出单价无效" }
        require(monthlyTokenCap in 0L..1_000_000_000L) { "月度 Token 阈值无效" }
        prefs.edit().apply {
            putString("input_price_1m", inputPricePer1M.toString())
            putString("output_price_1m", outputPricePer1M.toString())
            putLong("monthly_cap", monthlyTokenCap)
            if (peakOffPeakEnabled != null) putBoolean("peak_offpeak_enabled", peakOffPeakEnabled)
        }.commit()
    }

    private fun readDouble(key: String): Double =
        prefs.getString(key, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    private fun estimateCostYuan(
        prompt: Long,
        completion: Long,
        offPeakPrompt: Long,
        offPeakCompletion: Long,
        inPrice: Double,
        outPrice: Double,
    ): Double {
        if (inPrice <= 0.0 && outPrice <= 0.0) return 0.0
        val effectivePrompt = (prompt - offPeakPrompt.coerceIn(0L, prompt) * 0.5).coerceAtLeast(0.0)
        val effectiveCompletion = (completion - offPeakCompletion.coerceIn(0L, completion) * 0.5).coerceAtLeast(0.0)
        val raw = (effectivePrompt / 1_000_000.0) * inPrice + (effectiveCompletion / 1_000_000.0) * outPrice
        return kotlin.math.round(raw * 10000.0) / 10000.0
    }

    @Synchronized
    fun snapshot(): JSONObject {
        val today = todayProvider()
        val dayKey = today.format(DAY_FORMAT)
        val monthKey = today.format(MONTH_FORMAT)
        val sameDay = prefs.getString("today_date", "") == dayKey
        val sameMonth = prefs.getString("month_key", "") == monthKey
        val inPrice = readDouble("input_price_1m")
        val outPrice = readDouble("output_price_1m")
        val monthlyCap = prefs.getLong("monthly_cap", 0L).coerceAtLeast(0L)
        val totalPrompt = prefs.getLong("total_prompt", 0L)
        val totalCompletion = prefs.getLong("total_completion", 0L)
        val todayPrompt = if (sameDay) prefs.getLong("today_prompt", 0L) else 0L
        val todayCompletion = if (sameDay) prefs.getLong("today_completion", 0L) else 0L
        val monthPrompt = if (sameMonth) prefs.getLong("month_prompt", 0L) else 0L
        val monthCompletion = if (sameMonth) prefs.getLong("month_completion", 0L) else 0L
        val monthTokens = if (sameMonth) prefs.getLong("month_tokens", 0L) else 0L
        val capRatio = if (monthlyCap > 0L) monthTokens.toDouble() / monthlyCap.toDouble() else 0.0
        val dailyMap = readDailyMap()
        val recentDays = JSONArray().apply {
            for (offset in 6 downTo 0) {
                val date = today.minusDays(offset.toLong())
                val key = date.format(DAY_FORMAT)
                val row = dailyMap.optJSONObject(key)
                put(JSONObject()
                    .put("date", key)
                    .put("label", if (offset == 0) "今日" else "${date.monthValue}/${date.dayOfMonth}")
                    .put("total", row?.optLong("total", 0L) ?: 0L)
                    .put("prompt", row?.optLong("prompt", 0L) ?: 0L)
                    .put("completion", row?.optLong("completion", 0L) ?: 0L)
                    .put("requests", row?.optLong("requests", 0L) ?: 0L))
            }
        }
        val modelsMap = readModelsMap()
        val modelsList = modelsMap.keys().asSequence().mapNotNull { name ->
            modelsMap.optJSONObject(name)?.let { obj ->
                Triple(name, obj.optLong("total", 0L), obj.optLong("requests", 0L))
            }
        }.sortedByDescending { it.second }.take(5).toList()
        val modelsArray = JSONArray().apply {
            modelsList.forEach { (name, total, requests) ->
                put(JSONObject().put("model", name).put("total", total).put("requests", requests))
            }
        }
        val totalOffPeakPrompt = prefs.getLong("total_offpeak_prompt", 0L)
        val totalOffPeakCompletion = prefs.getLong("total_offpeak_completion", 0L)
        val todayOffPeakPrompt = if (sameDay) prefs.getLong("today_offpeak_prompt", 0L) else 0L
        val todayOffPeakCompletion = if (sameDay) prefs.getLong("today_offpeak_completion", 0L) else 0L
        val monthOffPeakPrompt = if (sameMonth) prefs.getLong("month_offpeak_prompt", 0L) else 0L
        val monthOffPeakCompletion = if (sameMonth) prefs.getLong("month_offpeak_completion", 0L) else 0L
        val peakOffPeakEnabled = prefs.getBoolean("peak_offpeak_enabled", true)
        val isPeakNow = PeakOffPeakPricing.isDeepSeekPeak(java.time.Instant.ofEpochMilli(clock()))
        return JSONObject()
            .put("total", JSONObject()
                .put("requests", prefs.getLong("total_requests", 0L))
                .put("prompt", prefs.getLong("total_prompt", 0L))
                .put("completion", prefs.getLong("total_completion", 0L))
                .put("tokens", prefs.getLong("total_tokens", 0L)))
            .put("today", JSONObject()
                .put("requests", if (sameDay) prefs.getLong("today_requests", 0L) else 0L)
                .put("prompt", if (sameDay) prefs.getLong("today_prompt", 0L) else 0L)
                .put("completion", if (sameDay) prefs.getLong("today_completion", 0L) else 0L)
                .put("tokens", if (sameDay) prefs.getLong("today_tokens", 0L) else 0L))
            .put("month", JSONObject()
                .put("requests", if (sameMonth) prefs.getLong("month_requests", 0L) else 0L)
                .put("prompt", if (sameMonth) prefs.getLong("month_prompt", 0L) else 0L)
                .put("completion", if (sameMonth) prefs.getLong("month_completion", 0L) else 0L)
                .put("tokens", if (sameMonth) prefs.getLong("month_tokens", 0L) else 0L))
            .put("vision", JSONObject()
                .put("requests", prefs.getLong("${FEATURE_VISION}_requests", 0L))
                .put("prompt", prefs.getLong("${FEATURE_VISION}_prompt", 0L))
                .put("completion", prefs.getLong("${FEATURE_VISION}_completion", 0L))
                .put("tokens", prefs.getLong("${FEATURE_VISION}_tokens", 0L)))
            .put("assistant", JSONObject()
                .put("requests", prefs.getLong("${FEATURE_ASSISTANT}_requests", 0L))
                .put("prompt", prefs.getLong("${FEATURE_ASSISTANT}_prompt", 0L))
                .put("completion", prefs.getLong("${FEATURE_ASSISTANT}_completion", 0L))
                .put("tokens", prefs.getLong("${FEATURE_ASSISTANT}_tokens", 0L)))
            .put("recentDays", recentDays)
            .put("models", modelsArray)
            .put("hasEstimated", prefs.getBoolean("has_estimated", false))
            .put("pricing", JSONObject()
                .put("inputPer1M", inPrice)
                .put("outputPer1M", outPrice)
                .put("configured", inPrice > 0.0 || outPrice > 0.0)
                .put("peakOffPeakEnabled", peakOffPeakEnabled)
                .put("isPeakNow", isPeakNow))
            .put("estimatedCost", JSONObject()
                .put("todayYuan", estimateCostYuan(todayPrompt, todayCompletion, todayOffPeakPrompt, todayOffPeakCompletion, inPrice, outPrice))
                .put("monthYuan", estimateCostYuan(monthPrompt, monthCompletion, monthOffPeakPrompt, monthOffPeakCompletion, inPrice, outPrice))
                .put("totalYuan", estimateCostYuan(totalPrompt, totalCompletion, totalOffPeakPrompt, totalOffPeakCompletion, inPrice, outPrice)))
            .put("monthlyCap", monthlyCap)
            .put("capRatio", capRatio)
            .put("capAlert", monthlyCap > 0L && capRatio >= 0.8)
            .put("capExceeded", monthlyCap > 0L && monthTokens >= monthlyCap)
            .put("last", JSONObject()
                .put("feature", prefs.getString("last_feature", "") ?: "")
                .put("model", prefs.getString("last_model", "") ?: "")
                .put("prompt", prefs.getLong("last_prompt", 0L))
                .put("completion", prefs.getLong("last_completion", 0L))
                .put("total", prefs.getLong("last_total", 0L))
                .put("estimated", prefs.getBoolean("last_estimated", false))
                .put("at", prefs.getLong("last_at", 0L)))
    }

    @Synchronized
    fun reset() {
        val inPrice = prefs.getString("input_price_1m", null)
        val outPrice = prefs.getString("output_price_1m", null)
        val cap = prefs.getLong("monthly_cap", 0L)
        prefs.edit().clear().apply {
            if (inPrice != null) putString("input_price_1m", inPrice)
            if (outPrice != null) putString("output_price_1m", outPrice)
            if (cap > 0L) putLong("monthly_cap", cap)
        }.commit()
    }

    private fun readDailyMap(): JSONObject =
        runCatching { JSONObject(prefs.getString("daily_json", "{}") ?: "{}") }.getOrDefault(JSONObject())

    private fun readModelsMap(): JSONObject =
        runCatching { JSONObject(prefs.getString("models_json", "{}") ?: "{}") }.getOrDefault(JSONObject())

    private fun pruneDailyMap(map: JSONObject, today: LocalDate) {
        val cutoff = today.minusDays(14).format(DAY_FORMAT)
        val expired = map.keys().asSequence().filter { it < cutoff }.toList()
        expired.forEach(map::remove)
    }

    companion object {
        const val FEATURE_VISION = "vision"
        const val FEATURE_ASSISTANT = "assistant"
        private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
        private val MONTH_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")
    }
}
