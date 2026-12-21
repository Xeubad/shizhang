package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.RecordState
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

internal data class MigratedMerchantBill(val id: Long, val name: String, val direction: Direction, val path: String)
internal data class MigratedMerchantCategory(val path: String, val count: Int, val available: Boolean)
internal data class MigratedMerchantCandidate(val key: String, val name: String, val direction: Direction,
                                              val count: Int, val categories: List<MigratedMerchantCategory>)

private val migrationChannelNames = listOf("支付宝扣款", "支付宝", "微信支付", "微信", "云闪付", "银行卡", "信用卡",
    "美团支付", "京东支付", "拼多多支付", "花呗", "余额宝")
private const val MIGRATED_MERCHANT_BILLS_SQL = """SELECT r.id,r.merchant,r.direction,r.category
    FROM migration_merchant_evidence e
    JOIN migration_receipts m ON m.batch=e.batch
    JOIN records r ON r.id=e.record_id AND r.uid=e.record_uid
    JOIN record_origin o ON o.recordUid=r.uid AND o.writeKind='MIGRATION' AND o.eligible=0
    WHERE r.state='POSTED' AND r.direction IN ('EXPENSE','INCOME')
    AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"""
// 匹配整个文本。明确的渠道尾缀可以串联，普通店名和具有同名开头的分店仍可候选。
private val migrationChannelSuffix = Regex(
    "(?:[\\p{Nd}\\s\\p{Z}()\\[\\]【】{}:：._/·-]|(?:尾号|卡号|末四位|末4位|付款成功|支付成功|扣款成功|" +
        "交易成功|消费成功|付款|支付|扣款|收款|支出|收入|转账|消费|余额|账单|渠道|(?:v|版本)[0-9]+))*",
    RegexOption.IGNORE_CASE)

