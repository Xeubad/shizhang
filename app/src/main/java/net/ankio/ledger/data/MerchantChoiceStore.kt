package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.RecordState

internal object MerchantChoiceStore {
    fun create(db: SQLiteDatabase) {
        db.addColumnIfMissing("records", "edit_revision", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS record_revision AFTER UPDATE ON records
            WHEN NEW.edit_revision=OLD.edit_revision BEGIN
            UPDATE records SET edit_revision=OLD.edit_revision+1 WHERE id=NEW.id;
            END""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS merchant_choice(
            [key] TEXT NOT NULL, direction TEXT NOT NULL, path TEXT NOT NULL, source TEXT NOT NULL,
            seq INTEGER NOT NULL, mode TEXT NOT NULL, forgotThrough INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY([key],direction))""")
        db.execSQL("CREATE TABLE IF NOT EXISTS choice_generation(id INTEGER PRIMARY KEY CHECK(id=1), seq INTEGER NOT NULL)")
        // 普通编辑也要防重，但不能产生手选学习记录。
        db.execSQL("""CREATE TABLE IF NOT EXISTS save_receipt(opId TEXT PRIMARY KEY NOT NULL, payloadHash TEXT NOT NULL,
            recordId INTEGER NOT NULL, recordUid TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS choice_receipt(opId TEXT PRIMARY KEY NOT NULL, payloadHash TEXT NOT NULL,
            recordUid TEXT NOT NULL, seq INTEGER NOT NULL, changed INTEGER NOT NULL, learned INTEGER NOT NULL)""")
    }

    fun preference(db: SQLiteDatabase, key: String, direction: Direction): MerchantPreference? =
        db.rawQuery("SELECT path FROM merchant_choice WHERE [key]=? AND direction=? AND mode='SET'",
            arrayOf(key, direction.name)).use { c ->
            if (c.moveToFirst()) MerchantPreference(key, direction, c.getString(0)) else null
        }

    fun previous(db: SQLiteDatabase, request: SaveRequest): Pair<Long, String>? =
        db.rawQuery("SELECT payloadHash,recordId,recordUid FROM save_receipt WHERE opId=?", arrayOf(request.opId)).use { c ->
            if (!c.moveToFirst()) return null
            require(c.getString(0) == request.payloadHash) { "该操作已保存，请重新打开账单" }
            c.getLong(1) to c.getString(2)
        }

    fun receipt(db: SQLiteDatabase, request: SaveRequest): ChoiceReceipt? =
        db.rawQuery("SELECT payloadHash,recordUid,seq,changed,learned FROM choice_receipt WHERE opId=?", arrayOf(request.opId)).use { c ->
            if (!c.moveToFirst()) return null
            require(c.getString(0) == request.payloadHash) { "该操作已保存，请重新打开账单" }
            ChoiceReceipt(request.opId, c.getString(1), c.getLong(2), c.getLong(3) != 0L, c.getLong(4) != 0L)
        }

    fun rememberSave(db: SQLiteDatabase, record: LedgerRecord, request: SaveRequest) {
        db.insertOrThrow("save_receipt", null, ContentValues().apply {
            put("opId", request.opId)
            put("payloadHash", request.payloadHash)
            put("recordId", record.id)
            put("recordUid", record.uid)
        })
    }

    fun nextSequence(db: SQLiteDatabase): Long {
        check(db.inTransaction())
        db.execSQL("INSERT OR IGNORE INTO choice_generation(id,seq) VALUES(1,0)")
        db.execSQL("UPDATE choice_generation SET seq=seq+1 WHERE id=1")
        return db.rawQuery("SELECT seq FROM choice_generation WHERE id=1", null).use { c ->
            check(c.moveToFirst())
            c.getLong(0)
        }
    }

    fun setPreference(db: SQLiteDatabase, key: String, direction: Direction, name: String, path: String, seq: Long) {
        writeMode(db, key, direction, name, "SET", path, seq)
        val profile = MerchantProfiles.get(db, key, direction) ?: MerchantProfile(key, direction, name, path)
        MerchantProfiles.upsert(db, profile.copy(merchantName = name, category = path,
            source = MerchantProfiles.SOURCE_USER, updatedAt = System.currentTimeMillis()))
    }

    fun writeMode(db: SQLiteDatabase, key: String, direction: Direction, name: String, mode: String, path: String, seq: Long) {
        check(db.inTransaction())
        val values = ContentValues().apply {
            put("merchantName", name)
            put("path", path)
            put("source", ChoiceSource.USER.name)
            put("seq", seq)
            put("mode", mode)
            if (mode == "FORGET") put("forgotThrough", seq)
        }
        if (db.update("merchant_choice", values, "[key]=? AND direction=?", arrayOf(key, direction.name)) == 0) {
            values.put("key", key)
            values.put("direction", direction.name)
            db.insertOrThrow("merchant_choice", null, values)
        }
    }

    fun applyChoice(db: SQLiteDatabase, record: LedgerRecord, intent: ChoiceIntent,
                    request: SaveRequest, changed: Boolean, categoryOnce: Boolean = false): ChoiceReceipt {
        check(db.inTransaction() && record.state == RecordState.POSTED)
        val direction = requireNotNull(record.bill.direction)
        require(intent.confirmed && intent.key == Key(direction, record.bill.category) && intent.opId == request.opId)
        if (categoryOnce) MerchantKnowledge.promoteLocal(db, record.uid, false)
        val key = if (categoryOnce || record.excludesManualMerchant()) null else MerchantNames.key(record.bill.merchant)
        val seq = nextSequence(db)
        if (key != null) {
            setPreference(db, key, direction, record.bill.merchant, intent.key.path, seq)
        }
        db.insertOrThrow("choice_receipt", null, ContentValues().apply {
            put("opId", intent.opId)
            put("payloadHash", request.payloadHash)
            put("recordUid", record.uid)
            put("seq", seq)
            put("changed", if (changed) 1 else 0)
            put("learned", if (key != null) 1 else 0)
        })
        return ChoiceReceipt(intent.opId, record.uid, seq, changed, key != null)
    }
}
