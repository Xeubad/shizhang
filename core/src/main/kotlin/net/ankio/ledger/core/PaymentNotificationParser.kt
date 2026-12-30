package net.ankio.ledger.core

import java.security.MessageDigest
import java.text.Normalizer

data class NotificationBillMatch(
    val bill: ParsedBill,
    val eventKey: String,
    val rawSummary: String,
)

/**
 * Pure parser for system payment notifications (WeChat Pay, Alipay, UnionPay, and major Chinese banks).
 * Designed to fail closed on ordinary chats, verification codes, marketing promos, pending payments,
 * or ambiguous multi-amount messages so no non-payment notification is ever booked.
 */
object PaymentNotificationParser {
    const val UNIONPAY = "com.unionpay"

    val BANK_PACKAGES: Map<String, String> = mapOf(
        "cmb.pb" to "招商银行",
        "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.icbc" to "工商银行",
        "com.chinamworld.main" to "建设银行",
        "com.android.bankabc" to "农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.ecitic.bank.mobile" to "中信银行",
        "com.cgbchina.xpt" to "广发银行",
        "com.pingan.paces.ccms" to "平安口袋银行",
        "com.spdbccc.app" to "浦大喜奔",
        "cn.com.spdb.mobilebank.per" to "浦发银行",
        "com.cib.cibmb" to "兴业银行",
        "cn.com.cmbc.newmbank" to "民生银行",
        "com.cebbank.mobile.cemb" to "光大银行",
        "com.yitong.mbank.psbc" to "邮储银行",
        "com.jd.jrapp" to "京东金融",
        "com.sankuai.meituan" to "美团",
    )

    val SUPPORTED_PACKAGES: Set<String> =
        setOf(PaymentApps.WECHAT, PaymentApps.ALIPAY, UNIONPAY) + BANK_PACKAGES.keys

    private val wechatOfficialTitles = listOf("微信支付", "微信收款助手", "微信支付凭证", "服务通知")
    private val wechatOfficialBodyMarkers = listOf(
        "微信支付凭证", "微信支付收款", "二维码收款到账", "微信支付扣款",
        "微信支付：", "微信支付:", "微信支付通知", "收款到账通知"
    )
    private val chatNoiseMarkers = listOf(
        "发来一条消息", "发来一张图片", "发来一段语音", "发来一个表情",
        "语音通话", "视频通话", "请求加你为好友", "邀请你加入群聊",
        "验证码", "动态码", "登录确认", "安全验证", "余额不足", "扣款失败",
        "支付失败", "付款失败", "转账失败", "交易失败", "待支付", "等待付款",
        "提醒你", "向你发起", "请确认收款", "过期未领取",
        "本期账单", "账单已出", "最低还款", "还款提醒", "最后还款日",
        "领券", "立减金", "抽奖", "积分兑换", "限时特惠", "免息分期", "授信额度",
    )
    private val groupCountPrefix = Regex("^\\[\\d+条\\]")
    private val refundMarkers = listOf("退款到账", "退款成功", "已退回", "退款通知", "原路退回")

    private val incomeMarkers = listOf(
        "收款到账", "二维码收款", "微信支付收款", "向你付款", "向您付款",
        "支付宝到账", "成功收款", "收到转账", "收款通知", "收入", "转入", "到账", "入账"
    )
    private val expenseMarkers = listOf(
        "付款成功", "支付成功", "扣款成功", "微信支付凭证", "消费", "支出",
        "付款", "支付", "扣款", "转出", "转账", "快捷支付", "网上支付", "刷卡"
    )
    private val bankTransactionMarkers = listOf(
        "消费", "支出", "扣款", "转出", "转账", "快捷支付", "网上支付", "支付", "付款", "入账", "转入", "收入", "到账"
    )

