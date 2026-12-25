package net.ankio.ledger.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantConversationTest {
    @Test fun everydayChatNeverNeedsLedgerTools() {
        for (text in listOf("你好", "小拾，你是谁呀？", "在不在", "你会查账吗？", "你的性格是什么", "来个笑话",
            "我今天有点累", "今天心情不好，陪我聊会儿", "最近支出太多，压力好大", "最近压力大，总忍不住点外卖",
            "不想查账，陪我说说话", "我想学一下怎么做预算", "你知道怎么减少压力吗", "你好，今天天气怎么样", "HELLO", "最近总点外卖，有点后悔", "你能做什么？", "你好呀，账本小管家", "最近老点外卖")) {
            assertTrue(text, AssistantConversation.isChat(text))
        }
    }

    @Test fun mixedGreetingsAndShortFollowUpsKeepLedgerAccess() {
        for (text in listOf("你好，帮我看预算还够吗", "你好，我昨天花了多少？", "压力好大，帮我查查最近的开销",
            "今天心情不好，能帮我看看这个月的外卖吗？", "那上个月呢", "和上周比呢？", "排除这项再算", "只看这个分类",
            "为什么这个月花这么多？", "是买得多还是单次更贵？", "有没有记重？", "房租多少钱", "今天咖啡", "餐饮呢", "查一下", "本月支出", "最近几笔", "有重复的吗", "AI订阅支出", "这个月我都吃了什么", "所以说12月我花了快800？")) {
            assertFalse(text, AssistantConversation.isChat(text))
        }
    }
}
