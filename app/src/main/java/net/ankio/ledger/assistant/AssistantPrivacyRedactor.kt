package net.ankio.ledger.assistant

/**
 * 出站隐私脱敏器：保留日期、金额、分类、正常商业品牌与账户类型等财务分析所需字段，
 * 仅对真人姓名 / 个人转账对象及手机号、身份证号、银行卡号、邮箱、长单号做本机脱敏。
 * 单轮对话复用同一实例，使同一联系人在同轮多次工具调用中保持稳定编号（个人联系人#1）。
 */
class AssistantPrivacyRedactor {
    private val personAliases = linkedMapOf<String, String>()

    @Synchronized
    private fun aliasFor(rawName: String): String {
        val key = rawName.trim().lowercase()
        if (key.isEmpty()) return "个人联系人"
        return personAliases.getOrPut(key) { "个人联系人#${personAliases.size + 1}" }
    }

    /** 商户名脱敏：商业品牌保留，个人转账/红包对象与裸中文人名替换为「个人联系人#N」。 */
    fun redactMerchant(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val noPii = stripHardPii(trimmed)
        // 1. 「向张三转账」
        TO_TRANSFER_PATTERN.matchEntire(noPii)?.let { m ->
            val target = m.groupValues[1].trim()
            return if (shouldRedactCounterparty(target)) "向${aliasFor(target)}转账" else noPii
        }
        // 2. 「转账给张三」「付款给李四」
        GIVE_TRANSFER_PATTERN.matchEntire(noPii)?.let { m ->
            val prefix = m.groupValues[1]
            val target = m.groupValues[2].trim()
            return if (shouldRedactCounterparty(target)) "$prefix${aliasFor(target)}" else noPii
        }
        // 3. 「微信转账-张三」「微信红包-李四」「亲属卡-王五」「收款方：赵六」
        PREFIXED_TRANSFER_PATTERN.matchEntire(noPii)?.let { m ->
            val prefix = m.groupValues[1]
            val sep = m.groupValues[2]
            val target = m.groupValues[3].trim()
            return if (shouldRedactCounterparty(target)) "$prefix$sep${aliasFor(target)}" else noPii
        }
        // 4. 平台脱敏人名，如「张*」「*明」「王**」
        if (MASKED_NAME_PATTERN.matches(noPii)) return aliasFor(noPii)
        // 5. 裸 2~4 字中文人名（排除知名商业品牌与商业后缀）
        if (looksLikeBareChineseName(noPii)) return aliasFor(noPii)
        return noPii
    }

    /** 账户名脱敏：保留账户/银行名称，脱敏可能夹带的长卡号、手机号或人名尾缀。 */
    fun redactAccount(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val noPii = stripHardPii(trimmed)
        if (MASKED_NAME_PATTERN.matches(noPii) || looksLikeBareChineseName(noPii)) return aliasFor(noPii)
        return redactInlineNames(noPii)
    }

