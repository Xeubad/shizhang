package net.ankio.ledger.core

import org.junit.Assert.*
import org.junit.Test

class MerchantLayoutTest {
    private val paidRows = listOf(line("¥10.00", 300, 600, 528, 670), line("付款成功", 310, 850, 518, 900))

    @Test fun merchantSceneCluesComeOnlyFromProductFields() {
        val rows = paidRows + listOf(
            LocalOcrLine("商品：奶茶"), LocalOcrLine("商品说明 午餐"), LocalOcrLine("商品名称:酸奶"),
            LocalOcrLine("交易说明"), LocalOcrLine("地铁"), LocalOcrLine("商品推荐：打车"),
            LocalOcrLine("付款方式：外卖卡"), LocalOcrLine("广告 打车"), LocalOcrLine("商品"), LocalOcrLine("推荐：打车"),
        )
        val bill = alipay(rows)
        assertEquals(listOf("奶茶", "午餐", "酸奶", "地铁"), bill.sceneClues)
    }

    @Test fun payeeMetadataCannotOutrankAnActualName() {
        for (noise in listOf("收款方信息", "收款方账号：abc***", "收款方账户:abc***")) {
            val bill = alipay(paidRows + listOf(LocalOcrLine(noise), LocalOcrLine("收款方：合成早餐铺")))
            assertEquals(noise, "合成早餐铺", bill.merchant)
        }
    }

    @Test fun splitPayeeFieldsFollowGeometryAndSkipAccountDetails() {
        val rows = paidRows + listOf(
            line("收款方", 60, 950, 210, 990), line("账号", 212, 950, 300, 990),
            line("abc***", 340, 950, 580, 990), line("收款方", 60, 1100, 210, 1140),
            line("：", 220, 1100, 245, 1140), line("合成支付宝便利店", 320, 1100, 680, 1140),
        )
        for (input in listOf(rows, rows.reversed(), rows.shuffled(kotlin.random.Random(31)))) {
            assertEquals("合成支付宝便利店", alipay(input).merchant)
        }
    }

    @Test fun accountAndSplitPlaceholderNearAmountNeverSupplyAName() {
        val noise = listOf(line("收款方账号", 40, 680, 260, 720), line("abc***", 330, 680, 510, 720),
            line("收款方", 60, 950, 210, 990), line("：", 220, 950, 240, 990),
            line("支付宝", 300, 950, 430, 990), line("扣款", 440, 950, 550, 990))
        val rows = paidRows + noise
        for (input in listOf(rows, rows.reversed())) {
            assertEquals("支付宝支出", alipay(input).merchant)
            val transfer = listOf(line("转账给：", 60, 1100, 230, 1140), line("合成茶铺", 320, 1100, 580, 1140))
            assertEquals("合成茶铺", alipay((input + transfer).reversed()).merchant)
        }
    }

    @Test fun splitChannelDirectlyBelowAmountCannotSupplyOrDisplaceAName() {
        val rows = paidRows + listOf(
            line("支付宝", 300, 680, 430, 720), line("扣款", 440, 680, 550, 720),
        )
        for (input in listOf(rows, rows.reversed())) {
            val bill = alipay(input)
            assertEquals("支付宝支出", bill.merchant)
            assertFalse(bill.merchantTrusted)
            assertEquals(1000L, bill.amountCents)
            assertEquals("合成早餐铺", alipay(input + line("合成早餐铺", 290, 530, 538, 570)).merchant)
        }
    }

    @Test fun channelFragmentsAndPaymentFieldsAreUntrustedEvenWithMerchantLabels() {
        for (detail in listOf("付款方式：余额", "支付方式:银行卡", "扣款方式：花呗", "付 款 方 式　余 额",
            "付款时间：12:30", "支付金额：10.00", "交易单号：abc123", "扣 款", "支付", "付款", "微信", "支出",
            "银行卡(1234)", "银行卡支付", "支付宝余额", "零钱余额：100.00元", "当前状态：付款成功")) {
            assertFalse(detail, isTrustedMerchant(detail))
            assertNull(detail, LocalOcrBillParser.cleanMerchantName("收款方：$detail"))
        }
    }

    @Test fun paymentMethodCannotBeParsedAsPayerOrPayee() {
        for (detail in listOf("付款方式：余额", "收款方式：银行卡", "付款方式", "付款方式 招商银行")) {
            assertEquals(detail, "支付宝支出", alipay(paidRows + LocalOcrLine(detail)).merchant)
        }
        assertEquals("合成早餐铺", alipay(paidRows + LocalOcrLine("付款方：合成早餐铺")).merchant)
    }