    private val amountWithCurrency = Regex(
        "(?:(?:人民币|RMB|[¥￥])\\s*([0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]{1,2})?|[0-9]{1,9}(?:\\.[0-9]{1,2})?)" +
            "|([0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]{1,2})?|[0-9]{1,9}(?:\\.[0-9]{1,2})?)\\s*元)"
    )
    private val labeledAmount = Regex(
        "(?:实付金额|实付款|付款金额|支付金额|消费金额|扣款金额|支出金额|入账金额|收款金额|到账金额|转账金额|交易金额|金额)[：:是为]?\\s*(?:人民币|RMB|[¥￥])?\\s*([0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]{1,2})?|[0-9]{1,9}(?:\\.[0-9]{1,2})?)\\s*元?"
    )
    private val nonTransactionAmountPrefix = Regex(
        "(?:余额|剩余|可用额度|可用|额度|优惠|立减|满减|抵扣|红包|代金券|优惠券|积分|手续费|限额|最高|高达|满)\\s*[：:为]?\\s*$"
    )

    private val merchantPatterns = listOf(
        Regex("向商户[\\[【「]?([^\\]】」\\s，,。：:]{1,40})[\\]】」]?(?:付款|支付|转账)"),
        Regex("向[\\[【「]?([^\\]】」\\s，,。：:]{1,40})[\\]】」]?(?:付款|支付|转账)"),
        Regex("(?:商户|商家|收款方|交易对象|付款方|对方)[名称]?[：:]\\s*([^\\n，,。；;]{1,40})"),
        Regex("在[\\[【「]?([^\\]】」\\s，,。：:]{1,40})[\\]】」]?(?:快捷支付|网上支付|消费|付款|支付|刷卡)"),
        Regex("([^\\n，,。；;：:]{1,30})通过扫码向(?:你|您)付款"),
        Regex("(?:交易商户|消费商户)[：:]\\s*([^\\n，,。；;]{1,40})"),
    )

    fun parse(
        packageName: String,
        title: String?,
        text: String?,
        bigText: String? = null,
        subText: String? = null,
        postedAt: Long = System.currentTimeMillis(),
    ): NotificationBillMatch? {
        if (packageName !in SUPPORTED_PACKAGES) return null
        val cleanTitle = clean(title)
        val primaryBody = clean(bigText).ifBlank { clean(text) }
        val secondaryBody = clean(text)
        val body = listOf(primaryBody, secondaryBody, clean(subText))
            .filter(String::isNotBlank)
            .distinct()
            .joinToString("\n")
        if (body.isBlank()) return null

        val combined = listOf(cleanTitle, body).filter(String::isNotBlank).joinToString("\n")
        if (chatNoiseMarkers.any(combined::contains)) return null
        if (refundMarkers.any(combined::contains)) return null
        if (TransactionRejection.reason(combined, manualCapture = false) != null) return null

        when {
            packageName == PaymentApps.WECHAT -> {
                if (!isOfficialWechatPaymentNotification(cleanTitle, body)) return null
            }
            packageName == PaymentApps.ALIPAY -> {
                if (!isOfficialAlipayPaymentNotification(cleanTitle, combined)) return null
            }
            packageName in BANK_PACKAGES -> {
                if (!isBankTransactionNotification(combined)) return null
            }
        }

        val direction = detectDirection(combined) ?: return null
        val amountCents = extractUniqueAmountCents(body) ?: extractUniqueAmountCents(combined) ?: return null
        if (amountCents <= 0L) return null

        val merchant = extractMerchant(packageName, cleanTitle, body)
        val effectiveTime = postedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        val bill = ParsedBill(
            amountCents = amountCents,
            direction = direction,
            merchant = merchant,
            category = if (direction == Direction.INCOME) "其他收入" else "其他",
            occurredAt = effectiveTime,
            transactionId = null,
            reliable = true,
            reason = "",
            timeExplicit = true,
            categorySource = CategoryChoiceSource.FALLBACK,
        )

        val minuteBucket = (postedAt / 60_000L).coerceAtLeast(0L)
        val keyMaterial = "notification_auto|$packageName|$minuteBucket|${direction.name}|$amountCents|${merchant.lowercase()}"
        val eventKey = "notification_auto:${sha256(keyMaterial)}"
        val summary = buildString {
            if (cleanTitle.isNotBlank()) append(cleanTitle).append("：")
            append(primaryBody.ifBlank { secondaryBody })
        }.take(512)
        return NotificationBillMatch(bill = bill, eventKey = eventKey, rawSummary = summary)
    }

