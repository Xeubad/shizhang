package net.ankio.ledger.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MigrationAdaptersTest {
    @Test fun sameNameDifferentParentsHaveDistinctIdentities() {
        val categories = JSONArray(listOf("父一", "父二").map { JSONObject().put("name", "同名").put("parent", it) })
        val target = JSONObject().put("customCategories", JSONObject().put("expense", categories))
        assertEquals(2, target.migrationRows().size)
    }

    @Test fun emptyNestedTablesAreEmpty() {
        val target = JSONObject().put("reimbursement", JSONObject().put("links", JSONArray()))
        val preview = syntheticPlan("same").source
        assertEquals("EMPTY", MigrationPlanner.planImport(preview, TargetSnapshot(1, target), emptyList()).mode)
    }

    @Test fun localForgetSurvivesHigherForeignSequence() {
        val plan = syntheticPlan("forgotten")
        val target = plan.target.copyData()
        target.rows("forgottenThrough").first().put("at", 1L)
        val result = MigrationPlanner.planImport(plan.source, TargetSnapshot(8, target), plan.decisions)
        assertEquals("SKIP", result.entities.single { it.kind == "merchantChoices" }.action)
        assertEquals("SKIP", result.entities.single { it.kind == "merchantProfiles" }.action)
    }

    private fun rich(edit: (JSONObject) -> Unit): ImportPlan {
        val base = syntheticPlan("fullRich")
        val root = base.source.manifest()
        edit(root.getJSONObject("ledger"))
        val source = ImportPreview(base.source.format, 10, base.sourceHash, base.source.sections,
            emptyList(), verified = root.toString())
        return MigrationPlanner.planImport(source, base.target, base.decisions)
    }

    @Test fun skippedExpenseCannotLeaveOrphanedClaim() {
        val plan = rich { ledger ->
            val data = ledger.getJSONObject("reimbursement")
            val uid = "00000000-0000-0000-0000-000000000099"
            data.put("attachments", JSONArray()).put("links", JSONArray())
            data.getJSONArray("claims").put(JSONObject().put("uid", uid).put("title", "合成报销")
                .put("claimant", "甲").put("company", "乙").put("reason", "合成").put("department", "")
                .put("project", "").put("costCenter", "").put("createdAt", 1700000005000L)
                .put("submittedAt", JSONObject.NULL).put("workflowStatus", "draft"))
            data.getJSONArray("items").put(JSONObject().put("claimUid", uid).put("recordUid", syntheticUid("expense")))
        }
        assertTrue(plan.blockers.toString(), plan.canApply)
        val skips = listOf(Resolution("record", syntheticUid("expense"), "SKIP")) + plan.decisions
        val result = MigrationPlanner.planImport(plan.source, plan.target, skips)
        assertTrue(result.blockers.any { "报销单" in it })
        assertTrue(result.entities.any { it.kind == "items" && it.action == "SKIP" })
    }

    @Test fun explicitScenesSurviveWithoutTurningAutomaticCategoryIntoPreference() {
        val plan = rich { ledger ->
            ledger.put("merchantChoices", JSONArray())
            ledger.rows("merchantProfiles").single().put("source", "auto").put("category", "餐饮")
                .put("scenes", JSONArray().put(JSONObject().put("id", "one").put("path", "交通/打车")
                    .put("keywords", JSONArray().put("快车"))))
        }
        assertTrue(plan.blockers.toString(), plan.canApply)
        val profile = JSONObject(plan.expected.entries.single { it.key.kind == "merchantProfiles" }.value)
        assertEquals("", profile.getString("category"))
        assertEquals("交通/打车", profile.rows("scenes").single().getString("path"))
        assertFalse(plan.expected.keys.any { it.kind == "merchantChoices" })
    }

    @Test fun legacyPreferenceAndDirectionlessAlias() {
        val plan = syntheticPlan("fullRich")
        assertEquals("SKIP", plan.entities.single { it.kind == "confirmedAliases" }.action)
        val choice = JSONObject(plan.expected.entries.single { it.key.kind == "merchantChoices" }.value)
        val profile = JSONObject(plan.expected.entries.single { it.key.kind == "merchantProfiles" }.value)
        assertEquals(MerchantNames.key("合成甲"), choice.getString("key"))
        assertEquals(choice.getString("key"), profile.getString("key"))
        assertEquals("合成甲", choice.getString("name"))
        assertEquals("SET", choice.getString("mode"))
        assertFalse(choice.has("recordUid"))
    }

    @Test fun forgottenKeyDoesNotBecomeDisplayNameOrGetHashedTwice() {
        val key = requireNotNull(MerchantNames.key("合成乙"))
        for (plan in listOf(syntheticPlan("fullRich"), rich { ledger ->
            ledger.rows("forgottenThrough").single().put("key", key)
        }, rich { ledger ->
            ledger.rows("forgottenThrough").single().put("key", key).put("name", "")
        })) {
            assertTrue(plan.blockers.toString(), plan.canApply)
            val row = JSONObject(plan.expected.entries.single { it.key.kind == "forgottenThrough" }.value)
            assertEquals(key, row.getString("key"))
            assertEquals("", row.getString("name"))
        }
    }

    @Test fun sequencesPreserveForgetOrderAndRejectStaleChoice() {
        val key = MigrationKey("merchantChoices", "甲")
        val barrier = MigrationKey("forgottenThrough", "甲")
        fun rows(seq: Long, cutoff: Long) = mapOf(key to JSONObject().put("at", seq).toString(),
            barrier to JSONObject().put("at", cutoff).toString()).persistedRows()
        assertEquals(rows(5, 1), rows(10001, 9999))
        assertThrows(IllegalArgumentException::class.java) { rows(3, 3) }
    }

    @Test fun cannotShadowSlashCategory() {
        val plan = rich { ledger ->
            ledger.getJSONObject("customCategories").getJSONArray("expense")
                .put(JSONObject().put("name", "会员")).put(JSONObject().put("name", "通讯").put("parent", "会员"))
        }
        assertFalse(plan.canApply)
    }

    @Test fun cyclicAliasesBlocked() {
        val plan = rich { ledger ->
            val aliases = ledger.getJSONArray("confirmedAliases")
            aliases.getJSONObject(0).put("direction", "EXPENSE")
            aliases.put(JSONObject().put("direction", "EXPENSE").put("alias", "合成甲").put("brand", "合成甲分店").put("confirmed", true))
        }
        assertFalse(plan.canApply)
    }

    @Test fun sameAliasInTwoDirectionsIsDistinct() {
        val aliases = JSONArray(listOf("EXPENSE", "INCOME").map { JSONObject().put("alias", "甲").put("direction", it) })
        assertEquals(2, JSONObject().put("confirmedAliases", aliases).migrationRows().size)
    }
}
