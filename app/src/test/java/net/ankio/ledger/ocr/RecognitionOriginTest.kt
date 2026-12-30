package net.ankio.ledger.ocr

import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.CategoryChoiceSource
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantPreference
import org.junit.Assert.*
import org.junit.Test

class RecognitionOriginTest {
    private val pkg = PaymentApps.ALIPAY
    private val config = VisionAiConfig(true, true, "custom", "https://example.invalid", "synthetic", 1, true)
    private val granted = ConsentSnapshot(config, "synthetic", true)

    @Test fun alipayOriginRoundTrip() {
        for (automatic in listOf(true, false)) {
            val queued = RecognitionOrigin.queued(pkg, automatic)
            val restored = RecognitionOrigin.parse(if (automatic) "payment_auto:$pkg" else "shake:$pkg")
            assertEquals(queued, restored)
            assertEquals(pkg, restored.packageName)
            assertEquals(automatic, restored.automatic)
            assertTrue(restored.matches(Source.OCR, if (automatic) "payment_auto:$pkg" else "shake:$pkg"))
            assertFalse(restored.matches(Source.IMAGE, "shake:$pkg"))
            assertFalse(restored.matches(Source.OCR, "shake:${PaymentApps.WECHAT}"))
            assertFalse(restored.matches(Source.OCR, if (automatic) "shake:$pkg" else "payment_auto:$pkg"))
        }
    }

    private suspend fun send(origin: RecognitionOrigin, initial: ConsentSnapshot = granted,
        current: () -> ConsentSnapshot? = { initial }, onPost: () -> Unit): VisionBill? {
        val client = VisionAiClient(VisionAiTransport { _, _, _ ->
            onPost()
            """{"choices":[{"message":{"content":"{\"is_bill\":true,\"amount\":\"1.00\",\"direction\":\"expense\"}"}}]}"""
        })
        return client.recognize(byteArrayOf(1), config, "synthetic", 1_800_000_000_000L,
            stillAllowed = { initial.permits(origin, current()) })
    }

    @Test fun noNewEgress() = runBlocking {
        var outboundCalls = 0
        for (origin in listOf(pkg, "payment_auto:$pkg", "payment_auto", "screenshot_watch", "", "unknown", "share:$pkg",
            "shake:", "shake:payment_auto:$pkg", "shake:com.android.systemui").map(RecognitionOrigin::parse) + listOf(
            RecognitionOrigin.queued(pkg, true), RecognitionOrigin.parse("share").copy(automatic = true),
            RecognitionOrigin.parse("image").copy(packageName = pkg), RecognitionOrigin.parse("shake:$pkg").copy(automatic = true))) {
            send(origin) { outboundCalls++ }
        }
        assertEquals(0, outboundCalls)
    }

    @Test fun deniedOrRevokedBeforeSend() = runBlocking {
        val origin = RecognitionOrigin.parse("share")
        var outboundCalls = 0
        for (snapshot in listOf(ConsentSnapshot(config.copy(consent = false), "synthetic", true),
            ConsentSnapshot(config, "synthetic", false), ConsentSnapshot(config, null, true),
            ConsentSnapshot(config.copy(enabled = false), "synthetic", true))) {
            send(origin, snapshot) { outboundCalls++ }
        }
        send(origin, current = { ConsentSnapshot(config, "synthetic", true, 2) }) { outboundCalls++ }
        send(origin, current = { null }) { outboundCalls++ }
        send(origin, current = { ConsentSnapshot(config, "changed", true) }) { outboundCalls++ }
        assertEquals(0, outboundCalls)
    }

    @Test fun revokedDuringSendDropsResponse() = runBlocking {
        var outboundCalls = 0
        var active: ConsentSnapshot? = granted
        val response = send(RecognitionOrigin.parse("image"), current = { active }) { outboundCalls++; active = null }
        assertEquals(1, outboundCalls)
        assertNull(response)
    }

    @Test fun authorizedShakeSendsNeitherImageNorProfilesOnMerchantHit() = runBlocking {
        val local = ParsedBill(1234L, Direction.EXPENSE, "合成早餐铺", "其他支出", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("合成", local, engine = "local") }
        val requests = mutableListOf<String>()
        val vision = VisionAiClient(VisionAiTransport { _, _, body ->
            requests += body
            """{"choices":[{"message":{"content":"{\"is_bill\":true,\"amount\":\"12.34\",\"direction\":\"expense\"}"}}]}"""
        })
        val miss = CategoryMemory.Suggestion(null, emptyMap(), listOf("餐饮", "购物", "其他支出"),
            profiles = listOf(CategoryHint("合成提示档案", "购物")))
        val preference = MerchantPreference(requireNotNull(MerchantNames.key(local.merchant)), Direction.EXPENSE, "餐饮")
        suspend fun shake(hint: CategoryMemory.Suggestion) =
            OcrClient(backend, vision, { granted }, CategoryMemory { _, _ -> hint })
                .recognizePrepared(byteArrayOf(1, 2, 3), origin = "shake:$pkg")

        for (hit in listOf(miss.copy(manual = preference), miss.copy(brand = preference),
            miss.copy(memory = "餐饮"), miss.copy(history = mapOf("餐饮" to 3, "购物" to 2)))) {
            val result = shake(hit)
            assertEquals(0, requests.size)
            assertEquals("local", result.engine)
            assertEquals("餐饮", result.bill?.category)
        }
        assertEquals("vision_ai", shake(miss).engine)
        assertEquals(1, requests.size)
        assertTrue(requests.single().contains("AQID"))
        assertTrue(requests.single().contains("合成提示档案"))
    }

    @Test fun authorizedManualOnly() = runBlocking {
        var outboundCalls = 0
        for (channel in listOf("image", "share", "shake:$pkg")) {
            assertNotNull(send(RecognitionOrigin.parse(channel)) { outboundCalls++ })
        }
        assertEquals(3, outboundCalls)
    }

    @Test fun visionMergeCarriesBrandSourceForTheFinalMerchant() = runBlocking {
        val local = ParsedBill(1234L, Direction.EXPENSE, "合成本地商户", "购物", 1_800_000_000_000L, null, true, "")
        val backend = RecognitionBackend { _, _, _, _, _, _ -> RecognitionResult("合成", local) }
        val response = """{"is_bill":true,"amount":"12.34","direction":"expense","merchant":"合成品牌东店","category":"购物"}"""
        val vision = VisionAiClient(VisionAiTransport { _, _, _ ->
            """{"choices":[{"message":{"content":${org.json.JSONObject.quote(response)}}}]}"""
        })
        val branch = requireNotNull(MerchantNames.key("合成品牌东店"))
        val hint = CategoryMemory { merchant, direction ->
            CategoryMemory.Suggestion(null, emptyMap(), listOf("餐饮", "购物"), brand =
                MerchantPreference(branch, direction, "餐饮").takeIf { MerchantNames.key(merchant) == branch })
        }
        val result = OcrClient(backend, vision, { granted }, hint)
            .recognizePrepared(byteArrayOf(1), origin = "share")

        assertEquals("vision_ai", result.engine)
        assertEquals("合成品牌东店", result.bill?.merchant)
        assertEquals("餐饮", result.bill?.category)
        assertEquals(CategoryChoiceSource.BRAND, result.bill?.categorySource)
    }
}