    private fun isOfficialWechatPaymentNotification(title: String, body: String): Boolean {
        if (groupCountPrefix.containsMatchIn(body)) return false
        val officialTitle = wechatOfficialTitles.any { title == it || title.startsWith(it) }
        val officialBody = wechatOfficialBodyMarkers.any(body::contains)
        if (!officialTitle && !officialBody) return false
        if (title.startsWith("服务通知") && !officialBody &&
            listOf("付款", "支付成功", "扣款", "收款", "到账", "消费").none(body::contains)
        ) {
            return false
        }
        return true
    }

    private fun isOfficialAlipayPaymentNotification(title: String, combined: String): Boolean {
        val paymentKeyword = listOf("付款", "支付", "支出", "消费", "扣款", "收款", "到账", "转账", "收入", "花呗")
        return paymentKeyword.any(combined::contains) && !title.contains("消息")
    }

    private fun isBankTransactionNotification(combined: String): Boolean {
        val hasTxKeyword = bankTransactionMarkers.any(combined::contains)
        if (!hasTxKeyword) return false
        // Require either a bank card/account clue or explicit completed-payment phrasing so generic
        // bank promo messages mentioning "消费满100元" never slip through.
        val hasAccountOrCompleted = listOf(
            "尾号", "储蓄卡", "借记卡", "信用卡", "账户", "余额", "动账", "交易通知",
            "付款成功", "支付成功", "扣款成功", "消费成功", "入账", "到账", "已支出", "快捷支付", "网上支付"
        ).any(combined::contains)
        return hasAccountOrCompleted
    }

    private fun detectDirection(text: String): Direction? {
        val hasIncome = incomeMarkers.any(text::contains)
        val hasExpense = expenseMarkers.any(text::contains)
        return when {
            hasIncome && !hasExpense -> Direction.INCOME
            hasExpense && !hasIncome -> Direction.EXPENSE
            text.contains("向你付款") || text.contains("向您付款") ||
                text.contains("微信支付收款") || text.contains("二维码收款") ||
                text.contains("收款到账") || text.contains("支付宝到账") ||
                text.contains("收到转账") || text.contains("收款通知") ||
                text.contains("入账") || text.contains("转入") -> Direction.INCOME
            hasExpense -> Direction.EXPENSE
            else -> null
        }
    }

    private fun extractUniqueAmountCents(text: String): Long? {
        val labeled = labeledAmount.findAll(text)
            .mapNotNull { parseAmountCents(it.groupValues[1]) }
            .distinct()
            .toList()
        if (labeled.size == 1) return labeled.single()
        if (labeled.size > 1) return null

        val candidates = amountWithCurrency.findAll(text).mapNotNull { match ->
            val before = text.substring(maxOf(0, match.range.first - 14), match.range.first)
            if (nonTransactionAmountPrefix.containsMatchIn(before)) return@mapNotNull null
            val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
            parseAmountCents(raw)
        }.distinct().toList()
        return candidates.singleOrNull()
    }

    private fun parseAmountCents(raw: String): Long? =
        Money.parseCents(raw.replace(",", "").trim())?.takeIf { it > 0L }

    private fun extractMerchant(packageName: String, title: String, body: String): String {
        for (pattern in merchantPatterns) {
            val found = pattern.find(body)?.groupValues?.getOrNull(1)?.trim()
                ?.trim('「', '」', '[', ']', '【', '】', '"', '\'', '“', '”', '(', ')', '（', '）')
                ?.takeIf {
                    it.isNotBlank() && it !in setOf("商户", "商家", "对方", "你", "您") && !it.startsWith("金额")
                }
            if (found != null) return found.take(60)
        }
        return when (packageName) {
            PaymentApps.WECHAT -> if (title.contains("收款")) "微信收款" else "微信支付"
            PaymentApps.ALIPAY -> "支付宝"
            UNIONPAY -> "云闪付"
            else -> BANK_PACKAGES[packageName] ?: "支付通知"
        }
    }

    private fun clean(value: String?): String =
        Normalizer.normalize(value.orEmpty(), Normalizer.Form.NFKC)
            .replace('\u00A0', ' ')
            .replace(Regex("[ \\t]+"), " ")
            .trim()

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
