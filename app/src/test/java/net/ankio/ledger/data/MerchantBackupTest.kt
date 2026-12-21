package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MerchantBackupTest {
    private fun ledger() = JSONObject("""{"format":"simple-ledger","version":1,"channels":{"ocr":true},"records":[]}""")

    private fun profiles(count: Int) = JSONArray().apply {
        repeat(count) { index ->
            put(JSONObject().put("key", "merchant-${index / 2}")
                .put("direction", Direction.entries[index % 2].name)
                .put("category", "手工分类").put("tags", JSONArray(listOf("出差")))
                .put("name", "商".repeat(121)).put("note", "修改备注").put("updatedAt", 1234567890123L))
        }
    }

    @Test fun restoresSceneOnlyMerchantWithoutInventingDefault() {
        val name = "华南合成商店"
        val scene = JSONObject().put("id", "one").put("keywords", JSONArray().put("零食")).put("path", "餐饮/零食")
        val profile = JSONObject().put("key", MerchantNames.key(name)).put("name", name).put("direction", "EXPENSE")
            .put("source", "auto").put("category", "").put("scenes", JSONArray().put(scene))
        val root = ledger().put("merchantProfiles", JSONArray().put(profile))
        val decoded = LedgerBackup.decodeMetadata(root).merchantProfiles.single()
        assertEquals("", decoded.category)
        assertEquals(listOf(MerchantScene("one", listOf("零食"), "餐饮/零食")), decoded.scenes)
        profile.put("name", "另一家合成商店")
        assertThrows(IllegalArgumentException::class.java) { LedgerBackup.decodeMetadata(root) }
    }

    @Test fun invalidSceneIsNotSilentlyDroppedDuringRestore() {
        val entries = profiles(1)
        val scene = JSONObject().put("id", "first").put("keywords", JSONArray().put(" ")).put("path", "交通/打车")
        entries.getJSONObject(0).put("scenes", JSONArray().put(scene))
        assertThrows(IllegalArgumentException::class.java) {
            LedgerBackup.decodeMetadata(ledger().put("merchantProfiles", entries))
        }
    }

    @Test fun oldBackupWithoutProfilesIsAccepted() {
        assertTrue(LedgerBackup.decodeMetadata(ledger()).merchantProfiles.isEmpty())
    }

    @Test fun bothDirectionsKeepAllFieldsAndSharedKeys() {
        val restored = LedgerBackup.decodeMetadata(ledger().put("merchantProfiles", profiles(1002))).merchantProfiles
        Direction.entries.forEach { direction ->
            assertEquals(501, restored.count { it.direction == direction })
            assertTrue(MerchantProfile("merchant-500", direction, "商".repeat(121), "手工分类",
                listOf("出差"), "修改备注", "user", 1234567890123L) in restored)
        }
    }

    @Test fun rejectsOverflowAndInvalidEntriesInsteadOfPartialRestore() {
        val entries = profiles(5000)
        val root = ledger().put("merchantProfiles", entries)
        assertEquals(5000, LedgerBackup.decodeMetadata(root).merchantProfiles.size)
        entries.put(profiles(1).getJSONObject(0).put("key", "extra"))
        assertThrows(IllegalArgumentException::class.java) { LedgerBackup.decodeMetadata(root) }
        root.put("merchantProfiles", JSONArray().put(JSONObject()))
        assertThrows(IllegalArgumentException::class.java) { LedgerBackup.decodeMetadata(root) }
    }
}
