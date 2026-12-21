package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject

internal class MigrationRelated(private val files: MigrationFiles) : MigrationStoreAdapter {
    override fun recordValues(row: LedgerRecord) = MigrationRecordCodec.values(row)
    override fun screenshotHash(recordId: Long, sequence: Int) = files.screenshotHash(recordId, sequence)

    override fun writeRelated(db: SQLiteDatabase, plan: ImportPlan) {
        check(db.inTransaction())
        val changes = plan.entities.filter { it.action == "INSERT" || it.action == "UPDATE" }
        if (changes.any { it.kind == "record" && it.action == "INSERT" }) createMerchantEvidence(db)
        // 多来源追加到同一目标时，合并尾部只写一次，其余同目标历史实体不再重复落库。
        val writtenHistories = mutableSetOf<String>()
        // 同一商户的遗忘界限必须先于后续明确选择写入，本机重新分配序列号。
        for (entity in changes.sortedBy { it.kind != "forgottenThrough" }) {
            val uid = requireNotNull(entity.targetUid)
            val raw = plan.expected.getValue(MigrationKey(entity.kind, uid))
            when (entity.kind) {
                "account", "transfer", "channelDefaultAccounts", "config" -> continue
                "record" -> {
                    val inserted = entity.action == "INSERT"
                    val id = identities(db, uid, JSONObject(raw), inserted)
                    if (inserted) db.execSQL("INSERT INTO migration_merchant_evidence VALUES(?,?,?)",
                        arrayOf<Any?>(id, uid, plan.batchId))
                }
                "histories" -> if (writtenHistories.add(uid)) history(db, uid, JSONArray(raw))
                "merchantIcons" -> icon(db, uid, JSONArray("[$raw]").getString(0))
                "expenses", "items", "claims", "links", "attachments", "repayments" -> reimbursement(db, entity.kind, JSONObject(raw))
                else -> directory(db, entity.kind, JSONObject(raw))
            }
        }
        if (changes.any { it.kind.startsWith("category") }) CategoryOperations.bump(db)
        ReimbursementStore.validateStoredRelationships(db)
    }

    private fun recordId(db: SQLiteDatabase, uid: String) = db.migrationQuery(
        "SELECT id FROM records WHERE uid=?", uid) { it.getLong(0) }.single()

    private fun identities(db: SQLiteDatabase, uid: String, row: JSONObject, insert: Boolean): Long {
        val id = recordId(db, uid)
        val identities = row.rows("identities").associate { it.getString("scope") to it.getString("value") }
        check(identities.size == row.rows("identities").size)
        if (insert) for ((scope, value) in identities) {
            db.execSQL("INSERT INTO record_identities(record_id,scope,value) VALUES(?,?,?)", arrayOf<Any?>(id, scope, value))
        }
        check(db.migrationQuery("SELECT scope,value FROM record_identities WHERE record_id=?", id.toString()) {
            it.getString(0) to it.getString(1)
        }.toMap() == identities)
        check(db.migrationQuery("SELECT originalSource FROM record_origin WHERE recordUid=? AND writeKind='MIGRATION' AND eligible=0",
            uid) { it.getString(0) }.single() == row.getString("source"))
        return id
    }

    private fun createMerchantEvidence(db: SQLiteDatabase) {
        // 普通历史中也有 MIGRATION 标记。仅迁移事务实际插入的账单有这份证据。
        db.execSQL("""CREATE TABLE IF NOT EXISTS migration_merchant_evidence(
            record_id INTEGER PRIMARY KEY, record_uid TEXT NOT NULL, batch TEXT NOT NULL)""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS remove_migration_merchant_evidence AFTER DELETE ON records BEGIN
            DELETE FROM migration_merchant_evidence WHERE record_id=OLD.id; END""")
    }