    /** 自由文本脱敏（用于账单备注、洞察文案、历史回答摘要）：脱敏硬 PII 与语境人名。 */
    fun redactText(raw: String?, maxLength: Int = 0): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        var out = stripHardPii(trimmed)
        out = INLINE_TRANSFER_PATTERN.replace(out) { m ->
            val prefix = m.groupValues[1]
            val target = m.groupValues[2].trim()
            if (shouldRedactCounterparty(target)) "$prefix${aliasFor(target)}" else m.value
        }
        out = MASKED_NAME_INLINE_PATTERN.replace(out) { m -> aliasFor(m.value) }
        out = redactInlineNames(out)
        return if (maxLength > 0 && out.length > maxLength) out.take(maxLength) + "…" else out
    }

    private fun redactInlineNames(text: String): String =
        ACTION_PERSON_PATTERN.replace(text) { m ->
            val verb = m.groupValues[1]
            val candidate = m.groupValues[2]
            when {
                looksLikeBareChineseName(candidate) -> "$verb${aliasFor(candidate)}"
                candidate.length == 3 && looksLikeBareChineseName(candidate.substring(0, 2)) ->
                    "$verb${aliasFor(candidate.substring(0, 2))}${candidate[2]}"
                else -> m.value
            }
        }

    private fun stripHardPii(input: String): String {
        var out = EMAIL_PATTERN.replace(input, "[邮箱]")
        out = ID_CARD_PATTERN.replace(out, "[身份证号]")
        out = BANK_CARD_PATTERN.replace(out, "[银行卡号]")
        out = MOBILE_PATTERN.replace(out, "[手机号]")
        out = LONG_NUMBER_PATTERN.replace(out, "[编号]")
        return out
    }

    private fun shouldRedactCounterparty(target: String): Boolean {
        if (target.isEmpty() || target.startsWith("[") || target.startsWith("个人联系人")) return false
        if (target in KNOWN_COMMERCIAL_BRANDS) return false
        if (COMMERCIAL_HINTS.any { target.contains(it) }) return false
        return true
    }

    internal fun looksLikeBareChineseName(value: String): Boolean {
        if (value.length !in 2..4) return false
        if (!CJK_ONLY.matches(value)) return false
        if (value in KNOWN_COMMERCIAL_BRANDS) return false
        if (COMMERCIAL_HINTS.any { value.contains(it) }) return false
        val hasCompoundSurname = value.length >= 3 && COMPOUND_SURNAMES.any { value.startsWith(it) }
        val hasSingleSurname = value.length in 2..3 && value[0] in COMMON_SURNAMES
        return hasCompoundSurname || hasSingleSurname
    }

    companion object {
        private val EMAIL_PATTERN = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        private val ID_CARD_PATTERN = Regex("""(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""")
        private val BANK_CARD_PATTERN = Regex("""(?<!\d)(?:62\d{14,17}|4\d{15}|5[1-5]\d{14}|3[47]\d{13})(?!\d)""")
        private val MOBILE_PATTERN = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
        private val LONG_NUMBER_PATTERN = Regex("""(?<!\d)\d{12,}(?!\d)""")

        private val TO_TRANSFER_PATTERN = Regex("""^向\s*([^\s\-—:：/·]{1,12}?)\s*转账$""")
        private val GIVE_TRANSFER_PATTERN = Regex("""^(转账给|付款给|收款来自|发红包给|红包给)\s*([^\s\-—:：/·]{1,16})$""")
        private val PREFIXED_TRANSFER_PATTERN = Regex(
            """^(微信转账|支付宝转账|微信红包|支付宝红包|个人收款|二维码收款|亲属卡|群收款|收款方|付款方|转账|红包)(\s*[-—:：/·]\s*)(.+)$"""
        )
        private val INLINE_TRANSFER_PATTERN = Regex(
            """(转账给|付款给|发红包给|微信转账-|支付宝转账-|微信红包-|支付宝红包-|亲属卡-|收款方[:：])([\u4e00-\u9fa5*·]{1,6})"""
        )
        private val MASKED_NAME_PATTERN = Regex("""^(?:[\u4e00-\u9fa5]\*{1,3}|\*{1,2}[\u4e00-\u9fa5]{1,2}|[\u4e00-\u9fa5]\*[\u4e00-\u9fa5])$""")
        private val MASKED_NAME_INLINE_PATTERN = Regex("""(?<![\u4e00-\u9fa5])(?:[\u4e00-\u9fa5]\*{1,2}[\u4e00-\u9fa5]?|\*{1,2}[\u4e00-\u9fa5]{1,2})(?![\u4e00-\u9fa5])""")
        private val ACTION_PERSON_PATTERN = Regex(
            """(给|帮|还|向|找|替|和|跟)([\u4e00-\u9fa5]{2,3})(?=[转买付借还发吃拼带送钱款账费饭餐车票礼的了一两，,。！!？?\s]|$)"""
        )
        private val CJK_ONLY = Regex("""^[\u4e00-\u9fa5]{2,4}$""")

        private val COMPOUND_SURNAMES = setOf(
            "欧阳", "司马", "上官", "诸葛", "慕容", "端木", "公孙", "司徒", "皇甫",
            "夏侯", "宇文", "长孙", "东方", "南宫", "令狐", "独孤", "尉迟", "轩辕",
        )

        // 覆盖中国大陆前 ~180 个高频姓氏
        private const val COMMON_SURNAMES =
            "王李张刘陈杨黄赵周吴徐孙马朱胡郭何林罗高郑梁谢宋唐许邓冯韩曹曾彭萧蔡潘田董袁于余叶蒋杜苏魏程吕丁沈任姚卢傅钟姜崔谭廖范汪陆金石戴贾韦夏邱方侯邹熊孟秦白江阎薛尹段雷黎史龙陶贺顾毛郝龚邵万钱严赖武戴莫孔向汤常康施牛洪龚" +
                "邢倪庄聂章鲁岳齐靳梅盛童欧甄项曲成游阳裴席卫查屈鲍位覃霍翁隋植甘景薄单包司柏宁柯阮桂闵欧阳解强柴华车冉房边辜吉饶刁瞿戚丘古米池滕晋苑邬臧畅宫来嵺苟全褚廉简娄盖符奚木穆党燕郎邸冀谈姬屠连郜晏静"

        // 常见姓氏起头或易与人名混淆的商业品牌白名单
        private val KNOWN_COMMERCIAL_BRANDS = setOf(
            "肯德基", "麦当劳", "必胜客", "星巴克", "瑞幸", "库迪", "喜茶", "奈雪", "蜜雪",
            "海底捞", "盒马", "山姆", "永辉", "全家", "罗森", "沃尔玛", "大润发", "胖东来",
            "李宁", "王老吉", "杨国福", "钱大妈", "蔡林记", "徐福记", "马记永", "陈香贵",
            "陶陶居", "周黑鸭", "周大福", "周生生", "周六福", "老凤祥", "潘多拉", "屈臣氏",
            "张亮", "老乡鸡", "袁记", "霸王茶姬", "茶颜悦色", "古茗", "沪上阿姨", "书亦",
            "顺丰", "菜鸟", "圆通", "中通", "申通", "韵达", "极兔", "德邦", "京东", "淘宝",
            "天猫", "拼多多", "美团", "饿了么", "滴滴", "高德", "携程", "飞猪", "去哪儿",
            "同程", "微信", "支付宝", "苹果", "华为", "小米", "腾讯", "阿里", "字节", "抖音",
            "快手", "哔哩", "小红书", "百度", "网易", "知乎", "豆瓣", "闲鱼", "得物", "唯品会",
            "苏宁", "国美", "宜家", "迪卡侬", "优衣库", "无印良品", "名创优品", "海底捞",
            "西贝", "太二", "费大厨", "外婆家", "绿茶", "萨莉亚", "汉堡王", "塔斯汀", "华莱士",
            "绝味", "煌上煌", "良品铺子", "三只松鼠", "来伊份", "百果园", "叮咚", "朴朴",
            "中石化", "中石油", "中国移动", "中国联通", "中国电信", "国家电网",
        )

        // 出现这些商业/场所/商品/服务词时视为普通商户，不当作真人姓名
        private val COMMERCIAL_HINTS = listOf(
            "店", "馆", "厅", "行", "社", "堂", "坊", "轩", "阁", "园", "厂", "部", "站", "院", "局",
            "司", "网", "通", "卡", "宝", "付", "城", "楼", "屋", "铺", "摊", "场", "中心", "广场",
            "烧烤", "火锅", "面", "粉", "饭", "餐", "厨", "菜", "饮", "茶", "啡", "咖", "奶", "酒",
            "肉", "鱼", "鸡", "鸭", "猪", "牛", "羊", "果", "蔬", "鲜", "焙", "饼", "糕", "糖", "甜",
            "食", "味", "煲", "粥", "饺", "包", "串", "卤", "炸", "烤", "炒", "汤", "锅",
            "超市", "便利", "百货", "商场", "药", "医", "诊", "洗", "修", "车", "停", "油", "电",
            "水", "气", "暖", "物业", "房", "租", "学", "校", "书", "纸", "衣", "鞋", "帽", "饰",
            "妆", "美", "发", "健", "泳", "影", "戏", "玩", "游", "乐", "票", "旅", "宿", "航", "铁",
            "运", "递", "送", "达", "科", "技", "数", "码", "软", "件", "云", "银", "保", "证", "金",
            "财", "税", "政", "务", "信", "联", "移", "动", "广", "播", "传", "媒", "企", "业", "团",
            "室", "品", "官", "方", "自", "营", "旗", "舰", "专", "卖", "直", "营", "会员", "订阅",
            "外卖", "打车", "出行", "单车", "地铁", "公交", "高速", "充电", "话费", "宽带", "充值",
            "商城", "平台", "服务", "集团", "有限", "商贸", "贸易", "餐饮", "食品", "生鲜", "百货",
            "市场", "农贸", "批发", "零售", "影城", "酒店", "民宿", "宾馆", "客栈", "诊所", "药房",
            "快递", "物流", "航空", "铁路", "景区", "公园", "书店", "文具", "花店", "理发", "美容",
            "健身", "口腔", "眼科", "宠物", "母婴", "家电", "家居", "建材", "五金", "数码", "电脑",
            "手机", "配件", "维修", "家政", "保洁", "搬家", "洗衣", "干洗", "摄影", "打印", "图文",
        )
    }
}
