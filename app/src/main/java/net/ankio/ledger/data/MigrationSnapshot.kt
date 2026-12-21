package net.ankio.ledger.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.capture.ResultPopupConfig
import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun <T> SQLiteDatabase.migrationQuery(sql: String, vararg args: String, read: (Cursor) -> T): List<T> =
    rawQuery(sql, args).use { cursor -> buildList { while (cursor.moveToNext()) add(read(cursor)) } }

internal fun migrationOwner(name: String, id: Long, sequence: Int): String =
    if (sequence == 1) "ledger:$name:$id" else "ledger:$name:$id:history:$sequence"

internal fun migrationHistories(
    name: String,
    active: Map<Long, LedgerRecord>,
    refs: Map<String, String>,
    rows: List<JSONObject>,
    addImage: (String) -> Unit
): JSONObject {
    val histories = JSONObject()
    val images = mutableSetOf<String>()
    fun append(record: LedgerRecord, row: JSONObject, sha: String?) {
        if (sha != null) {
            if (images.add(sha)) addImage(sha)
            row.put("asset", sha)
        }
        val events = histories.optJSONArray(record.uid) ?: JSONArray().also { histories.put(record.uid, it) }
        events.put(row)
    }
    for (row in rows) {
        val record = active[row.integer("record_id")] ?: continue
        row.remove("record_id")
        row.put("image", JSONObject.NULL)
        append(record, row, refs[migrationOwner(name, record.id, row.getInt("sequence"))])
    }
    // 与 LedgerArchive.write 一致，旧账只有主图时在快照内补首条累计历史。
    for (record in active.values) {
        if (histories.has(record.uid)) continue
        val sha = refs[migrationOwner(name, record.id, 1)] ?: continue
        val refund = record.bill.refund
        val kind = when {
            refund == null -> "payment"
            record.bill.amountCents == 0L -> "full_refund"
            else -> "partial_refund"
        }
        val entry = RecordCaptureHistory(1, record.capture.receivedAt, kind, record.bill.amountCents,
            refund?.refundedCents ?: 0L, record.capture.text, true, "cumulative")
        append(record, LedgerBackup.historyJson(entry), sha)
    }
    return histories
}

// 只读入口绕开 SQLiteOpenHelper 的升级、清理与历史回填。缺库、版本不匹配或跨库变化时拒绝生成目标。
internal fun readMigrationTarget(context: Context): TargetSnapshot? = runCatching {
    val name = "ledger.db"
    SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        check(db.version in 27..LedgerStore.DATABASE_VERSION)
        if (db.version >= 28 || db.migrationQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='migration_pending'") { it.getString(0) }.isNotEmpty()) {
            check(db.migrationQuery("SELECT singleton FROM migration_pending") { it.getInt(0) }.isEmpty())
        }
        MigrationSnapshot(context, name, db).read()
    }
}.getOrNull()

internal class MigrationSnapshot(val context: Context, val name: String, val db: SQLiteDatabase) {
    val originals = File(context.filesDir, "reimbursement-originals/${UUID.nameUUIDFromBytes(name.toByteArray())}")
    val budget = context.getSharedPreferences("monthly_budget", Context.MODE_PRIVATE)
    val popup = context.getSharedPreferences("result_popup", Context.MODE_PRIVATE)
    private val screenDir = File(context.filesDir, "screenshots")
    private val media = linkedMapOf<String, File>()
    private val icons = linkedMapOf<String, String>()
    private val lengths = sortedMapOf<String, Long>()

    fun owners(): Map<String, String> {
        val file = context.getDatabasePath("screenshots.db")
        if (!file.exists()) return emptyMap()
        val prefix = "ledger:$name:"
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { screenshots ->
            screenshots.migrationQuery("SELECT owner,hash FROM refs WHERE substr(owner,1,?)=? ORDER BY owner",
                prefix.length.toString(), prefix) { it.getString(0) to it.getString(1) }.toMap()
        }
    }

    fun preferences() = JSONObject()
        .put("monthlyBudgetCents", if (budget.contains("expense_limit_cents")) budget.getLong("expense_limit_cents", 0) else JSONObject.NULL)
        .put("resultPopup", popup.getString("snapshot", null) ?: JSONObject.NULL)