    private fun history(db: SQLiteDatabase, uid: String, events: JSONArray) {
        val id = recordId(db, uid)
        val first = db.migrationQuery("SELECT COALESCE(MAX(sequence),0) FROM capture_history WHERE record_id=?", id.toString()) {
            it.getInt(0)
        }.single()
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            val sequence = first + index + 1
            check(event.getInt("sequence") == sequence) { "追加历史序号不连续" }
            val at = event.integer("at")
            db.execSQL("""INSERT INTO capture_history(record_id,sequence,at,kind,amount,refunded,raw_text,
                refund_mode,refund_id,refund_amount) VALUES(?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(id, sequence, at,
                event.getString("kind"), if (event.isNull("amountCents")) null else event.integer("amountCents"), event.integer("refundedCents"), event.getString("rawText"),
                event.textOrNull("refundMode"), event.textOrNull("refundId"),
                if (event.isNull("refundAmountCents")) null else event.integer("refundAmountCents")))
            event.textOrNull("asset")?.let { hash ->
                if (files.screenshotHash(id, sequence) != hash) files.addScreenshot(id, sequence, hash, at)
                if (sequence == 1) {
                    val existing = db.migrationQuery("SELECT 1 FROM capture_images WHERE record_id=?", id.toString()) {
                        it.getInt(0)
                    }.isNotEmpty()
                    if (!existing) db.insertOrThrow("capture_images", null,
                        android.content.ContentValues().apply { put("record_id", id) })
                }
            }
        }
    }

    private fun icon(db: SQLiteDatabase, uid: String, hash: String) {
        val key = requireNotNull(db.migrationQuery("SELECT merchant FROM records WHERE uid=?", uid) {
            MerchantNames.key(it.getString(0))
        }.single())
        val existing = db.migrationQuery("SELECT image FROM merchant_icon_assets WHERE merchant_key=?", key) { it.getBlob(0) }.singleOrNull()
        if (existing == null) db.execSQL("INSERT INTO merchant_icon_assets(merchant_key,image) VALUES(?,?)",
            arrayOf<Any?>(key, files.image(hash)))
        else check(existing.migrationHash() == hash)
        db.execSQL("INSERT INTO merchant_icons(record_id,merchant_key) VALUES(?,?)", arrayOf<Any?>(recordId(db, uid), key))
    }

    private fun reimbursement(db: SQLiteDatabase, kind: String, row: JSONObject) {
        fun insert(columns: String, vararg values: Any?) {
            db.execSQL("INSERT INTO reimbursement_$kind($columns) VALUES(${values.joinToString { "?" }})", values)
        }
        when (kind) {
            "expenses" -> insert("record_uid,payload", row.remove("recordUid"), row.toString())
            "claims" -> insert("uid,payload", row.getString("uid"), row.toString())
            "items" -> insert("record_uid,claim_uid", row.getString("recordUid"), row.getString("claimUid"))
            "attachments" -> insert("uid,sha256,payload", row.getString("uid"), row.getString("sha256"), row.toString())
            "links" -> insert("attachment_uid,record_uid", row.getString("attachmentUid"), row.getString("recordUid"))
            "repayments" -> insert("uid,claim_uid,source_uid,amount,received_at,note", row.getString("uid"),
                row.getString("claimUid"), row.textOrNull("sourceRecordUid"), row.integer("amountCents"),
                row.integer("receivedAt"), row.getString("note"))
        }
    }

    private fun directory(db: SQLiteDatabase, kind: String, row: JSONObject) {
        val direction = Direction.valueOf(row.getString("direction").uppercase())
        val path = row.optString("path", "")
        when (kind) {
            "category" -> db.execSQL("INSERT INTO custom_categories(name,direction,parent) VALUES(?,?,?)",
                arrayOf<Any?>(row.getString("name"), direction.name, row.textOrNull("parent")))
            "categoryOrder" -> {
                val parent = row.textOrNull("parent")
                val array = row.getJSONArray("names")
                val names = List(array.length()) { array.getString(it) }
                if (parent == null) CategoryState.saveOrder(db, direction, names)
                else CategoryState.saveChildOrder(db, direction, parent, names)
            }
            "categoryArchive" -> CategoryState.set(db, direction, path, row.getBoolean("selfArchived"))
            "categoryNames" -> CategoryNames.set(db, CategoryRename(direction, path, row.getString("name")))
            "categoryIcons" -> CategoryIcons.set(db, direction, path, row.getString("icon"))
            "merchantProfiles" -> {
                val key = row.getString("key")
                MerchantProfiles.upsert(db, MerchantProfile(key, direction, row.getString("name"), row.getString("category"),
                    BillTags.decode(row.getJSONArray("tags").toString()), row.getString("note"), row.getString("source"),
                    row.integer("updatedAt")))
                val scenes = MerchantScenes.decode(row)
                scenes.forEach { MerchantScenes.insert(db, key, direction, it) }
                if (scenes.isNotEmpty()) MerchantChoiceStore.nextSequence(db)
            }
            "confirmedAliases" -> MerchantAliases.link(db, row.getString("alias"), row.getString("brand"), direction)
            "forgottenThrough", "merchantChoices" -> {
                val mode = if (kind == "forgottenThrough") "FORGET" else row.getString("mode")
                MerchantChoiceStore.writeMode(db, row.getString("key"), direction, row.getString("name"), mode,
                    path, MerchantChoiceStore.nextSequence(db))
            }
            else -> error("未支持的迁移项")
        }
    }
}
