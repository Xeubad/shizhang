package net.ankio.ledger.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantPrivacyRedactorTest {
    @Test fun redactsPersonalTransfersAndKeepsConsistentAliasWithinTurn() {
        val redactor = AssistantPrivacyRedactor()
        assertEquals("转账给个人联系人#1", redactor.redactMerchant("转账给张三"))
        assertEquals("微信转账-个人联系人#1", redactor.redactMerchant("微信转账-张三"))
        assertEquals("向个人联系人#2转账", redactor.redactMerchant("向李四转账"))
        assertEquals("微信红包-个人联系人#3", redactor.redactMerchant("微信红包-王小明"))
        assertEquals("个人联系人#4", redactor.redactMerchant("陈建国"))
        assertEquals("个人联系人#5", redactor.redactMerchant("张*"))
        assertEquals("个人联系人#6", redactor.redactMerchant("*明"))
        assertEquals("个人联系人#7", redactor.redactMerchant("欧阳明"))
    }

    @Test fun preservesCommercialBrandsAndNormalMerchants() {
        val redactor = AssistantPrivacyRedactor()
        val commercial = listOf(
            "美团外卖", "瑞幸咖啡", "肯德基", "麦当劳", "星巴克", "盒马鲜生",
            "全家便利店", "中国移动", "京东", "拼多多", "滴滴出行", "李宁",
            "王老吉", "杨国福", "周黑鸭", "周大福", "张亮麻辣烫", "老乡鸡",
            "社区菜市场", "楼下早餐店", "地铁出行",
        )
        for (name in commercial) {
            assertEquals("商业商户不应被误脱敏: $name", name, redactor.redactMerchant(name))
        }
    }

    @Test fun redactsHardPiiInMerchantsAccountsAndNotes() {
        val redactor = AssistantPrivacyRedactor()
        assertEquals("尾号[手机号]", redactor.redactText("尾号13812345678"))
        assertEquals("邮箱[邮箱]", redactor.redactText("邮箱user.test@example.com"))
        assertEquals("证件[身份证号]", redactor.redactText("证件11010119900307123X"))
        assertEquals("卡[银行卡号]", redactor.redactText("卡6222021234567890123"))
        assertEquals("单号[编号]", redactor.redactText("单号420000219876543210"))

        val note = redactor.redactText("帮张三买咖啡，联系13900139000")
        assertFalse(note.contains("张三"))
        assertFalse(note.contains("13900139000"))
        assertTrue(note.contains("个人联系人#"))
        assertTrue(note.contains("[手机号]"))
        assertTrue(note.contains("咖啡"))

        val acc = redactor.redactAccount("招商银行6222021234567890123")
        assertTrue(acc.startsWith("招商银行"))
        assertTrue(acc.contains("[银行卡号]"))
        assertFalse(acc.contains("622202"))
    }
}
