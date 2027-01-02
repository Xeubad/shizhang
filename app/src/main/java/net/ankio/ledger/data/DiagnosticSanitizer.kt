package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 出站诊断包的纯逻辑脱敏器与导出元信息工具。
 * 保持零 Android 框架依赖，便于在 JVM 单元测试中完整验证隐私红线。
 */
object DiagnosticSanitizer {
    data class Result(val json: JSONObject, val redactedFields: Int)

    private const val MAX_DEPTH = 12
    private const val MAX_STRING_LEN = 2_000
    private const val MAX_ARRAY_LEN = 500

    private val SENSITIVE_KEYS = setOf(
        "apikey",
        "authorization",
        "password",
        "passwd",
        "secret",
        "token",
        "accesstoken",
        "refreshtoken",
        "cookie",
        "setcookie",
        "image",
        "imagebase64",
        "rawimage",
        "bitmap",
        "screenshot",
        "screenshotbase64",
        "amount",
        "amountcents",
        "merchant",
        "merchantname",
        "remark",
        "note",
        "balance",
        "rawtext",
        "ocrtext",
        "billtext",
    )

    private val BEARER_PATTERN = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val SK_KEY_PATTERN = Regex("""\bsk-[A-Za-z0-9_-]{12,}\b""")
    private val JWT_PATTERN = Regex("""\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b""")
    private val DATA_IMAGE_PATTERN = Regex("""(?i)data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=]{24,}""")

    fun sanitize(root: JSONObject): Result {
        val walker = Walker()
        val cleaned = walker.walkObject(root, 0)
        return Result(cleaned, walker.redactedCount)
    }

    private class Walker {
        var redactedCount: Int = 0

        private fun normalizeKey(key: String): String =
            key.lowercase(Locale.ROOT).replace("_", "").replace("-", "")

        private fun sanitizeString(value: String): String {
            var current = value
            if (current.length > MAX_STRING_LEN) {
                current = current.take(MAX_STRING_LEN) + "…[TRUNCATED]"
                redactedCount++
            }
            if (DATA_IMAGE_PATTERN.containsMatchIn(current)) {
                current = DATA_IMAGE_PATTERN.replace(current, "[REDACTED_BINARY]")
                redactedCount++
            }
            if (BEARER_PATTERN.containsMatchIn(current)) {
                current = BEARER_PATTERN.replace(current, "[REDACTED_SECRET]")
                redactedCount++
            }
            if (SK_KEY_PATTERN.containsMatchIn(current)) {
                current = SK_KEY_PATTERN.replace(current, "[REDACTED_SECRET]")
                redactedCount++
            }
            if (JWT_PATTERN.containsMatchIn(current)) {
                current = JWT_PATTERN.replace(current, "[REDACTED_SECRET]")
                redactedCount++
            }
            return current
        }

        fun walkObject(input: JSONObject, depth: Int): JSONObject {
            if (depth >= MAX_DEPTH) {
                redactedCount++
                return JSONObject().put("omitted", "depth_limit")
            }
            val out = JSONObject()
            val keys = input.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = input.opt(key)
                val isNumericTimingStage = key == "SCREENSHOT" && value is Number
                if (!isNumericTimingStage && normalizeKey(key) in SENSITIVE_KEYS) {
                    out.put(key, "[REDACTED_KEY]")
                    redactedCount++
                    continue
                }
                out.put(key, walkValue(value, depth + 1))
            }
            return out
        }

        private fun walkArray(input: JSONArray, depth: Int): JSONArray {
            if (depth >= MAX_DEPTH) {
                redactedCount++
                return JSONArray().put("[TRUNCATED_DEPTH]")
            }
            val out = JSONArray()
            val limit = minOf(input.length(), MAX_ARRAY_LEN)
            for (index in 0 until limit) {
                out.put(walkValue(input.opt(index), depth + 1))
            }
            if (input.length() > MAX_ARRAY_LEN) {
                redactedCount++
            }
            return out
        }

        private fun walkValue(value: Any?, depth: Int): Any = when (value) {
            null, JSONObject.NULL -> JSONObject.NULL
            is JSONObject -> walkObject(value, depth)
            is JSONArray -> walkArray(value, depth)
            is String -> sanitizeString(value)
            else -> value
        }
    }
}

object DiagnosticExportMeta {
    private val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT)

    fun fileName(
        versionName: String,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val safeVersion = versionName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "-")
            .ifBlank { "unknown" }
        val stamp = TIMESTAMP_FORMAT.format(now.atZone(zone))
        return "拾账诊断-v$safeVersion-$stamp.json"
    }

    fun formatRemaining(remainingMs: Long): String {
        if (remainingMs <= 0L) return "即将停止"
        val minutes = ((remainingMs + 59_999L) / 60_000L).toInt()
        return if (minutes <= 1) "不足 1 分钟" else "约 $minutes 分钟"
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.ROOT, "%.2f MB", safe / (1024.0 * 1024.0))
        }
    }

    data class HealthInput(
        val versionName: String,
        val captureEnabled: Boolean,
        val permitted: Boolean,
        val connected: Boolean,
        val running: Boolean,
        val hasCrash: Boolean,
        val crashClass: String?,
        val ringEventCount: Int,
        val recentFailureCount: Int,
        val debugActive: Boolean,
        val debugRemainingMs: Long,
        val debugEventCount: Int,
    )

    fun buildHealthHeadline(input: HealthInput): String {
        val issues = mutableListOf<String>()
        if (input.hasCrash) {
            val simple = input.crashClass?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
            issues.add(if (simple != null) "检测到 1 条近期崩溃记录（$simple）" else "检测到 1 条近期崩溃记录")
        }
        if (input.captureEnabled && (!input.permitted || !input.connected)) {
            issues.add("无障碍识别服务未连接")
        } else if (input.captureEnabled && !input.running) {
            issues.add("识别运行状态未激活")
        }
        if (input.recentFailureCount > 0) {
            issues.add("近 24 小时有 ${input.recentFailureCount} 条异常/失败记录")
        }
        return if (issues.isEmpty()) {
            "当前运行正常 · 版本 ${input.versionName}"
        } else {
            issues.joinToString("；")
        }
    }

    fun buildPrivacyChecklist(
        sizeBytes: Long,
        ringCount: Int,
        debugCount: Int,
        attemptCount: Int,
        hasCrash: Boolean,
        redactedFields: Int,
    ): String = buildString {
        appendLine("预计诊断包大小：${formatByteSize(sizeBytes)}")
        appendLine("包含：设备与系统版本、权限/无障碍连接状态、$attemptCount 条近期识别尝试、$ringCount 条常驻轻记录、$debugCount 条深度调试事件${if (hasCrash) "、1 条脱敏崩溃摘要" else ""}。")
        if (redactedFields > 0) {
            appendLine("脱敏自检：已自动脱敏 $redactedFields 处敏感字段。")
        }
        append("不包含：账单金额与商户、备注、账户余额、支付截图、聊天/短信内容、API 密钥与登录凭据。")
    }
}