    @Test fun paymentWordsInsideRealStoreNamesRemainIntact() {
        for (name in listOf("合成支付宝扣款便利店", "合成余额书店", "合成付款方式研究所", "付款方式研究所", "金额咖啡店")) {
            assertEquals(name, LocalOcrBillParser.cleanMerchantName("收款方：$name"))
            assertEquals(name, alipay(paidRows + LocalOcrLine("收款方：$name")).merchant)
            assertEquals(name, alipay(paidRows + line(name, 240, 680, 588, 720)).merchant)
        }
    }

    @Test fun splitNameLabelAndInlineNamePreserveRealStoreText() {
        val name = "合成支付宝 A店"
        val fields = listOf(line("收款方", 60, 950, 210, 990), line("名称", 212, 950, 300, 990),
            line("：", 301, 950, 315, 990), line(name, 320, 950, 680, 990))
        assertEquals(name, alipay((paidRows + fields).reversed()).merchant)
        assertEquals(name, alipay(paidRows + LocalOcrLine("收款方：$name")).merchant)
        assertEquals(name, LocalOcrBillParser.cleanMerchantName("收 款 方 ： $name"))
        assertEquals("合成付款成功书店", alipay(paidRows + LocalOcrLine("收款方：合成付款成功书店")).merchant)
    }

    @Test fun labeledPaymentDetailsCannotReplaceTheActualName() {
        for (detail in listOf("¥10.00", "付款方式：余额", "付款成功 ¥10.00")) {
            val rows = paidRows + listOf(LocalOcrLine("收款方：$detail"), LocalOcrLine("商户名称：合成早餐铺"))
            assertEquals(detail, "合成早餐铺", alipay(rows).merchant)
        }
    }

    @Test fun transferSeparatorsNeverTurnAPlaceholderIntoAName() {
        for (noise in listOf("转账给：支付宝扣款", "扫码付款给:支付宝扣款", "收款方账号：abc***")) {
            val bill = alipay(paidRows + LocalOcrLine(noise))
            assertEquals(noise, "支付宝支出", bill.merchant)
            assertFalse(bill.merchantTrusted)
            assertEquals(1000L, bill.amountCents)
        }
        assertEquals("合成支付宝扣款便利店", alipay(paidRows + LocalOcrLine("转账给：合成支付宝扣款便利店")).merchant)
    }

    @Test fun sharedTrustCheckRejectsStatusAndDecoratedPlaceholdersOnly() {
        for (noise in listOf("付款成功", "收款方：支付宝扣款", "收 款 方 : 支付 宝 扣款", "：支付宝扣款",
            "转账给：支付宝扣款", "收款方信息", "收款方账号：abc***", "支付成功")) {
            assertFalse(noise, isTrustedMerchant(noise))
        }
        for (name in listOf("合成支付宝扣款便利店", "支付宝便利店", "合成付款成功书店", "信息技术书店")) {
            assertTrue(name, isTrustedMerchant(name))
        }
    }

    @Test fun alipayNamedFieldsBeatNearbyNamesInEitherOrder() {
        val payment = listOf(line("合成邻店", 290, 550, 538, 590), line("¥10.00", 300, 600, 528, 670),
            line("付款成功", 310, 850, 518, 900))
        for (fields in listOf(
            listOf(line("商户名称：合成早餐铺", 60, 1100, 620, 1140)),
            listOf(line("收款方", 60, 1100, 230, 1140), line("合成早餐铺", 320, 1100, 580, 1140)),
        )) {
            val rows = payment + fields
            for (input in listOf(rows, rows.reversed())) {
                assertEquals("合成早餐铺", alipay(input).merchant)
            }
        }
        for (noise in listOf("收款方：支付宝扣款", "支付　宝 扣款", "扫码付款给支付宝扣款", "转账给支付宝扣款")) {
            assertEquals(noise, "合成邻店", alipay(payment + line(noise, 165, 672, 663, 712)).merchant)
        }
        val name = "合成支付宝扣款便利店"
        assertEquals(name, alipay(payment + line(name, 165, 672, 663, 712)).merchant)
        val incomplete = alipay(listOf(LocalOcrLine("付款成功"), LocalOcrLine("收款方：合成早餐铺")))
        assertEquals("合成早餐铺", incomplete.merchant)
        assertNull(incomplete.amountCents)
        assertFalse(incomplete.reliable)
    }

    private fun alipay(rows: List<LocalOcrLine>) = LocalOcrBillParser.parse(
        rows, 828, 1800, 1_793_462_400_000L, origin = PaymentApps.ALIPAY
    )!!