    private fun addFile(path: String, file: File, sha: String, max: Long) {
        require(sha.matches(Regex("[a-f0-9]{64}")) && file.isFile && file.length() in 1..max)
        if (media.put(path, file) != null) return
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        check(digest.digest().migrationHex() == sha)
        lengths[path] = file.length()
    }

    private fun dataVersion() = db.migrationQuery("PRAGMA data_version") { it.getLong(0) }.single()

    fun read(): TargetSnapshot {
        media.clear()
        icons.clear()
        lengths.clear()
        val version = dataVersion()
        val prefs = preferences()
        val refs = owners()
        val records = db.migrationQuery("SELECT * FROM records ORDER BY uid", read = MigrationRecordCodec::read)
        val deleted = db.migrationQuery("SELECT record_id FROM record_deletions") { it.getLong(0) }.toSet()
        val active = records.filter { it.id !in deleted }
        val data = JSONObject().put("records", MigrationRecordCodec.encode(active))
            .put("deletedRecords", MigrationRecordCodec.encode(records.filter { it.id in deleted }))
            .put("accounts", JSONArray(db.migrationQuery("""SELECT uid,name,description,amount,balance_adjustment,kind,type,included_in_assets
                FROM accounts ORDER BY uid""") { c ->
                JSONObject().put("uid", c.getString(0)).put("name", c.getString(1)).put("description", c.getString(2))
                    .put("amountCents", Math.addExact(c.getLong(3), c.getLong(4))).put("kind", c.getString(5))
                    .put("type", c.getString(6)).put("includedInAssets", c.getInt(7) == 1)
            })).put("defaultAccountUid", AccountPostings.defaultUid(db) ?: JSONObject.NULL)
            .put("channelDefaultAccounts", JSONObject(AccountPostings.channelDefaults(db)))
            .put("transfers", JSONArray(rows("""SELECT uid,from_uid AS fromUid,to_uid AS toUid,amount AS amountCents,
                occurred_at AS occurredAt,note,from_effect AS fromEffect,to_effect AS toEffect FROM account_transfers ORDER BY uid""")))
        if (!prefs.isNull("monthlyBudgetCents")) data.put("monthlyBudgetCents", prefs.integer("monthlyBudgetCents"))
        prefs.textOrNull("resultPopup")?.let { raw ->
            val value = JSONObject(raw)
            check(canonicalJson(JSONObject(ResultPopupConfig.decode(raw).encode())) == canonicalJson(value))
            data.put("resultPopup", value)
        }
        categories(data)
        merchants(data)
        val reimbursement = reimbursement()
        for (attachment in reimbursement.rows("attachments")) {
            val sha = attachment.getString("sha256")
            addFile("originals/$sha.bin", File(originals, sha), sha, 512L * 1024 * 1024)
            check(lengths["originals/$sha.bin"] == attachment.integer("size"))
        }
        data.put("reimbursement", reimbursement)
        histories(data, active.associateBy { it.id }, refs)
        registrations(data)
        data.put("attachmentManifest", JSONArray(lengths.map { (path, length) ->
            JSONObject().put("path", path).put("length", length).put("sha256", path.substringAfter('/').removeSuffix(".bin"))
        }))
        val revision = db.migrationQuery("SELECT rev FROM category_generation WHERE id=1") { it.getLong(0) }.singleOrNull() ?: 0
        check(refs == owners() && canonicalJson(prefs) == canonicalJson(preferences()) && dataVersion() == version)
        return TargetSnapshot(revision, data)
    }

