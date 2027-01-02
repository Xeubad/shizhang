package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class DiagnosticSanitizerTest {
    @Test
    fun redactsSensitiveKeysWhilePreservingLegitimateDiagnosticFields() {
        val raw = JSONObject()
            .put("version", 3)
            .put("api_key", "sk-live-secret-1234567890")
            .put("merchantName", "星巴克")
            .put("amountCents", 3500)
            .put("screenshotStorage", JSONObject().put("bytes", 4096).put("count", 2))
            .put("permissions", JSONObject().put("accessibilityConnected", true))
            .put(
                "ringBuffer",
                JSONObject().put(
                    "events",
                    JSONArray().put(
                        JSONObject()
                            .put("channel", "model")
                            .put("stage", "queue")
                            .put("outcome", "failed")
                            .put(
                                "details",
                                JSONObject()
                                    .put("errorType", "IllegalStateException")
                                    .put("authorization", "Bearer abcdefgh12345678")
                                    .put("rawText", "微信支付成功 ¥88.00")
                            )
                    )
                )
            )

        val result = DiagnosticSanitizer.sanitize(raw)
        val out = result.json

        assertEquals(5, result.redactedFields)
        assertEquals("[REDACTED_KEY]", out.getString("api_key"))
        assertEquals("[REDACTED_KEY]", out.getString("merchantName"))
        assertEquals("[REDACTED_KEY]", out.getString("amountCents"))
        // Legitimate keys must stay intact.
        assertEquals(4096, out.getJSONObject("screenshotStorage").getInt("bytes"))
        assertTrue(out.getJSONObject("permissions").getBoolean("accessibilityConnected"))
        val details = out.getJSONObject("ringBuffer").getJSONArray("events").getJSONObject(0).getJSONObject("details")
        assertEquals("IllegalStateException", details.getString("errorType"))
        assertEquals("[REDACTED_KEY]", details.getString("authorization"))
        assertEquals("[REDACTED_KEY]", details.getString("rawText"))
        assertFalse(out.toString().contains("星巴克"))
        assertFalse(out.toString().contains("sk-live-secret"))
    }

    @Test
    fun redactsSecretTokensBase64AndTruncatesOversizedStrings() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijk1234567890"
        val longText = "a".repeat(2_500)
        val raw = JSONObject()
            .put("headerEcho", "Authorization: Bearer super_secret_token_9999")
            .put("keyEcho", "failed with sk-proj_1234567890abcdef")
            .put("jwtEcho", "jwt=$jwt")
            .put("imgEcho", "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk")
            .put("longField", longText)

        val result = DiagnosticSanitizer.sanitize(raw)
        val out = result.json

        assertTrue(result.redactedFields >= 5)
        assertTrue(out.getString("headerEcho").contains("[REDACTED_SECRET]"))
        assertFalse(out.getString("headerEcho").contains("super_secret_token_9999"))
        assertTrue(out.getString("keyEcho").contains("[REDACTED_SECRET]"))
        assertFalse(out.getString("keyEcho").contains("sk-proj_"))
        assertTrue(out.getString("jwtEcho").contains("[REDACTED_SECRET]"))
        assertFalse(out.getString("jwtEcho").contains("eyJhbGciOiJIUzI1NiJ9"))
        assertEquals("[REDACTED_BINARY]", out.getString("imgEcho"))
        assertTrue(out.getString("longField").endsWith("…[TRUNCATED]"))
        assertTrue(out.getString("longField").length < 2_050)
    }

    @Test
    fun formatsExportFileNameRemainingAndHealthSummary() {
        val instant = Instant.parse("2026-12-30T04:05:00Z")
        assertEquals(
            "拾账诊断-v2.2.0.1-20261230-0405.json",
            DiagnosticExportMeta.fileName("2.2.0.1", instant, ZoneOffset.UTC)
        )
        assertEquals("约 15 分钟", DiagnosticExportMeta.formatRemaining(15 * 60_000L))
        assertEquals("不足 1 分钟", DiagnosticExportMeta.formatRemaining(12_000L))
        assertEquals("512 B", DiagnosticExportMeta.formatByteSize(512L))
        assertEquals("2.0 KB", DiagnosticExportMeta.formatByteSize(2048L))

        val normal = DiagnosticExportMeta.buildHealthHeadline(
            DiagnosticExportMeta.HealthInput(
                versionName = "2.2.0",
                captureEnabled = true,
                permitted = true,
                connected = true,
                running = true,
                hasCrash = false,
                crashClass = null,
                ringEventCount = 3,
                recentFailureCount = 0,
                debugActive = false,
                debugRemainingMs = 0L,
                debugEventCount = 0,
            )
        )
        assertEquals("当前运行正常 · 版本 2.2.0", normal)

        val unhealthy = DiagnosticExportMeta.buildHealthHeadline(
            DiagnosticExportMeta.HealthInput(
                versionName = "2.2.0",
                captureEnabled = true,
                permitted = true,
                connected = false,
                running = false,
                hasCrash = true,
                crashClass = "java.lang.IllegalStateException",
                ringEventCount = 5,
                recentFailureCount = 2,
                debugActive = false,
                debugRemainingMs = 0L,
                debugEventCount = 0,
            )
        )
        assertTrue(unhealthy.contains("IllegalStateException"))
        assertTrue(unhealthy.contains("无障碍识别服务未连接"))
        assertTrue(unhealthy.contains("2 条异常/失败记录"))

        val checklist = DiagnosticExportMeta.buildPrivacyChecklist(
            sizeBytes = 4_096L,
            ringCount = 5,
            debugCount = 12,
            attemptCount = 3,
            hasCrash = true,
            redactedFields = 0,
        )
        assertTrue(checklist.contains("4.0 KB"))
        assertTrue(checklist.contains("1 条脱敏崩溃摘要"))
        assertTrue(checklist.contains("不包含：账单金额与商户"))
    }

    @Test
    fun preservesNumericScreenshotTimingStageWhileRedactingScreenshotPayloads() {
        val raw = JSONObject()
            .put(
                "paymentTiming",
                JSONObject().put(
                    "durationsMs",
                    JSONObject()
                        .put("DETECTION", 743)
                        .put("SCREENSHOT", 142)
                        .put("INFERENCE", 843)
                )
            )
            .put("screenshot", "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB")
            .put("screenshotBase64", "abc123")
            .put("SCREENSHOT", "raw-string-payload")

        val result = DiagnosticSanitizer.sanitize(raw)
        val out = result.json

        assertEquals(142, out.getJSONObject("paymentTiming").getJSONObject("durationsMs").getInt("SCREENSHOT"))
        assertEquals("[REDACTED_KEY]", out.getString("screenshot"))
        assertEquals("[REDACTED_KEY]", out.getString("screenshotBase64"))
        assertEquals("[REDACTED_KEY]", out.getString("SCREENSHOT"))
        assertEquals(3, result.redactedFields)
    }
}