    @Test fun walletMerchantBelowAmountBeatsSocialProofAndNavigationAcrossProviders() {
        val rows=listOf(
            line("合成米粉",185,249,325,299),line("等2000+人喜欢",262,314,432,343),
            line("附近门店 >",187,342,306,375),line("门店",27,459,96,501),
            line("交易详情",660,462,788,497),line("-43.00",327,607,499,662),
            line("合成米粉",350,678,477,720),line("支付成功",231,832,346,869),
            line("商户全称",62,1035,179,1070),line("合成餐饮有限公司",231,1036,651,1068))
        for(origin in listOf(PaymentApps.WECHAT,PaymentApps.ALIPAY,"com.unionpay",""))
            for(input in listOf(rows,rows.reversed(),rows.shuffled(kotlin.random.Random(31)))) {
                val bill=LocalOcrBillParser.parse(input,828,1800,1_793_462_400_000L,origin=origin)!!
                assertEquals("merchant for $origin","合成米粉",bill.merchant)
                assertEquals(4300L,bill.amountCents)
            }
    }

    @Test fun socialAndNavigationLabelsNeverBecomeMerchantWhenDisplayNameIsAbsent() {
        for(copy in listOf("等2000+人喜欢","等1万+人喜欢","200人收藏","附近门店>","前往小程序 >","喜欢","门店","服务")) {
            val rows=listOf(line(copy,187,342,506,375),line("-30.00",314,466,512,532),
                line("支付成功",242,693,365,732),line("商户全称",61,868,185,905),
                line("合成美发工作室",243,869,724,906))
            assertEquals(copy,"合成美发工作室",LocalOcrBillParser.parse(rows,828,1800,1_793_462_400_000L)!!.merchant)
        }
    }
    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        LocalOcrLine(text, left, top, right, bottom)

    private fun parse(lines: List<LocalOcrLine>) = LocalOcrBillParser.parse(
        lines, 828, 1800, 1_792_386_000_000L, origin = PaymentApps.TAOBAO
    )!!

    private fun order(store: String) = listOf(
        line(store, 131, 568, 430, 602), line("进店逛逛 >", 645, 586, 790, 623),
        line("88VIP好评率96%，客服平均9秒回复", 131, 614, 577, 644),
        line("实付款¥22.50", 600, 1380, 790, 1420),
        line("订单编号: 5127000000000000001", 30, 1490, 790, 1525)
    )

    @Test fun skewedStoreEntryNeverSelectsReviewOrResponseStatistics() {
        for (name in listOf("合成家居旗舰店", "合成Moonlight")) {
            val lines = order(name)
            for (input in listOf(lines, lines.reversed(), lines.shuffled(kotlin.random.Random(42)))) {
                val bill = parse(input)
                assertEquals(name, bill.merchant)
                assertEquals(2250L, bill.amountCents)
                assertEquals("5127000000000000001", bill.transactionId)
                assertTrue(bill.reliable)
            }
        }
    }

    @Test fun reviewStatisticsAloneAreNotAMerchant() {
        val bill = parse(order("合成家居旗舰店").filterNot { it.text == "合成家居旗舰店" })
        assertEquals("淘宝支出", bill.merchant)
    }

    private fun foodSection() = listOf(
        line("配送地址", 40, 879, 170, 910), line("合成街道8栋", 178, 879, 500, 910),
        line("商品费用", 38, 1179, 177, 1219),
        line("合成米粉 >", 38, 1258, 190, 1288), line("收藏", 687, 1256, 773, 1290),
        line("共2件", 225, 1353, 300, 1386), line("合计¥35.8", 631, 1346, 789, 1388),
        line("合成推荐店 >", 40, 1600, 300, 1635)
    )

    @Test fun lowerGoodsSectionUsesStoreBesideFavoriteInsteadOfAddressOrAdvertisement() {
        for (favorite in listOf("收藏", "台收藏")) {
            val lines = foodSection().map { if (it.text == "收藏") it.copy(text = favorite) else it }
            for (input in listOf(lines, lines.reversed())) {
                val bill = parse(input)
                assertEquals("合成米粉", bill.merchant)
                assertEquals(3580L, bill.amountCents)
                assertTrue(bill.reliable)
            }
        }
    }

    @Test fun goodsSectionWithoutFavoriteAnchorDoesNotInventMerchant() {
        assertEquals("淘宝支出", parse(foodSection().filterNot { it.text == "收藏" }).merchant)
    }

    @Test fun multipleStoresInGoodsSectionRemainAmbiguous() {
        val lines = foodSection() + listOf(
            line("另一家合成店 >", 38, 1305, 230, 1335), line("收藏", 687, 1305, 773, 1335)
        )
        assertEquals("淘宝支出", parse(lines).merchant)
    }
}