private fun migratedMerchantKey(name: String): String? {
    if (name.isBlank() || name != name.trim()) return null
    val compact = Normalizer.normalize(name, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
    if (migrationChannelNames.any { compact.startsWith(it) && migrationChannelSuffix.matches(compact.substring(it.length)) }) {
        return null
    }
    return MerchantNames.key(name)
}

internal fun migrationMerchantCandidates(rows: List<MigratedMerchantBill>, decisions: Set<Pair<String, Direction>>,
                                         usable: Map<Direction, Set<String>>): List<MigratedMerchantCandidate> = rows.asSequence()
    .filter { it.path.isNotBlank() }.distinctBy { it.id }
    .mapNotNull { row -> migratedMerchantKey(row.name)?.let { (it to row.direction) to row } }
    .filter { (scope, _) -> scope !in decisions }
    .groupBy({ it.first }, { it.second }).mapNotNull { (scope, bills) ->
        if (bills.size < 2) return@mapNotNull null
        val (key, direction) = scope
        val paths = usable[direction].orEmpty()
        val categories = bills.groupingBy { it.path }.eachCount().map { (path, count) ->
            MigratedMerchantCategory(path, count, path in paths)
        }.sortedWith(compareByDescending<MigratedMerchantCategory> { it.count }.thenBy { it.path })
        MigratedMerchantCandidate(key, bills.maxBy { it.id }.name, direction, bills.size, categories)
    }.sortedWith(compareBy({ it.name }, { it.direction }, { it.key }))

internal class MerchantKnowledge(private val store: LedgerStore) {
    companion object {
        fun create(db: SQLiteDatabase) {
            if (db.addColumnIfMissing("merchant_choice", "merchantName", "TEXT NOT NULL DEFAULT ''")) {
                db.execSQL("""UPDATE merchant_choice SET merchantName=COALESCE((SELECT merchant_name FROM merchant_profiles
                    WHERE merchant_key=merchant_choice.[key] AND direction=merchant_choice.direction),'')""")
            }
            db.execSQL("""CREATE TABLE IF NOT EXISTS record_origin(recordUid TEXT PRIMARY KEY NOT NULL, originalSource TEXT NOT NULL,
                writeKind TEXT NOT NULL, eligible INTEGER NOT NULL, seq INTEGER NOT NULL, merchantKey TEXT)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS origin_merchant ON record_origin(merchantKey)")
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS remove_origin AFTER DELETE ON records BEGIN
                DELETE FROM record_origin WHERE recordUid=OLD.uid; END""")
            db.execSQL("CREATE TABLE IF NOT EXISTS merchant_receipt(opId TEXT PRIMARY KEY NOT NULL, payloadHash TEXT NOT NULL, result TEXT NOT NULL)")
            // 旧库无法追溯批量导入和本地写入的先后，保留关联查询，不作为新证据。
            db.rawQuery("""SELECT uid,source,merchant FROM records WHERE NOT EXISTS
                (SELECT 1 FROM record_origin WHERE recordUid=records.uid)""", null).use { c ->
                while (c.moveToNext()) db.execSQL("INSERT INTO record_origin VALUES(?,?,'LEGACY',0,0,?)",
                    arrayOf(c.getString(0), c.getString(1), MerchantNames.key(c.getString(2))))
            }
        }

        fun insert(db: SQLiteDatabase, row: LedgerRecord, fields: ContentValues, kind: WriteKind = WriteKind.LOCAL,
                   eligible: Boolean = row.state == RecordState.POSTED): Long {
            val id = db.insertOrThrow("records", null, fields)
            val seq = MerchantChoiceStore.nextSequence(db)
            db.execSQL("INSERT INTO record_origin VALUES(?,?,?,?,?,?)", arrayOf(row.uid, row.capture.source.name,
                kind.name, if (kind == WriteKind.LOCAL && eligible) 1 else 0, seq, MerchantNames.key(row.bill.merchant)))
            return id
        }

        fun promoteLocal(db: SQLiteDatabase, uid: String, eligible: Boolean) {
            db.execSQL("UPDATE record_origin SET eligible=? WHERE recordUid=? AND writeKind='LOCAL'",
                arrayOf(if (eligible) 1 else 0, uid))
        }

        fun rekey(db: SQLiteDatabase, uid: String, merchant: String) {
            db.execSQL("UPDATE record_origin SET merchantKey=? WHERE recordUid=?", arrayOf(MerchantNames.key(merchant), uid))
        }

        /** 独立迁账在更新分类的同一事务调用，原始来源保留。 */
        fun markMigrated(db: SQLiteDatabase, uid: String) {
            db.execSQL("UPDATE record_origin SET writeKind='MIGRATION',eligible=0,seq=? WHERE recordUid=?",
                arrayOf(MerchantChoiceStore.nextSequence(db), uid))
        }

        fun hasDecision(db: SQLiteDatabase, key: String, direction: Direction): Boolean =
            db.rawQuery("SELECT 1 FROM merchant_choice WHERE [key]=? AND direction=?", arrayOf(key, direction.name))
                .use { it.moveToFirst() }

        fun forgotten(db: SQLiteDatabase, key: String, direction: Direction): Boolean =
            db.rawQuery("SELECT 1 FROM merchant_choice WHERE [key]=? AND direction=? AND mode='FORGET'",
                arrayOf(key, direction.name)).use { it.moveToFirst() }

        fun canLearn(db: SQLiteDatabase, uid: String, key: String, direction: Direction): Boolean =
            db.rawQuery("""SELECT o.writeKind,o.eligible,o.seq,COALESCE(c.forgotThrough,0) FROM record_origin o
                LEFT JOIN merchant_choice c ON c.[key]=o.merchantKey AND c.direction=?
                WHERE o.recordUid=? AND o.merchantKey=? AND COALESCE(c.mode,'')<>'FORGET'""",
                arrayOf(direction.name, uid, key)).use { c -> c.moveToFirst() && c.eligibleEvidence() }
    }

    private fun generation(db: SQLiteDatabase): Long =
        db.rawQuery("SELECT seq FROM choice_generation WHERE id=1", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    private fun revision(db: SQLiteDatabase): String {
        return payloadHash(generation(db), *Direction.entries.map { payloadHash(*store.categoryNames(it).toTypedArray()) }.toTypedArray())
    }

    internal fun migratedSnapshot(db: SQLiteDatabase): JSONObject = JSONObject().put("ok", true).apply {
        val rows = migratedRows(db)
        put("rev", migratedRevision(db, rows)).put("rows", rows)
    }

    private fun migratedRevision(db: SQLiteDatabase, rows: JSONArray): String =
        payloadHash(generation(db), canonicalJson(rows))

    private fun migratedRows(db: SQLiteDatabase): JSONArray {
        val tables = db.migrationQuery("""SELECT name FROM sqlite_master WHERE type='table'
            AND name IN ('migration_pending','migration_merchant_evidence')""") { it.getString(0) }
        if ("migration_pending" in tables) {
            check(db.migrationQuery("SELECT singleton FROM migration_pending") { it.getInt(0) }.isEmpty()) { "迁移恢复待复核" }
        }
        if ("migration_merchant_evidence" !in tables) return JSONArray()

        val bills = db.migrationQuery(MIGRATED_MERCHANT_BILLS_SQL) { c ->
            MigratedMerchantBill(c.getLong(0), c.getString(1), Direction.valueOf(c.getString(2)), c.getString(3))
        }
        if (bills.isEmpty()) return JSONArray()
        val decisions = db.migrationQuery("SELECT [key],direction FROM merchant_choice") {
            it.getString(0) to Direction.valueOf(it.getString(1))
        }.toSet()
        val usable = Direction.entries.associateWith { store.categoryNames(db, it).toSet() }
        return JSONArray(migrationMerchantCandidates(bills, decisions, usable).map { candidate ->
            JSONObject().put("key", candidate.key).put("name", candidate.name).put("direction", candidate.direction.name)
                .put("count", candidate.count).put("multiple", candidate.categories.size > 1).put("preserved", false)
                .put("categories", JSONArray(candidate.categories.map { category ->
                    JSONObject().put("path", category.path).put("count", category.count).put("available", category.available)
                }))
        })
    }

    private val listing = """SELECT k.[key],k.direction,COALESCE(NULLIF(p.merchant_name,''),c.merchantName,''),
        COALESCE(NULLIF(c.path,''),p.category,''),COALESCE(c.mode,'AUTO'),
        CASE WHEN c.mode='SET' THEN 'USER' ELSE COALESCE(p.source,'') END,
        CASE WHEN c.mode='SET' THEN c.seq ELSE 0 END,COALESCE(p.updated_at,0),
        a.brandKey,b.merchantName,a.confirmedSeq,CASE WHEN b.mode='SET' THEN b.path ELSE '' END,p.category,p.source
        FROM (SELECT merchant_key AS [key],direction FROM merchant_profiles UNION SELECT [key],direction FROM merchant_choice) k
        LEFT JOIN merchant_profiles p ON p.merchant_key=k.[key] AND p.direction=k.direction
        LEFT JOIN merchant_choice c ON c.[key]=k.[key] AND c.direction=k.direction
        LEFT JOIN merchant_alias a ON a.aliasKey=k.[key] AND a.direction=k.direction
        LEFT JOIN merchant_choice b ON b.[key]=a.brandKey AND b.direction=k.direction"""

    private fun profiles(db: SQLiteDatabase, key: String? = null, direction: Direction? = null): JSONArray {
        val query = if (key == null) "$listing ORDER BY 8 DESC,1,2" else "$listing WHERE k.[key]=? AND k.direction=?"
        val rows = JSONArray()
        val available = mutableMapOf<Direction, Set<String>>()
        val scenes = MerchantScenes.read(db, key, direction)
        db.rawQuery(query, key?.let { arrayOf(it, requireNotNull(direction).name) }).use { c ->
            while (c.moveToNext()) {
                val keyOnly = c.getString(2).isBlank()
                if (!keyOnly && MerchantNames.key(c.getString(2)) != c.getString(0)) continue
                if (keyOnly && (c.isNull(12) && c.getString(4) != "SET" || !merchantKey.matches(c.getString(0)))) continue
                val side = Direction.valueOf(c.getString(1))
                val paths = available.getOrPut(side) { store.categoryNames(side).toSet() }
                val mode = c.getString(4)
                val manual = mode == "SET" && c.getString(3) in paths
                val brand = if (mode == "FORGET" || c.isNull(8)) null else AliasMatch(c.getString(0),
                    c.getString(8), side, c.getLong(10), c.getString(9).orEmpty(), c.getString(11))
                    .preference(c.getString(0), side)?.path?.takeIf { it in paths }
                val (path, source) = when {
                    mode == "FORGET" -> "" to ""
                    manual -> c.getString(3) to "USER"
                    brand != null -> brand to "BRAND"
                    c.getString(12) in paths -> c.getString(12) to c.getString(13)
                    else -> "" to ""
                }
                rows.put(JSONObject().put("key", c.getString(0)).put("direction", side.name).put("name", c.getString(2))
                    .put("keyOnly", keyOnly)
                    .put("scenes", MerchantScenes.json(scenes[c.getString(0) to side].orEmpty()))
                    .put("path", path).put("category", path).put("mode", mode)
                    .put("brandKey", c.getString(8).orEmpty()).put("brandName", c.getString(9).orEmpty())
                    .put("source", source).put("lastChosenSeq", c.getString(6)).put("updatedAt", c.getString(7)))
            }
        }
        return rows
    }

    private val merchantKey = Regex("[0-9a-f]{64}")

    /** v19 只存哈希。旧账单可用于核对名称，但不因此获得分类学习资格。 */
    private fun recoverNames(db: SQLiteDatabase) {
        val names = mutableMapOf<Pair<String, String>, String>()
        db.rawQuery("""SELECT p.merchant_key,p.direction,r.merchant FROM merchant_profiles p
            JOIN record_origin o ON o.merchantKey=p.merchant_key JOIN records r ON r.uid=o.recordUid
            WHERE p.merchant_name='' AND r.direction=p.direction AND ${MerchantProfiles.HAS_MERCHANT}
            AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)
            ORDER BY r.id DESC""", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) to c.getString(1)
                val name = c.getString(2).trim()
                if (id !in names && MerchantNames.key(name) == id.first) names[id] = name
            }
        }
        names.forEach { (id, name) ->
            val args = arrayOf(name, id.first, id.second)
            db.execSQL("UPDATE merchant_profiles SET merchant_name=? WHERE merchant_key=? AND direction=? AND merchant_name=''", args)
            db.execSQL("UPDATE merchant_choice SET merchantName=? WHERE [key]=? AND direction=? AND merchantName=''", args)
        }
        if (names.isNotEmpty()) MerchantChoiceStore.nextSequence(db)
    }

    fun snapshot(): Pair<String, JSONArray> = transaction { db ->
        recoverNames(db)
        revision(db) to profiles(db)
    }

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T = synchronized(store) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            result
        } finally { db.endTransaction() }
    }

    private fun clear(db: SQLiteDatabase, key: String, direction: Direction, name: String, mode: String) {
        require(mode == "FORGET" || !forgotten(db, key, direction)) { "请先手选分类恢复记忆" }
        MerchantChoiceStore.writeMode(db, key, direction, name, mode, "", MerchantChoiceStore.nextSequence(db))
        if (mode == "FORGET") {
            MerchantProfiles.delete(db, key, direction)
        } else {
            // 解除固定只清除手选分类，保留独立维护的标签、备注和商户名称。
            db.execSQL("UPDATE merchant_profiles SET category='',source=? WHERE merchant_key=? AND direction=? AND source=?",
                arrayOf(MerchantProfiles.SOURCE_AUTO, key, direction.name, MerchantProfiles.SOURCE_USER))
        }
    }

    fun forget(key: String, direction: Direction): Boolean = transaction { db ->
        val profile = MerchantProfiles.get(db, key, direction) ?: return@transaction false
        clear(db, key, direction, profile.merchantName, "FORGET")
        true
    }

    fun action(input: JSONObject): JSONObject = if (input.getString("action") == "RESTORE_MIGRATED") {
        store.guardedWrite { applyAction(input) }
    } else applyAction(input)

    private fun applyAction(input: JSONObject): JSONObject = transaction { db ->
        val action = input.getString("action")
        val key = input.getString("key")
        val direction = Direction.valueOf(input.getString("direction"))
        val path = input.optString("path")
        val opId = input.getString("opId")
        require(opId.isNotBlank() && opId.length <= 128)
        val expected = input.getString("expectedRev")
        val brandKey = input.optString("brandKey")
        val confirmed = input.opt("confirmed") == true
        val scene = action == "SCENE_SAVE" || action == "SCENE_DELETE"
        val hash = if (scene) payloadHash(action, key, direction, path, expected, confirmed,
            input.opt("sceneId"), input.opt("keywords"), input.opt("recordId"), input.opt("recordUid"))
        else payloadHash(action, key, direction, path, expected, brandKey, confirmed)
        if (action != "RECORDS") {
            db.rawQuery("SELECT payloadHash,result FROM merchant_receipt WHERE opId=?", arrayOf(opId)).use { c ->
                if (c.moveToFirst()) {
                    require(c.getString(0) == hash) { "操作标识已使用" }
                    return@transaction JSONObject(c.getString(1))
                }
            }
        }
        if (action == "RESTORE_MIGRATED") {
            val rows = migratedRows(db)
            require(expected == migratedRevision(db, rows)) { "迁入商户或分类已更新，请重新读取" }
            require(confirmed) { "请确认恢复商户分类" }
            val candidate = requireNotNull((0 until rows.length()).asSequence().map(rows::getJSONObject).find {
                it.getString("key") == key && it.getString("direction") == direction.name
            }) { "迁入商户候选已失效" }
            require(candidate.rows("categories").any { it.getString("path") == path && it.getBoolean("available") }) {
                "分类不可用，请重新读取"
            }
            MerchantChoiceStore.setPreference(db, key, direction, candidate.getString("name"), path,
                MerchantChoiceStore.nextSequence(db))
            val data = profiles(db, key, direction).getJSONObject(0)
            val result = JSONObject().put("ok", true).put("code", "OK").put("learningSource", action)
                .put("rev", migratedRevision(db, migratedRows(db))).put("data", data)
            db.execSQL("INSERT INTO merchant_receipt VALUES(?,?,?)", arrayOf(opId, hash, result.toString()))
            return@transaction result
        }
        require(expected == revision(db)) { "商户或分类已更新，请重新打开" }
        val previousProfile = profiles(db, key, direction).optJSONObject(0)
        if (scene) {
            require(confirmed) { "请确认场景操作" }
            require(!forgotten(db, key, direction)) { "请先手选分类恢复记忆" }
            if (action == "SCENE_SAVE") {
                require(path in store.categoryNames(direction)) { "分类不可用，请重新选择" }
                val recordName = if (input.has("recordId") || input.has("recordUid")) {
                    val id = requireNotNull(input.opt("recordId")?.toString()?.toLongOrNull()) { "账单标识无效" }
                    val row = requireNotNull(store.get(id)) { "账单已不存在" }
                    require(row.state == RecordState.POSTED && row.uid == input.opt("recordUid") &&
                        row.bill.direction == direction && row.bill.category == path && !row.excludesManualMerchant() &&
                        MerchantNames.key(row.bill.merchant) == key) { "商户或账单已变化，请重新打开" }
                    row.bill.merchant
                } else null
                // 迁移后的手选可能只有 merchant_choice。补齐档案才能随档案备份，不能凭空创建默认分类。
                if (MerchantProfiles.get(db, key, direction) == null) {
                    val name = requireNotNull(recordName ?: previousProfile?.optString("name")) { "商户不可用" }
                    require(MerchantNames.key(name) == key) { "商户名称不可用" }
                    val preference = MerchantChoiceStore.preference(db, key, direction)
                    MerchantProfiles.upsert(db, MerchantProfile(key, direction, name, preference?.path.orEmpty(),
                        source = if (preference == null) MerchantProfiles.SOURCE_AUTO else MerchantProfiles.SOURCE_USER,
                        updatedAt = System.currentTimeMillis()))
                }
            }
        }
        val target = requireNotNull(previousProfile ?: profiles(db, key, direction).optJSONObject(0)) { "商户不可用" }
        val name = target.getString("name")
        val keyOnly = target.getBoolean("keyOnly")
        require(!keyOnly || action == "FORGET" && confirmed) { "旧商户名称缺失，仅支持确认忘记" }
        when (action) {
            "RECORDS" -> records(db, key, direction, input, target)
            "SCENE_SAVE", "SCENE_DELETE" -> MerchantScenes.change(db, key, direction, input, action == "SCENE_DELETE")
            "SET" -> {
                require(path in store.categoryNames(direction)) { "分类不可用，请重新选择" }
                MerchantChoiceStore.setPreference(db, key, direction, name, path, MerchantChoiceStore.nextSequence(db))
            }
            "LINK", "UNLINK" -> {
                require(confirmed) { "请确认品牌和门店" }
                if (action == "LINK") {
                    val brand = profiles(db, brandKey, direction).optJSONObject(0)
                    require(brand?.optString("source") == "USER" && !brand.getBoolean("keyOnly") &&
                        target.getString("mode") != "FORGET") { "请选择已有默认分类的品牌" }
                    MerchantAliases.link(db, key, brandKey, direction)
                } else MerchantAliases.unlink(db, key, brandKey, direction)
            }
            "AUTO", "FORGET" -> clear(db, key, direction, name, action)
            else -> error("不支持的商户操作")
        }
        val data = when {
            action == "RECORDS" -> target
            keyOnly -> target.put("scenes", JSONArray()).put("mode", "FORGET").put("path", "").put("category", "").put("source", "")
            else -> profiles(db, key, direction).getJSONObject(0)
        }
        val result = JSONObject().put("ok", true).put("code", "OK").put("rev", revision(db)).put("data", data)
        if (action != "RECORDS") db.execSQL("INSERT INTO merchant_receipt VALUES(?,?,?)", arrayOf(opId, hash, result.toString()))
        result
    }

    private fun records(db: SQLiteDatabase, key: String, direction: Direction, input: JSONObject, target: JSONObject) {
        val cursor = if (input.isNull("cursor")) Long.MAX_VALUE else input.getString("cursor").toLong()
        require(cursor > 0)
        val rows = JSONArray()
        var next: String? = null
        db.rawQuery("""SELECT r.id,r.merchant,r.category,r.amount,r.occurred_at,o.originalSource,o.writeKind,r.state
            FROM record_origin o JOIN records r ON r.uid=o.recordUid
            WHERE o.merchantKey=? AND r.direction=? AND r.id<? AND ${MerchantProfiles.HAS_MERCHANT}
            AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id) ORDER BY r.id DESC LIMIT 21""",
            arrayOf(key, direction.name, cursor.toString())).use { c ->
            while (c.moveToNext()) {
                if (rows.length() == 20) {
                    next = rows.getJSONObject(19).getString("id")
                    break
                }
                rows.put(JSONObject().put("id", c.getString(0)).put("merchant", c.getString(1)).put("category", c.getString(2))
                    .put("amountCents", if (c.isNull(3)) JSONObject.NULL else c.getString(3)).put("occurredAt", c.getString(4))
                    .put("originalSource", c.getString(5)).put("writeKind", c.getString(6)).put("state", c.getString(7)))
            }
        }
        target.put("records", rows).put("nextCursor", next ?: JSONObject.NULL)
    }
}
