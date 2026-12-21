package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.UUID

data class MerchantScene(val id: String, val keywords: List<String>, val path: String)

/** 场景独立于默认分类。按完整商户键、方向读取，不继承品牌，也不跨字段拼接。 */
internal object MerchantScenes {
    private const val LIMIT = 30
    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .filterNot(Char::isWhitespace).lowercase()

    fun match(rules: List<MerchantScene>, clues: List<String>, valid: Set<String>): String? {
        if (rules.isEmpty() || clues.isEmpty()) return null
        val fields = clues.map(::normalized)
        val matches = rules.filter { it.path in valid }.mapNotNull { rule ->
            rule.keywords.asSequence().map(::normalized).filter { word -> fields.any { word in it } }
                .maxOfOrNull { it.codePointCount(0, it.length) }?.let { it to rule.path }
        }
        val longest = matches.maxOfOrNull { it.first } ?: return null
        return matches.filter { it.first == longest }.map { it.second }.distinct().singleOrNull()
    }

    fun keywords(array: JSONArray?): List<String> {
        require(array != null && array.length() in 1..10) { "请填写 1 至 10 个关键词" }
        return List(array.length()) { index ->
            val word = (array.opt(index) as? String)?.trim().orEmpty()
            require(word.length in 1..40 && word.none(Char::isISOControl) && normalized(word).isNotEmpty()) {
                "关键词不能为空、含控制符或超过 40 个字符"
            }
            word
        }.distinctBy(::normalized)
    }

    fun decode(profile: JSONObject): List<MerchantScene> {
        if (!profile.has("scenes")) return emptyList()
        val array = profile.optJSONArray("scenes")
        require(array != null && array.length() <= LIMIT) { "商户场景格式或数量无效" }
        val ids = mutableSetOf<String>()
        return List(array.length()) { index ->
            val item = requireNotNull(array.optJSONObject(index)) { "商户场景格式无效" }
            val id = item.opt("id") as? String
            val path = item.opt("path") as? String
            require(id != null && id.matches(Regex("[a-zA-Z0-9_-]{1,64}")) && ids.add(id)) { "场景标识无效或重复" }
            require(path != null && path.isNotBlank() && path.length <= 1024) { "场景分类无效" }
            MerchantScene(id, keywords(item.optJSONArray("keywords")), path)
        }
    }

    fun json(rules: List<MerchantScene>) = JSONArray(rules.map {
        JSONObject().put("id", it.id).put("keywords", JSONArray(it.keywords)).put("path", it.path)
    })

    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS merchant_scene(
            merchant_key TEXT NOT NULL, direction TEXT NOT NULL, id TEXT NOT NULL, keywords TEXT NOT NULL,
            path TEXT NOT NULL, PRIMARY KEY(merchant_key,direction,id))""")
    }

    fun read(db: SQLiteDatabase, key: String? = null, direction: Direction? = null): Map<Pair<String, Direction>, List<MerchantScene>> {
        val filter = if (key == null) "" else " WHERE merchant_key=? AND direction=?"
        val result = mutableMapOf<Pair<String, Direction>, MutableList<MerchantScene>>()
        db.rawQuery("SELECT merchant_key,direction,id,keywords,path FROM merchant_scene$filter ORDER BY rowid",
            key?.let { arrayOf(it, requireNotNull(direction).name) }).use { c ->
            while (c.moveToNext()) {
                val identity = c.getString(0) to Direction.valueOf(c.getString(1))
                result.getOrPut(identity) { mutableListOf() }.add(
                    MerchantScene(c.getString(2), keywords(JSONArray(c.getString(3))), c.getString(4)))
            }
        }
        return result
    }

    fun insert(db: SQLiteDatabase, key: String, side: Direction, rule: MerchantScene) {
        db.execSQL("INSERT INTO merchant_scene(merchant_key,direction,id,keywords,path) VALUES(?,?,?,?,?)",
            arrayOf(key, side.name, rule.id, JSONArray(rule.keywords).toString(), rule.path))
    }

    fun change(db: SQLiteDatabase, key: String, side: Direction, input: JSONObject, deleting: Boolean) {
        val id = requireNotNull(input.opt("sceneId") as? String) { "场景标识无效" }
        val rules = read(db, key, side)[key to side].orEmpty()
        require(if (id.isEmpty()) !deleting && rules.size < LIMIT else rules.any { it.id == id }) {
            "场景已失效或达到 $LIMIT 条上限"
        }
        val where = "merchant_key=? AND direction=? AND id=?"
        val args = arrayOf(key, side.name, id)
        if (deleting) {
            check(db.delete("merchant_scene", where, args) == 1)
        } else {
            val words = keywords(input.optJSONArray("keywords"))
            val path = input.getString("path")
            if (id.isEmpty()) insert(db, key, side, MerchantScene(UUID.randomUUID().toString(), words, path))
            else db.execSQL("UPDATE merchant_scene SET keywords=?,path=? WHERE $where",
                arrayOf(JSONArray(words).toString(), path, *args))
        }
        MerchantChoiceStore.nextSequence(db)
    }
}
