package net.ankio.ledger.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机诊断日志存储：
 * 1) 深度调试会话（events）：手动开启，限时 15 分钟，上限 300 条，仅存主动复现的高密度事件；
 * 2) 常驻轻缓冲（ring_events）：默认开启，上限 120 条、24 小时滚动清理，仅存关键状态切换与失败事件。
 * 两者均只保存在本机，不自动上传。
 */
class ExecutionLog(context:Context,name:String="execution-log.db",private val now:()->Long=System::currentTimeMillis):SQLiteOpenHelper(context,name,null,2) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE session (id INTEGER PRIMARY KEY, started INTEGER NOT NULL, until_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, at_ms INTEGER NOT NULL, channel TEXT NOT NULL, stage TEXT NOT NULL, outcome TEXT NOT NULL, details TEXT NOT NULL)")
        db.execSQL("CREATE TABLE ring_events (id INTEGER PRIMARY KEY AUTOINCREMENT, at_ms INTEGER NOT NULL, channel TEXT NOT NULL, stage TEXT NOT NULL, outcome TEXT NOT NULL, details TEXT NOT NULL)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS ring_events (id INTEGER PRIMARY KEY AUTOINCREMENT, at_ms INTEGER NOT NULL, channel TEXT NOT NULL, stage TEXT NOT NULL, outcome TEXT NOT NULL, details TEXT NOT NULL)")
        }
    }
    @Synchronized fun active():Boolean=runCatching { readableDatabase.rawQuery("SELECT started,until_ms FROM session WHERE id=1",null).use {
        it.moveToFirst() && now() in it.getLong(0) until it.getLong(1) && it.getLong(1)-it.getLong(0)<=DURATION
    } }.getOrDefault(false)
    @Synchronized fun remainingMs():Long=runCatching { readableDatabase.rawQuery("SELECT started,until_ms FROM session WHERE id=1",null).use {
        if (!it.moveToFirst()) return@use 0L
        val started = it.getLong(0)
        val until = it.getLong(1)
        val current = now()
        if (current in started until until && until - started <= DURATION) until - current else 0L
    } }.getOrDefault(0L)
    @Synchronized fun start() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("events",null,null)
            val started = now()
            val session = ContentValues().apply {
                put("id", 1)
                put("started", started)
                put("until_ms", started + DURATION)
            }
            writableDatabase.insertWithOnConflict("session",null,session,SQLiteDatabase.CONFLICT_REPLACE)
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
        event("system","debug","started")
    }
    @Synchronized fun stop() { event("system","debug","stopped");writableDatabase.execSQL("UPDATE session SET until_ms=0 WHERE id=1") }
    @Synchronized fun clear() {
        writableDatabase.delete("events",null,null)
        writableDatabase.delete("ring_events",null,null)
        writableDatabase.delete("session",null,null)
    }
    @Synchronized fun event(channel:String,stage:String,outcome:String,details:JSONObject=JSONObject()) {
        if(!active())return
        val safeChannel = if (channel in ALLOWED_CHANNELS) channel else "system"
        insertRow("events", MAX_EVENTS, safeChannel, stage, outcome, details)
    }
    /** 常驻轻缓冲：即使未开启 15 分钟调试也落盘关键故障与状态切换；若调试已开启，同步写入调试时间线。 */
    @Synchronized fun recordRing(channel:String,stage:String,outcome:String,details:JSONObject=JSONObject()) {
        val safeChannel = if (channel in ALLOWED_CHANNELS) channel else "system"
        insertRow("ring_events", MAX_RING_EVENTS, safeChannel, stage, outcome, details)
        if (active()) insertRow("events", MAX_EVENTS, safeChannel, stage, outcome, details)
    }
    private fun insertRow(table:String,limit:Int,channel:String,stage:String,outcome:String,details:JSONObject) {
        runCatching {
        // Callers pass only deliberately selected fields, never exceptions/HTTP payloads.
        writableDatabase.insertOrThrow(table,null,ContentValues().apply {
            put("at_ms",now());put("channel",channel);put("stage",stage.take(80));put("outcome",outcome.take(120));put("details",details.toString().takeIf { it.length<=12_000 }?:"{\"omitted\":\"details_too_large\"}")
        })
        writableDatabase.execSQL("DELETE FROM $table WHERE id NOT IN (SELECT id FROM $table ORDER BY id DESC LIMIT $limit)")
        } // A diagnostic write failure must never block a transaction or permission change.
    }
    @Synchronized fun snapshot():JSONObject {
        // Expired samples are removed after one day, including on the next export/open.
        writableDatabase.delete("events","at_ms < ?",arrayOf((now()-RETENTION_MS).toString()))
        val session=readableDatabase.rawQuery("SELECT started,until_ms FROM session WHERE id=1",null).use {
            if(it.moveToFirst())JSONObject().put("startedAt",it.getLong(0)).put("until",it.getLong(1)) else JSONObject()
        }
        val events=readEvents("events")
        return session.put("active",active()).put("limit",MAX_EVENTS).put("events",events)
    }
    @Synchronized fun ringSnapshot():JSONObject {
        writableDatabase.delete("ring_events","at_ms < ?",arrayOf((now()-RETENTION_MS).toString()))
        return JSONObject().put("limit", MAX_RING_EVENTS).put("events", readEvents("ring_events"))
    }
    private fun readEvents(table:String):JSONArray = readableDatabase.rawQuery("SELECT at_ms,channel,stage,outcome,details FROM $table ORDER BY id",null).use { rows ->
        JSONArray().apply { while(rows.moveToNext())put(JSONObject().put("at",rows.getLong(0)).put("channel",rows.getString(1)).put("stage",rows.getString(2)).put("outcome",rows.getString(3)).put("details",JSONObject(rows.getString(4)))) }
    }
    companion object {
        const val DURATION=15*60_000L
        const val MAX_EVENTS=300
        const val MAX_RING_EVENTS=120
        const val RETENTION_MS=86_400_000L
        val ALLOWED_CHANNELS=setOf("system","ocr","image","model","payment_auto","assistant","crash","notification_auto","screenshot_watch","voice_assistant","tile")
    }
}