    // 旧库可能没有这张表，缺表按无登记处理。
    private fun registrations(data: JSONObject) {
        val exists = db.migrationQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='migration_entities'") {
            it.getString(0)
        }.isNotEmpty()
        if (!exists) return
        val rows = db.migrationQuery("""SELECT source_uid,target_uid FROM migration_entities
            WHERE kind=? ORDER BY source_uid""", APPEND_REGISTRATION_KIND) { c ->
            JSONObject().put("sourceUid", c.getString(0)).put("targetUid", c.getString(1))
        }
        if (rows.isEmpty()) return
        val all = JSONObject()
        for (row in rows) all.put(row.getString("sourceUid"), row)
        data.put("appendRegistrations", all)
    }

    private fun categories(data: JSONObject) {
        val custom = JSONObject()
        val order = JSONArray()
        val archive = JSONArray()
        for (direction in Direction.entries) {
            val side = direction.name
            custom.put(side.lowercase(), JSONArray(db.migrationQuery(
                "SELECT name,parent FROM custom_categories WHERE direction=? ORDER BY parent,name", side
            ) { JSONObject().put("name", it.getString(0)).put("parent", it.getString(1) ?: JSONObject.NULL) }))
            fun addOrder(parent: String?, names: List<String>) {
                if (names.isNotEmpty()) order.put(JSONObject().put("direction", side)
                    .put("parent", parent ?: JSONObject.NULL).put("names", JSONArray(names)))
            }
            addOrder(null, CategoryState.order(db, direction))
            db.migrationQuery("SELECT DISTINCT parent FROM category_child_order WHERE direction=? ORDER BY parent", side) {
                it.getString(0)
            }.forEach { addOrder(it, CategoryState.childOrder(db, direction, it)) }
            CategoryState.disabled(db, direction).sorted().forEach { path ->
                archive.put(JSONObject().put("direction", side).put("path", path).put("selfArchived", true))
            }
        }
        data.put("customCategories", custom).put("categoryOrder", order).put("categoryArchive", archive)
            .put("categoryNames", JSONArray(CategoryNames.read(db).map {
                JSONObject().put("direction", it.direction.name).put("path", it.path).put("name", it.name)
            }.sortedBy { canonicalJson(it) }))
            .put("categoryIcons", JSONArray(CategoryIcons.read(db).map {
                JSONObject().put("direction", it.direction.name).put("path", it.path).put("icon", it.icon)
            }.sortedBy { canonicalJson(it) }))
    }

    private fun merchants(data: JSONObject) {
        val profiles = rows("""SELECT merchant_key AS [key],direction,merchant_name AS name,category,tags,note,source,
            updated_at AS updatedAt FROM merchant_profiles ORDER BY direction,merchant_key""")
        val scenes = if (db.version >= 29) MerchantScenes.read(db) else emptyMap()
        for (profile in profiles) {
            profile.put("tags", JSONArray(BillTags.encode(BillTags.fromStorage(profile.getString("tags")))))
            val identity = profile.getString("key") to Direction.valueOf(profile.getString("direction"))
            scenes[identity]?.let { profile.put("scenes", MerchantScenes.json(it)) }
        }
        val choices = JSONArray()
        val forgotten = JSONArray()
        for (row in rows("SELECT [key],direction,merchantName AS name,path,mode,source,seq,forgotThrough FROM merchant_choice ORDER BY direction,[key]")) {
            check(row.getString("source") == "USER")
            fun identity() = JSONObject().put("key", row.getString("key")).put("direction", row.getString("direction"))
                .put("name", row.getString("name"))
            if (row.integer("forgotThrough") > 0) forgotten.put(identity().put("at", row.integer("forgotThrough")))
            val mode = row.getString("mode")
            check(mode in setOf("SET", "AUTO", "FORGET"))
            if (mode != "FORGET") choices.put(identity().put("mode", mode).put("source", "user")
                .put("path", row.getString("path")).put("at", row.integer("seq")))
        }
        data.put("merchantProfiles", JSONArray(profiles)).put("merchantChoices", choices).put("forgottenThrough", forgotten)
            .put("confirmedAliases", JSONArray(rows("SELECT aliasKey AS alias,brandKey AS brand,direction FROM merchant_alias ORDER BY direction,aliasKey")
                .map { it.put("confirmed", true) }))
    }

    private fun histories(data: JSONObject, active: Map<Long, LedgerRecord>, refs: Map<String, String>) {
        val events = rows("""SELECT record_id,sequence,at,kind,amount AS amountCents,refunded AS refundedCents,
            raw_text AS rawText,refund_mode AS refundMode,refund_id AS refundId,refund_amount AS refundAmountCents
            FROM capture_history ORDER BY record_id,sequence""")
        val histories = migrationHistories(name, active, refs, events) { sha ->
            addFile("images/$sha.bin", File(screenDir, "$sha.jpg"), sha, LedgerArchive.MAX_IMAGE_BYTES.toLong())
        }
        val links = JSONObject()
        db.rawQuery("""SELECT l.record_id,l.merchant_key,a.image FROM merchant_icons l
            LEFT JOIN merchant_icon_assets a ON l.merchant_key=a.merchant_key ORDER BY l.record_id""", null).use { c ->
            while (c.moveToNext()) {
                val uid = active[c.getLong(0)]?.uid ?: continue
                val bytes = c.getBlob(2)
                val sha = bytes.migrationHash()
                val path = "images/$sha.bin"
                icons[path] = c.getString(1)
                lengths[path] = bytes.size.toLong()
                links.put(uid, sha)
            }
        }
        data.put("histories", histories).put("merchantIcons", links)
    }

    // 调用方提供新建的私有暂存文件。校验通过后才写出，导出失败由上层回收暂存文件。
    fun exportV10(stage: File, output: OutputStream) {
        check(stage.createNewFile())
        val snapshot = read()
        val ledger = snapshot.copyData()
        ledger.remove("deletedRecords")
        // 内部追加登记不进入导出备份，也不接受来源携带的登记。
        ledger.remove("appendRegistrations")
        val root = JSONObject().put("format", "simple-ledger-archive").put("version", 1)
            .put("merchantIcons", ledger.remove("merchantIcons")).put("ledger", ledger)
        ledger.put("format", "simple-ledger").put("version", 10).put("currency", "CNY")
            .put("sections", JSONArray(ArchiveManifest.sections.sorted()))
            .put("channels", JSONObject().put("ocr", false).put("sms", false).put("page", false).put("notification", false))
        if (!ledger.has("monthlyBudgetCents")) ledger.put("monthlyBudgetCents", 0L)
        if (!ledger.has("resultPopup")) ledger.put("resultPopup", JSONObject(ResultPopupConfig.defaults().encode()))
        ZipOutputStream(stage.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray())
            zip.closeEntry()
            for (path in lengths.keys) {
                zip.putNextEntry(ZipEntry(path))
                val file = media[path]
                if (file != null) file.inputStream().use { it.copyTo(zip) }
                else zip.write(db.migrationQuery("SELECT image FROM merchant_icon_assets WHERE merchant_key=?", icons.getValue(path)) { it.getBlob(0) }.single())
                zip.closeEntry()
            }
        }
        val preview = ArchiveManifest.inspectZip(stage, Long.MAX_VALUE, ArchiveManifest::checkImage)
        check(preview.issues.isEmpty() && read().hash == snapshot.hash)
        stage.inputStream().use { it.copyTo(output) }
    }

    private fun rows(sql: String, args: Array<String>? = null): List<JSONObject> = db.rawQuery(sql, args).use { c ->
        buildList { while (c.moveToNext()) add(JSONObject().apply {
            for (i in 0 until c.columnCount) put(c.getColumnName(i), if (c.isNull(i)) JSONObject.NULL else when(c.getType(i)) {
                android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                else -> c.getString(i)
            })
        }) }
    }
    private fun allAttachmentMetadata(): List<JSONObject> = rows("SELECT payload FROM reimbursement_attachments ORDER BY uid").map { JSONObject(it.getString("payload")) }

    private fun reimbursement(): JSONObject =
        JSONObject().put("version",1)
            .put("expenses",JSONArray(rows("SELECT record_uid,payload FROM reimbursement_expenses ORDER BY record_uid").map { JSONObject(it.getString("payload")).put("recordUid",it.getString("record_uid")) }))
            .put("claims",JSONArray(rows("SELECT payload FROM reimbursement_claims ORDER BY uid").map { JSONObject(it.getString("payload")) }))
            .put("items",JSONArray(rows("SELECT record_uid,claim_uid FROM reimbursement_items ORDER BY record_uid").map { JSONObject().put("recordUid",it.getString("record_uid")).put("claimUid",it.getString("claim_uid")) }))
            .put("attachments",JSONArray(allAttachmentMetadata()))
            .put("links",JSONArray(rows("SELECT attachment_uid,record_uid FROM reimbursement_links ORDER BY attachment_uid,record_uid").map { JSONObject().put("attachmentUid",it.getString("attachment_uid")).put("recordUid",it.getString("record_uid")) }))
            .put("repayments",JSONArray(rows("SELECT * FROM reimbursement_repayments ORDER BY uid").map { JSONObject().put("uid",it.getString("uid")).put("claimUid",it.getString("claim_uid"))
                .put("sourceRecordUid",it.opt("source_uid")).put("amountCents",it.getLong("amount")).put("receivedAt",it.getLong("received_at")).put("note",it.getString("note")) }))
    }
