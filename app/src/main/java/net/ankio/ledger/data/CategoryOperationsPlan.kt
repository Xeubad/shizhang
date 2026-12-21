package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.ZoneId

/** 预览和事务内复核共用同一投影。缓存只持有摘要，确认时重新读取命中行。 */
internal class CategoryPlan(
    private val request: CategoryTransfer,
    private val tree: List<CategoryNode>,
    defaults: Map<String, String>,
    zone: ZoneId
) {
    private val direction = request.source.direction
    private val mapping = request.mapping(tree)
    private val node = requireNotNull(tree.findUniqueCategory(request.source.path))
    private val bills = request.kind == "BILLS"
    private val deleting = request.kind == "DELETE"
    private val paths = if (deleting) setOf(node.key.path) else mapping.keys
    private val targetPaths = if (bills) emptySet() else mapping.values.toSet()
    private val target = if (bills) null else mapping[node.key.path]
    private val roots = tree.map { it.key.path }
    private val bounds = request.bounds(zone)
    private val states = linkedMapOf("POSTED" to 0, "REVIEW" to 0, "TRASH" to 0)
    private val references = linkedMapOf<String, Int>()
    val blockers = linkedMapOf<String, Int>()
    val channelChanges = linkedMapOf<String, String>()
    private val moved = mutableListOf<Pair<String, String>>()
    private val items = linkedMapOf<String, BillTotal>()
    private val digest = MessageDigest.getInstance("SHA-256")
    val fingerprint: String by lazy { digest.digest().joinToString("") { "%02x".format(it) } }

    init {
        bind(request.kind, direction, node.key.path, request.target?.path, request.newName, request.includeChildren,
            bounds.first, bounds.second)
        for (root in tree) {
            for (entry in listOf(root) + root.children) {
                bind(entry.key.path, entry.parentKey?.path, entry.label, entry.icon, entry.order,
                    entry.ownDisabled, entry.builtIn)
            }
        }
        mapping.forEach { (old, new) -> bind(old, new) }
        if (deleting) {
            if (node.builtIn || CategoryState.isLocked(direction, node.key.path)) blockers["内置分类"] = 1
            if (node.children.isNotEmpty()) blockers["子分类"] = node.children.size
        }
        if (!bills && direction == Direction.EXPENSE) {
            defaults.toSortedMap().forEach { (key, path) ->
                bind(key, path)
                checkUnmapped(path, 1)
                if (path in paths) {
                    reference("CHANNEL")
                    if (!deleting && (request.kind != "RENAME" || node.parentKey != null || path != node.key.path)) {
                        blockers["请先解除渠道默认分类"] = references.getValue("CHANNEL")
                    }
                    if (request.kind == "RENAME" && node.parentKey == null && path == node.key.path) {
                        channelChanges[key] = mapping.getValue(path)
                    }
                }
            }
        }
    }

    private fun bind(vararg values: Any?) {
        for (value in values) {
            val string = value?.toString()
            digest.update("${string?.length ?: -1}:".toByteArray())
            if (string != null) digest.update(string.toByteArray())
        }
    }

    private fun reference(kind: String, count: Int = 1) {
        if (count > 0) references[kind] = Math.addExact(references[kind] ?: 0, count)
    }

    private fun checkUnmapped(path: String, count: Int) {
        // 独立一级「会员/通讯」及其子路径不属于「会员」。精确命中映射时仍算引用。
        fun within(scope: String): Boolean = path.startsWith("$scope/") && roots.none { root ->
            root.startsWith("$scope/") && (path == root || path.startsWith("$root/"))
        }
        val reason = when {
            path in targetPaths || target?.let(::within) == true -> "目标路径已有引用"
            path !in paths && within(node.key.path) -> "目录外子路径仍有引用"
            else -> return
        }
        blockers[reason] = Math.addExact(blockers[reason] ?: 0, count)
    }

    private fun readUnmapped(db: SQLiteDatabase) {
        val scopes = listOfNotNull(node.key.path, target)
        val fields = listOf("records" to "category", "merchant_profiles" to "category", "merchant_choice" to "path",
            "merchant_scene" to "path",
            "category_names" to "path", "category_icons" to "path", "category_disabled" to "path",
            "category_order" to "path", "category_child_order" to "parent || '/' || name")
        for ((table, field) in fields) {
            val filter = scopes.joinToString(" OR ") { CategoryCatalog.matchesSql("($field)") }
            val args = listOf(direction.name) + scopes.flatMap { listOf(it, it, it) }
            db.rawQuery("SELECT $field,COUNT(*) FROM $table WHERE direction=? AND ($filter) GROUP BY 1", args.toTypedArray()).use { rows ->
                while (rows.moveToNext()) checkUnmapped(rows.getString(0), rows.getInt(1))
            }
        }
    }

    fun read(db: SQLiteDatabase) {
        for (path in paths) {
            val args = mutableListOf(direction.name, path)
            val filter = buildString {
                if (bills) {
                    append(" AND r.state='POSTED' AND d.record_id IS NULL")
                    bounds.first?.let {
                        append(" AND r.occurred_at>=?")
                        args.add(it.toString())
                    }
                    bounds.second?.let {
                        append(" AND r.occurred_at<?")
                        args.add(it.toString())
                    }
                }
            }
            // 回收站、撤销、历史和退款都按原记录身份关联，没有第二份分类字段。
            db.rawQuery("""SELECT r.uid,r.state,r.amount,d.expires_at,r.refund_provider,
                (SELECT COUNT(*) FROM capture_history h WHERE h.record_id=r.id),
                r.id,r.edit_revision,r.occurred_at,o.originalSource,o.writeKind,o.eligible,o.seq,o.merchantKey
                FROM records r LEFT JOIN record_deletions d ON d.record_id=r.id
                LEFT JOIN record_origin o ON o.recordUid=r.uid
                WHERE r.direction=? AND r.category=? $filter ORDER BY r.id""", args.toTypedArray()).use { rows ->
                while (rows.moveToNext()) {
                    bind(path)
                    for (i in 0 until rows.columnCount) bind(rows.getString(i))
                    val state = if (rows.isNull(3)) rows.getString(1) else "TRASH"
                    states[state] = Math.addExact(states.getValue(state), 1)
                    if (bills) {
                        check(!rows.isNull(2) && !rows.isNull(9))
                        items.getOrPut(path) { BillTotal() }.add(direction, rows.getLong(2))
                        moved.add(rows.getString(0) to mapping.getValue(path))
                    } else {
                        if (state == "TRASH") reference("UNDO")
                        if (!rows.isNull(4)) reference("REFUND")
                        reference("HISTORY", rows.getInt(5))
                    }
                }
            }
            if (!bills) readReferences(db, path)
        }
        if (!bills) readUnmapped(db)
        if (deleting) {
            blockers.putAll(states.filterValues { it > 0 })
            blockers.putAll(references)
        }
        if (bills && moved.isEmpty()) blockers["没有符合条件的已入账账单"] = 1
    }

    private fun readReferences(db: SQLiteDatabase, path: String) {
        fun scan(kind: String, sql: String) {
            db.rawQuery(sql, arrayOf(direction.name, path)).use { rows ->
                while (rows.moveToNext()) {
                    reference(kind)
                    bind(kind, path)
                    for (i in 0 until rows.columnCount) bind(rows.getString(i))
                }
            }
        }
        scan("MERCHANT", "SELECT merchant_key,source,updated_at FROM merchant_profiles WHERE direction=? AND category=? ORDER BY merchant_key")
        scan("MERCHANT", "SELECT merchant_key,id,keywords FROM merchant_scene WHERE direction=? AND path=? ORDER BY merchant_key,id")
        scan("CHOICE", "SELECT [key],source,seq,mode,forgotThrough FROM merchant_choice WHERE direction=? AND path=? ORDER BY [key]")
        scan("BRAND", """SELECT a.aliasKey,a.brandKey,a.confirmedSeq FROM merchant_alias a JOIN merchant_choice c
            ON c.[key]=a.brandKey AND c.direction=a.direction WHERE c.direction=? AND c.path=? ORDER BY a.aliasKey""")
    }

    fun json(id: String): JSONObject {
        fun key(path: String) = JSONObject().put("direction", direction.name).put("path", path)
        val result = JSONObject().put("planId", id).put("kind", request.kind).put("sourceKey", key(node.key.path))
            .put("targetKey", mapping[node.key.path]?.let { key(it) } ?: JSONObject.NULL)
            .put("mapping", JSONObject(mapping)).put("countsByState", JSONObject(states))
            .put("references", JSONObject(references)).put("blockers", JSONObject(blockers))
        if (bills) result.put("items", JSONArray(items.map { (path, total) ->
            JSONObject().put("path", path).put("count", total.count).put("amountCents", total.amount.toString())
        }))
        return result
    }

    fun write(db: SQLiteDatabase) {
        check(db.inTransaction() && blockers.isEmpty())
        // 旧手工账单用商户名与原分类是否相等识别占位名。改路径前固定原判定，避免伪造或丢失商户。
        val updateCategory = """UPDATE records SET manual_merchant=CASE
            WHEN source='MANUAL' AND manual_merchant IS NULL THEN TRIM(merchant)<>category
            ELSE manual_merchant END, category=?"""
        if (bills) {
            for ((uid, category) in moved) {
                db.execSQL("$updateCategory WHERE uid=?", arrayOf(category, uid))
                MerchantKnowledge.markMigrated(db, uid)
            }
            return
        }
        val args = arrayOf(direction.name, node.localName)
        val config = listOf("category_names", "category_icons", "category_disabled")
        if (deleting) {
            check(db.delete("custom_categories", "direction=? AND name=?", args) == 1)
            for (table in config) db.delete(table, "direction=? AND path=?", arrayOf(direction.name, node.key.path))
            val parent = node.parentKey
            if (parent == null) {
                db.delete("category_order", "direction=? AND path=?", args)
                CategoryState.saveChildOrder(db, direction, node.key.path, emptyList())
            } else {
                db.delete("category_child_order", "direction=? AND parent=? AND name=?",
                    arrayOf(direction.name, parent.path, node.localName))
            }
            return
        } else {
            val newParent = when (request.kind) {
                "RENAME" -> node.parentKey?.path
                "PROMOTE" -> null
                else -> request.target?.path
            }
            val name = request.newName ?: node.localName
            db.execSQL("UPDATE custom_categories SET name=?,parent=? WHERE direction=? AND name=?",
                arrayOf(name, newParent, direction.name, node.localName))
            if (node.parentKey == null && request.kind == "RENAME") {
                db.execSQL("UPDATE custom_categories SET parent=? WHERE direction=? AND parent=?",
                    arrayOf(name, direction.name, node.key.path))
            }
            for ((old, new) in mapping) {
                val params = arrayOf(new, direction.name, old)
                for (table in config) db.execSQL("UPDATE $table SET path=? WHERE direction=? AND path=?", params)
                db.execSQL("$updateCategory WHERE direction=? AND category=?", params)
                db.execSQL("UPDATE merchant_profiles SET category=? WHERE direction=? AND category=?", params)
                db.execSQL("UPDATE merchant_choice SET path=? WHERE direction=? AND path=?", params)
                db.execSQL("UPDATE merchant_scene SET path=? WHERE direction=? AND path=?", params)
            }
        }
        if ("CHOICE" in references || "MERCHANT" in references) MerchantChoiceStore.nextSequence(db)
        updateOrders(db)
    }

    private fun updateOrders(db: SQLiteDatabase) {
        val oldParent = node.parentKey?.path
        val oldSiblings = oldParent?.let { tree.findCategory(it)!!.children } ?: tree
        val oldNames = oldSiblings.mapNotNull {
            if (it.key != node.key) it.localName else request.newName
        }
        fun save(parent: String?, names: List<String>) {
            if (parent == null) CategoryState.saveOrder(db, direction, names)
            else CategoryState.saveChildOrder(db, direction, parent, names)
        }
        save(oldParent, oldNames)
        if (oldParent == null) {
            save(node.key.path, emptyList())
            if (request.newName != null) save(request.newName, node.children.map { it.localName })
        }
        if (request.kind != "RENAME") {
            val siblings = request.target?.let { tree.findCategory(it.path)!!.children } ?: tree
            save(request.target?.path, siblings.map { it.localName } + node.localName)
        }
    }
}

internal class BillTotal {
    var count = 0
        private set
    var amount = 0L
        private set

    fun add(direction: Direction, cents: Long) {
        require(cents >= 0)
        amount = Math.addExact(amount, if (direction == Direction.EXPENSE) Math.negateExact(cents) else cents)
        count = Math.addExact(count, 1)
    }
}
