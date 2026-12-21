package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Source
import net.ankio.ledger.core.isTrustedMerchant

internal fun LedgerRecord.excludesManualMerchant() = capture.source == Source.MANUAL && !manualMerchantEligible

/** 单个商户的记账档案；只存记账需要的字段，不存原始截图或自由文本。 */
data class MerchantProfile(
    val merchantKey: String,
    val direction: Direction,
    val merchantName: String,
    val category: String,
    val tags: List<String> = emptyList(),
    val note: String = "",
    val source: String = MerchantProfiles.SOURCE_USER,
    val updatedAt: Long = 0,
    val scenes: List<MerchantScene> = emptyList(),
)

/**
 * 商户知识库：分类、标签、备注等按商户归档，供识别决策和提示词参考。
 * 用户改分类或确认入账时写 user 档案；自动入账补写 auto 档案作为低权重先验，不覆盖用户档案。
 */
object MerchantProfiles {
    const val TABLE = "merchant_profiles"
    internal const val HAS_MERCHANT = "(r.source<>'MANUAL' OR COALESCE(r.manual_merchant, TRIM(r.merchant)<>r.category)=1)"
    const val SOURCE_USER = "user"
    const val SOURCE_AUTO = "auto"
    const val RECENT_LIMIT = 20

    fun create(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE (
                merchant_key TEXT NOT NULL, direction TEXT NOT NULL, merchant_name TEXT NOT NULL,
                category TEXT NOT NULL, tags TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(merchant_key, direction))"""
        )
    }

    /** v20：把 v19 的分类记忆搬进档案表，旧表用完即删。 */
    fun migrateFromCategories(db: SQLiteDatabase) {
        create(db)
        if (!tableExists(db, "merchant_categories")) return
        db.execSQL(
            """INSERT OR IGNORE INTO $TABLE(merchant_key, direction, merchant_name, category, source, updated_at)
               SELECT merchant_key, direction, '', category, source, updated_at FROM merchant_categories"""
        )
        db.execSQL("DROP TABLE merchant_categories")
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name = ?", arrayOf(name))
            .use { it.moveToFirst() }

    fun get(db: SQLiteDatabase, merchantKey: String, direction: Direction): MerchantProfile? =
        db.rawQuery(
            "SELECT merchant_name, category, tags, note, source, updated_at FROM $TABLE WHERE merchant_key = ? AND direction = ?",
            arrayOf(merchantKey, direction.name),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            MerchantProfile(
                merchantKey = merchantKey,
                direction = direction,
                merchantName = cursor.getString(0),
                category = cursor.getString(1),
                // 损坏的标签不影响档案本身，按空列表处理。
                tags = runCatching { BillTags.fromStorage(cursor.getString(2)) }.getOrDefault(emptyList()),
                note = cursor.getString(3),
                source = cursor.getString(4),
                updatedAt = cursor.getLong(5),
            )
        }

    fun upsert(db: SQLiteDatabase, profile: MerchantProfile) {
        check(db.insertWithOnConflict(
            TABLE, null,
            ContentValues().apply {
                put("merchant_key", profile.merchantKey)
                put("direction", profile.direction.name)
                put("merchant_name", profile.merchantName)
                put("category", profile.category)
                put("tags", BillTags.toStorage(profile.tags))
                put("note", profile.note)
                put("source", profile.source)
                put("updated_at", profile.updatedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        ) != -1L) { "商户档案写入失败" }
    }

    /**
     * 自动入账学到的分类：只写低权重 auto 档案，已有用户档案绝不覆盖。
     * 兜底分类不写入，避免「其他支出」把后续识别固定住。
     */
    fun learn(
        db: SQLiteDatabase,
        merchant: String,
        direction: Direction,
        category: String,
        now: Long = System.currentTimeMillis(),
        recordUid: String? = null,
    ): Boolean {
        val name = merchant.trim()
        if (name.isEmpty() || CategoryResolver.isFallback(category)) return false
        val key = MerchantNames.key(name) ?: return false
        if (recordUid != null && !MerchantKnowledge.canLearn(db, recordUid, key, direction)) return false
        if (recordUid == null && MerchantKnowledge.forgotten(db, key, direction)) return false
        val existing = get(db, key, direction)
        if (existing?.source == SOURCE_USER || MerchantChoiceStore.preference(db, key, direction) != null) return false
        upsert(
            db,
            MerchantProfile(
                merchantKey = key,
                direction = direction,
                merchantName = existing?.merchantName?.ifBlank { name } ?: name,
                category = category,
                tags = existing?.tags.orEmpty(),
                note = existing?.note.orEmpty(),
                source = SOURCE_AUTO,
                updatedAt = now,
            ),
        )
        return true
    }

    /**
     * 从已入账账单聚合缺失的 auto 分类，保留已有标签和备注。
     * 每个商户按出现次数最高的分类取一条，兜底分类跳过。
     */
    fun backfillFromRecords(db: SQLiteDatabase): Int {
        var added = 0
        db.beginTransaction()
        try {
            val counts = mutableMapOf<Pair<String, Direction>, MutableMap<String, Int>>()
            val names = mutableMapOf<Pair<String, Direction>, String>()
            evidence(db) { key, direction, name, category ->
                val id = key to direction
                names.putIfAbsent(id, name)
                val tally = counts.getOrPut(id) { mutableMapOf() }
                tally[category] = (tally[category] ?: 0) + 1
            }
            counts.forEach { (id, tally) ->
                val (key, direction) = id
                val category = tally.maxBy { it.value }.key
                val existing = get(db, key, direction)
                if (existing?.category.isNullOrEmpty() && learn(db, names.getValue(id), direction, category, now = 0)) added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    /** 恢复备份时写入：本地已有的商户保持原样，只补缺失的，避免旧备份覆盖新习惯。 */
    fun mergeMissing(db: SQLiteDatabase, profiles: List<MerchantProfile>): Int {
        var added = 0
        db.beginTransaction()
        try {
            profiles.forEach { profile ->
                if (get(db, profile.merchantKey, profile.direction) != null ||
                    MerchantKnowledge.hasDecision(db, profile.merchantKey, profile.direction)) return@forEach
                upsert(db, profile)
                profile.scenes.forEach { MerchantScenes.insert(db, profile.merchantKey, profile.direction, it) }
                if (profile.scenes.isNotEmpty()) MerchantChoiceStore.nextSequence(db)
                added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    /** 最近更新的档案，供识别时注入提示词；用户确认过的档案优先于自动学习，当前商户由调用方另外查找。 */
    fun recent(
        db: SQLiteDatabase,
        direction: Direction,
        limit: Int = RECENT_LIMIT,
        trustedOnly: Boolean = false,
    ): List<MerchantProfile> =
        db.rawQuery(
            "SELECT merchant_key, merchant_name, category, tags, note, source, updated_at FROM $TABLE " +
                "WHERE direction = ? ORDER BY (source = '$SOURCE_USER') DESC, updated_at DESC LIMIT ?",
            arrayOf(direction.name, if (trustedOnly) "-1" else limit.toString()),
        ).use { cursor ->
            buildList {
                // 识别先跳过历史占位档案，再取足有效条数；备份和档案管理仍能读到原记录。
                while ((!trustedOnly || size < limit) && cursor.moveToNext()) {
                    if (trustedOnly && (!isTrustedMerchant(cursor.getString(1)) || cursor.getString(2).isBlank())) continue
                    add(
                        MerchantProfile(
                            merchantKey = cursor.getString(0),
                            direction = direction,
                            merchantName = cursor.getString(1),
                            category = cursor.getString(2),
                            tags = runCatching { BillTags.fromStorage(cursor.getString(3)) }.getOrDefault(emptyList()),
                            note = cursor.getString(4),
                            source = cursor.getString(5),
                            updatedAt = cursor.getLong(6),
                        )
                    )
                }
            }
        }

    fun delete(db: SQLiteDatabase, merchantKey: String, direction: Direction): Boolean {
        val args = arrayOf(merchantKey, direction.name)
        db.delete("merchant_scene", "merchant_key=? AND direction=?", args)
        return db.delete(TABLE, "merchant_key=? AND direction=?", args) > 0
    }

    /** 最近若干笔已入账账单的商户分类频次，供 CategoryResolver 判断是否形成稳定习惯。 */
    fun history(
        db: SQLiteDatabase,
        merchant: String,
        direction: Direction,
        limit: Int = 20,
    ): Map<String, Int> {
        val key = MerchantNames.key(merchant) ?: return emptyMap()
        return buildMap {
            evidence(db, key, direction, limit) { _, _, _, category -> put(category, (get(category) ?: 0) + 1) }
        }
    }

    /** 先按来源和遗忘界限过滤，再截取最近的合格样本。重建与推断使用同一条读取路径。 */
    private fun evidence(db: SQLiteDatabase, key: String? = null, direction: Direction? = null, limit: Int = Int.MAX_VALUE,
                         visit: (String, Direction, String, String) -> Unit) {
        val filter = if (key == null) "" else "AND o.merchantKey=? AND r.direction=?"
        db.rawQuery("""SELECT o.writeKind,o.eligible,o.seq,COALESCE(c.forgotThrough,0),o.merchantKey,r.direction,r.merchant,r.category
            FROM record_origin o JOIN records r ON r.uid=o.recordUid
            LEFT JOIN merchant_choice c ON c.[key]=o.merchantKey AND c.direction=r.direction
            WHERE r.state='POSTED' AND r.category<>'' AND o.merchantKey IS NOT NULL AND COALESCE(c.mode,'')<>'FORGET'
              AND $HAS_MERCHANT
              AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)
              $filter ORDER BY r.occurred_at DESC,r.id DESC""",
            key?.let { arrayOf(it, requireNotNull(direction).name) }).use { c ->
            var accepted = 0
            while (accepted < limit && c.moveToNext()) {
                if (!c.eligibleEvidence()) continue
                val side = Direction.entries.firstOrNull { it.name == c.getString(5) } ?: continue
                visit(c.getString(4), side, c.getString(6), c.getString(7))
                accepted++
            }
        }
    }
}
