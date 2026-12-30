package net.ankio.ledger.core

import org.junit.Assert.*
import org.junit.Test

class PaymentNotificationParserTest {
    @Test fun parsesWechatMerchantPaymentVoucher() {
        val match = PaymentNotificationParser.parse(
            packageName = PaymentApps.WECHAT,
            title = "微信支付",
            text = "微信支付凭证：向商户[星巴克咖啡]付款32.50元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(match)
        assertEquals(3250L, match!!.bill.amountCents)
        assertEquals(Direction.EXPENSE, match.bill.direction)
        assertEquals("星巴克咖啡", match.bill.merchant)
        assertTrue(match.bill.reliable)
        assertTrue(match.bill.timeExplicit)
    }

    @Test fun parsesWechatReceiptIncome() {
        val match = PaymentNotificationParser.parse(
            packageName = PaymentApps.WECHAT,
            title = "微信收款助手",
            text = "二维码收款到账128.00元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(match)
        assertEquals(12800L, match!!.bill.amountCents)
        assertEquals(Direction.INCOME, match.bill.direction)
    }

    @Test fun ignoresOrdinaryWechatChatMessagesMentioningMoney() {
        assertNull(
            PaymentNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "张三",
                text = "刚刚转账给你50.00元，记得收款",
                postedAt = 1_798_600_000_000L,
            )
        )
        assertNull(
            PaymentNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "微信支付",
                text = "[3条] 群聊：已付款18.00元",
                postedAt = 1_798_600_000_000L,
            )
        )
    }

    @Test fun ignoresBalanceAndDiscountAmountsWhenPickingPaidTotal() {
        val match = PaymentNotificationParser.parse(
            packageName = PaymentApps.WECHAT,
            title = "微信支付",
            text = "微信支付凭证：付款成功，实付金额¥19.80，已优惠¥2.00，零钱余额¥300.00",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(match)
        assertEquals(1980L, match!!.bill.amountCents)
        assertEquals(Direction.EXPENSE, match.bill.direction)
    }

    @Test fun parsesAlipayExpenseAndIncomeNotifications() {
        val expense = PaymentNotificationParser.parse(
            packageName = PaymentApps.ALIPAY,
            title = "支付宝通知",
            text = "你已成功向美团点评付款26.40元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(expense)
        assertEquals(2640L, expense!!.bill.amountCents)
        assertEquals(Direction.EXPENSE, expense.bill.direction)
        assertEquals("美团点评", expense.bill.merchant)

        val income = PaymentNotificationParser.parse(
            packageName = PaymentApps.ALIPAY,
            title = "收钱码",
            text = "李四通过扫码向你付款88.00元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(income)
        assertEquals(8800L, income!!.bill.amountCents)
        assertEquals(Direction.INCOME, income.bill.direction)
        assertEquals("李四", income.bill.merchant)
    }

    @Test fun rejectsUnsupportedPackagesAndRefundOrFailureNotifications() {
        assertNull(
            PaymentNotificationParser.parse(
                packageName = "com.example.chat",
                title = "微信支付",
                text = "微信支付凭证：已支付10.00元",
            )
        )
        assertNull(
            PaymentNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "微信支付",
                text = "退款到账通知：退款18.50元已退回零钱",
            )
        )
        assertNull(
            PaymentNotificationParser.parse(
                packageName = PaymentApps.WECHAT,
                title = "微信支付",
                text = "扣款失败：余额不足，未能支付18.50元",
            )
        )
    }

    @Test fun sensitiveTextGuardDetectsPaymentVerificationScreens() {
        assertTrue(CapturePrivacy.sensitiveText("微信支付\n请输入支付密码\n¥18.00"))
        assertTrue(CapturePrivacy.sensitiveText("验证指纹以完成确认付款"))
        assertFalse(CapturePrivacy.sensitiveText("支付成功\n星巴克\n¥32.50\n完成"))
    }

    @Test fun parsesBankAppExpenseAndIncomeNotifications() {
        val cmb = PaymentNotificationParser.parse(
            packageName = "cmb.pb",
            title = "招商银行动账通知",
            text = "您尾号6789的储蓄卡在[麦当劳]快捷支付消费人民币36.50元，余额1200.00元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(cmb)
        assertEquals(3650L, cmb!!.bill.amountCents)
        assertEquals(Direction.EXPENSE, cmb.bill.direction)
        assertEquals("麦当劳", cmb.bill.merchant)

        val icbc = PaymentNotificationParser.parse(
            packageName = "com.icbc",
            title = "动账通知",
            text = "您尾号1234账户入账人民币5000.00元，当前余额18000.00元",
            postedAt = 1_798_600_000_000L,
        )
        assertNotNull(icbc)
        assertEquals(500000L, icbc!!.bill.amountCents)
        assertEquals(Direction.INCOME, icbc.bill.direction)
        assertEquals("工商银行", icbc.bill.merchant)
    }

    @Test fun rejectsBankMarketingAndRepaymentReminders() {
        assertNull(
            PaymentNotificationParser.parse(
                packageName = "cmb.pb",
                title = "招商银行",
                text = "限时特惠！信用卡消费满100元立减20元，点击领券",
            )
        )
        assertNull(
            PaymentNotificationParser.parse(
                packageName = "com.chinamworld.main",
                title = "建设银行",
                text = "您尾号8888信用卡本期账单已出，应还金额3200.00元，最后还款日25日",
            )
        )
    }
}
