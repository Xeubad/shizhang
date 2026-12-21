package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MerchantSceneTest {
    private val rules = listOf(
        MerchantScene("1", listOf("茶", "豆浆"), "餐饮"),
        MerchantScene("2", listOf("绿茶礼盒", "COFFEE"), "购物"),
        MerchantScene("3", listOf("礼盒包装"), "日用"),
    )
    private fun match(vararg fields: String, valid: Set<String> = setOf("餐饮", "购物", "日用")) =
        MerchantScenes.match(rules, fields.toList(), valid)

    @Test fun longestAvailableKeywordWinsWithinOneFieldOnly() {
        assertEquals("购物", match("春季绿茶礼盒"))
        assertEquals("购物", match("Ｃｏｆ ｆｅｅ"))
        assertEquals("餐饮", match("绿茶", "礼盒"))
        assertEquals("餐饮", match("绿茶礼盒", valid = setOf("餐饮")))
        assertNull(match("绿茶礼盒包装"))
        assertNull(match())
        assertNull(match("早餐"))
        assertEquals("餐饮", MerchantScenes.match(rules + MerchantScene("4", listOf("咖啡"), "餐饮"),
            listOf("豆浆", "咖啡"), setOf("餐饮")))
    }

    @Test fun sceneCodecPreservesIdsAndRejectsAmbiguousOrMalformedInput() {
        val encoded = MerchantScenes.json(rules)
        val profile = JSONObject().put("scenes", encoded)
        assertEquals(rules, MerchantScenes.decode(profile))
        assertTrue(MerchantScenes.decode(JSONObject()).isEmpty())
        for (invalid in listOf(JSONArray(), JSONArray().put(" "), JSONArray().put(12), JSONArray().put("x".repeat(41)),
            JSONArray().put("a\nb"), JSONArray(List(11) { it.toString() }))) {
            assertThrows(IllegalArgumentException::class.java) { MerchantScenes.keywords(invalid) }
        }
        assertEquals(listOf("A"), MerchantScenes.keywords(JSONArray().put(" A ").put("a")))
        encoded.put(encoded.getJSONObject(0))
        assertThrows(IllegalArgumentException::class.java) { MerchantScenes.decode(profile) }
    }
}
