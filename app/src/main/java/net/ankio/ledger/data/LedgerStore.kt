package net.ankio.ledger.data

import android.content.ContentValues
import net.ankio.ledger.ocr.MerchantIconEncoding
import net.ankio.ledger.ocr.IconLocalization
import android.graphics.BitmapFactory
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import net.ankio.ledger.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class LedgerRecord(
    val id: Long = 0,
    val uid: String = UUID.randomUUID().toString(),
    val capture: Capture,
    val bill: ParsedBill,
    val state: RecordState,
    val reason: String = bill.reason,
    val duplicateId: Long? = null,
    val note: String = "",
    val identities: List<TransactionIdentity> = emptyList(),
    val tags: List<String> = emptyList(),
    val requiresReimbursement: Boolean = false,
    val accountUid: String? = null,
    val accountEffect: Long = 0,
    val userProvider: String? = null,
) {
    var revision: Long = 0L
        internal set

    // 旧手记没有来源标记。同名仅影响学习资格，改类时沿用原判断。
    internal var manualMerchantEligible: Boolean = bill.merchant.trim() != bill.category

    // 旧备份只保存了疑重原因。保留确认要求，关联主键仅在原账本内有效。
    val requiresDuplicateConfirmation: Boolean
        get() = duplicateId != null || state == RecordState.REVIEW && when (reason.removePrefix("$IMAGE_REVIEW。")) {
            DUPLICATE_REASON, REFUNDED_PAYMENT_REASON -> true
            else -> false
        }

    fun existing() = ExistingBill(id, capture.source, capture.origin, capture.text,
        bill.amountCents, bill.direction, bill.merchant, bill.occurredAt, bill.transactionId, bill.timeExplicit)
}

private const val IMAGE_REVIEW = "手动选图，请核对后确认"
private const val DUPLICATE_REASON = "疑似与已有账单重复，请核对后保存"
private const val REFUNDED_PAYMENT_REASON = "疑似为已退款账单的原付款页面，请核对后保存"

internal fun Capture.isImportedImage() = source == Source.IMAGE && (origin == "image" || origin == "share")

internal fun LedgerRecord.isImageReview() = state == RecordState.REVIEW && capture.isImportedImage()

// 累计退款变化会改变净支出，待确认状态只按支付平台和单号判断。
internal fun LedgerRecord.blocksAutomaticRefund(incoming: ParsedBill): Boolean {
    val provider = incoming.refund?.provider ?: return false
    val id = incoming.transactionId?.takeIf(String::isNotBlank) ?: return false
    return isImageReview() && (refundIdentityMatches(this, incoming) ||
        (bill.refund?.provider == provider && bill.transactionId == id))
}

private fun refundIdentityMatches(original:LedgerRecord,incoming:ParsedBill):Boolean {
    val provider=incoming.refund?.provider ?: return false
    val id=incoming.transactionId?.takeIf(String::isNotBlank) ?: return false
    return original.identities.any { it.scope==provider && it.value==id } ||
        paymentProvider(original.capture)==provider && original.bill.transactionId==id
}

sealed class IngestResult {
    data class Saved(val record: LedgerRecord, val updated: Boolean = false, val supplemented: Boolean = false) : IngestResult()
    data object DuplicateSkipped : IngestResult()
    data object Ignored : IngestResult()
    data class Skipped(val message:String):IngestResult()
}

data class DeletedRecord(val id:Long,val expiresAt:Long)

class LedgerStore(context: Context, private val name: String = "ledger.db", private val screenshots: ScreenshotStore = ScreenshotStore.get(context)) : SQLiteOpenHelper(context, name, null, DATABASE_VERSION) {
    internal val reimbursementContext: Context = context.applicationContext
    private val appContext: Context = context.applicationContext
    private val migration = MigrationWiring(appContext, name)
    private val statisticsObserver = StatisticsRevisionObserver()

    @Synchronized override fun getWritableDatabase(): SQLiteDatabase = migration.access {
        super.getWritableDatabase()
    }

    @Synchronized override fun getReadableDatabase(): SQLiteDatabase = migration.access {
        super.getReadableDatabase()
    }

    @Synchronized internal fun statisticsRevision(appRevision: Long): StatisticsRevision = try {
        statisticsObserver.read(readableDatabase, appRevision)
    } catch (error: Exception) {
        statisticsObserver.close()
        throw error
    }

    @Synchronized override fun close() {
        statisticsObserver.close()
        super.close()
    }

    @Synchronized internal fun recoverMigration(): Boolean = runCatching {
        writableDatabase
        true
    }.onFailure { if (migrationRecoveryObservation?.status != "LOCKED") migration.lock() }.getOrDefault(false)

    internal var migrationRecoveryObservation: MigrationRecoveryObservation? = null
        private set

    internal fun lookupReceipt(source: ImportPreview): ReceiptLookup = migration.lookupReceipt(source)

    @Synchronized internal fun reviewMigrationReceipt(lease: InputLease, source: ImportPreview): ReceiptLookup =
        migration.reviewReceipt(lease, source, ::close)

    internal fun setScreenshotRetentionDays(days: Int): JSONObject = guardedWrite {
        screenshots.setRetentionDays(days)
    }

    @Synchronized internal fun applyMigration(uri: android.net.Uri, plan: ImportPlan): MigrationReport =
        withMigrationWriteEnabled(MIGRATION_WRITES_ENABLED, plan) {
            migration.submit(uri, plan, ::rotateMigrationHandle, ::close)
        }.report

    @Synchronized internal fun applyMigration(lease: InputLease, plan: ImportPlan): MigrationSubmission {
        if (!migrationSubmissionEnabled(MIGRATION_WRITES_ENABLED, plan)) return migrationInputBlocked(plan)
        return migration.submit(lease, plan, ::rotateMigrationHandle, ::close)
    }

    private fun rotateMigrationHandle(): SQLiteDatabase? {
        categoryOperations.recover()
        // 旧 getter 可能被调用方长期持有，写入前必须撤销旧句柄。
        val previous = writableDatabase
        if (!migration.canRotate(previous)) return null
        close()
        return if (previous.isOpen) null else writableDatabase
    }

    @Synchronized internal fun exportMigration(output: java.io.OutputStream) = migration.access {
        categoryOperations.recover()
        migration.export(readableDatabase, output)
    }

    @Synchronized internal fun migrationMerchantCandidates(): JSONObject = migration.access {
        val file = reimbursementContext.getDatabasePath(name)
        if (file.exists()) SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
            knowledge.migratedSnapshot(it)
        } else JSONObject().put("ok", true).put("rev", payloadHash(0L, "[]")).put("rows", JSONArray())
    }

    internal fun <T> guardedWrite(block: () -> T): T {
        // 在等待 Store 之前取代次，避免迁移开始前的设置请求在迁移完成后覆盖新值。
        val gate = MigrationGate.process
        val ticket = gate.ticket()
        check(ticket != null) { "迁移中或恢复待复核" }
        return synchronized(this) {
            migration.access {
                writableDatabase
                check(gate.valid(ticket)) { "账本已发生迁移，请重试" }
                block()
            }
        }
    }

    internal val categoryOperations by lazy {
        CategoryOperations(this, appContext.getSharedPreferences("channels", Context.MODE_PRIVATE))
    }
    internal val reimbursementDirectory = java.io.File(context.filesDir, "reimbursement-originals/" + UUID.nameUUIDFromBytes(name.toByteArray()).toString())
    private fun imageOwner(id: Long) = "ledger:$name:$id"
    private fun historyOwner(id: Long, sequence: Int) = if (sequence == 1) imageOwner(id) else "ledger:$name:$id:history:$sequence"

    // 预览不能通过 SQLiteOpenHelper 打开库，否则会触发建表、升级或 onOpen 回填。
    @Synchronized internal fun requireEmptyForMigration() {
        val file = reimbursementContext.getDatabasePath(name)
        if (file.exists()) SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
            requireEmptyForMigration(it)
        }
    }

    internal fun requireEmptyForMigration(db: SQLiteDatabase) {
        // 包括软删记录、懒建的分类排序表及独立于账单的档案，排除 SQLite 元数据和一次性回填标记。
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*' " +
            "AND name NOT IN ('android_metadata','kb_backfill')", null).use { tables ->
            while (tables.moveToNext()) {
                val table = tables.getString(0).replace("\"", "\"\"")
                db.rawQuery("SELECT 1 FROM \"$table\" LIMIT 1", null).use {
                    if (it.moveToFirst()) throw LegacyMigration.NonEmpty()
                }
            }
        }
    }

    internal fun releaseMigrationOwner(owner: String) = screenshots.release(owner)

    override fun onOpen(db:SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) {
            check(db.migrationQuery("SELECT singleton FROM migration_pending") { it.getInt(0) }.isEmpty())
            return
        }
        recoverMigrationBeforeMaintenance(
            recover = { observe -> migration.recover(db, observe) },
            observe = { migrationRecoveryObservation = it },
            maintain = { runStartupMaintenance(db) }
        )
    }

    private fun runStartupMaintenance(db: SQLiteDatabase) {
        runCatching { db.execSQL("PRAGMA temp_store = MEMORY") }
        runCatching {
            db.execSQL("CREATE INDEX IF NOT EXISTS records_state_dir_time ON records(state, direction, occurred_at DESC, id DESC)")
        }
        // 一次性回填：从已入账账单聚合商户档案。标记表保证只跑一次，中途失败下次启动重试。
        db.execSQL("CREATE TABLE IF NOT EXISTS kb_backfill (id INTEGER PRIMARY KEY CHECK(id=1), done_at INTEGER NOT NULL)")
        val backfilled=db.rawQuery("SELECT 1 FROM kb_backfill WHERE id=1",null).use { it.moveToFirst() }
        if(!backfilled) {
            MerchantProfiles.backfillFromRecords(db)
            db.execSQL("INSERT OR REPLACE INTO kb_backfill(id,done_at) VALUES(1,?)",arrayOf(System.currentTimeMillis()))
        }
        // Migrate one durable reference before clearing each legacy BLOB; safe to resume after a crash.
        var migratedBytes=0L
        db.rawQuery("SELECT i.record_id,length(i.image),r.received_at FROM capture_images i JOIN records r ON i.record_id=r.id WHERE i.image IS NOT NULL",null).use { c ->
            while(c.moveToNext()) {
                val image=LegacyScreenshots.read(db,"capture_images","record_id",c.getLong(0),c.getInt(1))
                screenshots.put(imageOwner(c.getLong(0)),image,c.getLong(2),"HISTORY")
                db.execSQL("UPDATE capture_images SET image=NULL WHERE record_id=?",arrayOf(c.getLong(0)))
                migratedBytes+=image.size
            }
        }
        db.rawQuery("SELECT h.record_id,h.sequence,d.record_id FROM capture_history h LEFT JOIN record_deletions d ON d.record_id=h.record_id", null).use { c ->
            while(c.moveToNext()) screenshots.state(historyOwner(c.getLong(0),c.getInt(1)),if(c.isNull(2))"HISTORY" else "UNDO")
        }
        LegacyScreenshots.compact(db,migratedBytes)
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE records (
            id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE,
            source TEXT NOT NULL, origin TEXT NOT NULL, raw_text TEXT NOT NULL,
            received_at INTEGER NOT NULL, amount INTEGER, direction TEXT,
            merchant TEXT NOT NULL, category TEXT NOT NULL, occurred_at INTEGER NOT NULL,
            transaction_id TEXT, reliable INTEGER NOT NULL, time_explicit INTEGER NOT NULL,
            state TEXT NOT NULL, reason TEXT NOT NULL, duplicate_id INTEGER, note TEXT NOT NULL, tags TEXT NOT NULL DEFAULT '',
            requires_reimbursement INTEGER NOT NULL DEFAULT 0 CHECK(requires_reimbursement IN (0,1)))""")
        db.execSQL("CREATE INDEX records_time ON records(occurred_at)")
        db.execSQL("CREATE INDEX records_transaction ON records(transaction_id)")
        db.execSQL("CREATE INDEX records_received ON records(received_at)")
        db.execSQL("CREATE TABLE capture_events (event_key TEXT PRIMARY KEY NOT NULL, received_at INTEGER NOT NULL)")
        createAccountsAndCategories(db)
        createCaptureImages(db)
        createMerchantIcons(db)
        createRefunds(db)
        createIdentitiesAndUndo(db)
        ReimbursementStore.createSchema(db)
        AccountPostings.create(db)
        AccountTransfers.createSchema(db)
        createShareProviderColumn(db)
        CategoryNames.create(db)
        CategoryIcons.create(db)
        MerchantProfiles.create(db)
        MerchantChoiceStore.create(db)
        createTaskBindings(db)
        addManualMerchantFlag(db)
        MerchantKnowledge.create(db)
        MerchantAliases.create(db)
        CategoryOperations.create(db)
        MigrationSql.createSchema(db)
        createMerchantScenes(db)
    }

    private fun createMerchantScenes(db: SQLiteDatabase) {
        MerchantScenes.create(db)
        db.addColumnIfMissing("records", "scene_clues", "TEXT")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1 until DATABASE_VERSION && newVersion == DATABASE_VERSION) { "Unsupported database migration $oldVersion → $newVersion" }
        if(oldVersion<13)upgradeLegacy(db,oldVersion,13)
        if(oldVersion<14) {
            AccountPostings.create(db)
            AccountTransfers.createSchema(db)
        }
        createShareProviderColumn(db)
        // 两级分类：先备份旧分类文本，再挂 parent 列并迁移旧内置值。
        if(oldVersion<16)migrateCategories(db)
        CategoryNames.create(db)
        CategoryIcons.create(db)
        // v20：商户分类记忆升级为商户档案，旧表数据迁移后删除。
        if(oldVersion<20) MerchantProfiles.migrateFromCategories(db)
        if(oldVersion<22) MerchantChoiceStore.create(db)
        if(oldVersion<23) createTaskBindings(db)
        if(oldVersion<24) addManualMerchantFlag(db)
        if(oldVersion<25) MerchantKnowledge.create(db)
        if(oldVersion<26) MerchantAliases.create(db)
        if (oldVersion < 27) {
            // 兼容 v21 封存表和旧版按需创建的排序表。
            CategoryState.create(db)
            CategoryOperations.create(db)
        }
        if (oldVersion < 28) MigrationSql.createSchema(db)
        if (oldVersion < 29) createMerchantScenes(db)
    }

    private fun addManualMerchantFlag(db: SQLiteDatabase) {
        db.addColumnIfMissing("records", "manual_merchant", "INTEGER CHECK(manual_merchant IN (0,1))")
    }

    // 任务库独立提交。账单绑定随扣款提交，即使任务更新失败，换操作号也不能重复入账。
    private fun createTaskBindings(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS task_posting(taskId INTEGER PRIMARY KEY,
            recordId INTEGER NOT NULL, recordUid TEXT NOT NULL)""")
    }

    internal fun taskPosting(taskId: Long): Pair<Long, String>? = readableDatabase.rawQuery(
        "SELECT recordId,recordUid FROM task_posting WHERE taskId=?", arrayOf(taskId.toString())
    ).use { if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null }

    private fun bindTask(db: SQLiteDatabase, taskId: Long, saved: LedgerRecord) {
        check(db.inTransaction())
        db.insertOrThrow("task_posting", null, ContentValues().apply {
            put("taskId", taskId)
            put("recordId", saved.id)
            put("recordUid", saved.uid)
        })
    }

    /**
     * v16：custom_categories 增加 parent；records.category 的旧内置值按 CategoryCatalog 映射一次。
     * 迁移不可逆，先把 uid→旧分类写入应用私有目录作为兜底。
     */
    private fun migrateCategories(db: SQLiteDatabase) {
        val snapshot = JSONArray()
        db.rawQuery("SELECT uid, category FROM records", null).use { cursor ->
            while (cursor.moveToNext()) snapshot.put(
                JSONObject().put("uid", cursor.getString(0)).put("category", cursor.getString(1)))
        }
        val dir = appContext.filesDir
        // 只保留最近一份分类迁移备份，避免反复升级时堆积。
        dir.listFiles { file -> file.name.startsWith("category-migration-") }
            ?.forEach { it.delete() }
        java.io.File(dir, "category-migration-${System.currentTimeMillis()}.json")
            .writeText(JSONObject().put("version", 1).put("records", snapshot).toString())

        // 从 v1 直升时 createAccountsAndCategories 已用新表结构，需避免重复加列。
        val hasParent = db.rawQuery("PRAGMA table_info(custom_categories)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(c.getColumnIndexOrThrow("name")) == "parent") found = true
            found
        }
        if (!hasParent) db.execSQL("ALTER TABLE custom_categories ADD COLUMN parent TEXT")

        var changed = 0
        Direction.entries.forEach { direction ->
            val names = db.rawQuery("SELECT DISTINCT category FROM records WHERE direction=?",
                arrayOf(direction.name)).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            names.forEach { old ->
                val new = CategoryCatalog.migrationTarget(direction, old) ?: return@forEach
                if (new == old) return@forEach
                changed += db.update("records", ContentValues().apply { put("category", new) },
                    "category=? AND direction=?", arrayOf(old, direction.name))
            }
        }
        appContext.getSharedPreferences(PREFS_CATEGORY_MIGRATION, Context.MODE_PRIVATE).edit()
            .putInt(KEY_CATEGORY_MIGRATION_CHANGED, changed)
            .putLong(KEY_CATEGORY_MIGRATION_AT, System.currentTimeMillis())
            .apply()
    }

    /** 分类迁移结果，供前端显示一次性提示；没有迁移过时返回 null。 */
    fun categoryMigrationSummary(): JSONObject? {
        val prefs = appContext.getSharedPreferences(PREFS_CATEGORY_MIGRATION, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_CATEGORY_MIGRATION_CHANGED)) return null
        return JSONObject()
            .put("changed", prefs.getInt(KEY_CATEGORY_MIGRATION_CHANGED, 0))
            .put("at", prefs.getLong(KEY_CATEGORY_MIGRATION_AT, 0))
    }

    private fun upgradeLegacy(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        check(oldVersion in 1..12 && newVersion == 13) { "Unsupported database migration $oldVersion → $newVersion" }
        ReimbursementStore.createSchema(db)
        if (oldVersion >= 10) return
        db.execSQL("ALTER TABLE records ADD COLUMN requires_reimbursement INTEGER NOT NULL DEFAULT 0 CHECK(requires_reimbursement IN (0,1))")
        if(oldVersion==9) {
            // Exact label migration in SQLiteOpenHelper's transaction; financial fields never change.
            val marked=BillTags.toStorage(listOf("报销"))
            db.execSQL("UPDATE records SET requires_reimbursement=1 WHERE instr(tags,?)>0",arrayOf(marked))
            db.rawQuery("SELECT id,tags FROM records WHERE requires_reimbursement=1",null).use { c ->
                while(c.moveToNext())db.update("records",ContentValues().apply {
                    put("tags",BillTags.toStorage(BillTags.fromStorage(c.getString(1))-"报销"))
                },"id=?",arrayOf(c.getLong(0).toString()))
            }
            return
        }
        // Add metadata before legacy readers run; v8 requires no identity/history rebuild.
        db.execSQL("ALTER TABLE records ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
        if(oldVersion==8)return
        // SQLiteOpenHelper wraps this migration in a transaction; existing bills remain untouched.
        if (oldVersion == 1) createAccountsAndCategories(db)
        if (oldVersion < 3) createCaptureImages(db)
        if (oldVersion < 5) {
            if (oldVersion == 4) db.execSQL("ALTER TABLE merchant_icons RENAME TO legacy_merchant_icons")
            createMerchantIcons(db)
            db.query("records", arrayOf("id", "merchant"), null, null, null, null, null).use { cursor ->
                while (cursor.moveToNext()) linkMerchantIcon(db, cursor.getLong(0), cursor.getString(1), null)
            }
            if (oldVersion == 4) migratePreviewIcons(db)
        }
        if (oldVersion in 3..5) {
            db.execSQL("ALTER TABLE capture_images RENAME TO legacy_capture_images")
            createCaptureImages(db)
            db.execSQL("INSERT INTO capture_images(record_id,image) SELECT record_id,image FROM legacy_capture_images")
            db.execSQL("DROP TABLE legacy_capture_images")
        }
        createRefunds(db)
        db.execSQL("""INSERT OR IGNORE INTO capture_history(record_id,sequence,at,kind,amount,refunded,raw_text,refund_mode)
            SELECT id,1,received_at,'payment',amount,0,raw_text,'cumulative' FROM records""")
        createIdentitiesAndUndo(db)
        db.query("records",null,null,null,null,null,null).use { c -> while(c.moveToNext()) {
            val record=read(c)
            val captured=db.rawQuery("SELECT raw_text FROM capture_history WHERE record_id=?",arrayOf(record.id.toString())).use { h->
                buildList { while(h.moveToNext())addAll(TransactionIdentities.from(record.capture.copy(text=h.getString(0)),record.bill.copy(transactionId=null))) }
            }
            val recovered=(TransactionIdentities.from(record.capture,record.bill)+captured).distinct().groupBy { it.scope }.values.filter { it.size==1 }.flatten()
            persistIdentities(db,record.id,recovered)
        } }
    }

    private fun createIdentitiesAndUndo(db:SQLiteDatabase) {
        val columns=db.rawQuery("PRAGMA table_info(records)",null).use { c->buildSet { while(c.moveToNext())add(c.getString(1)) } }
        if("transaction_identities" !in columns)db.execSQL("ALTER TABLE records ADD COLUMN transaction_identities TEXT NOT NULL DEFAULT '[]'")
        db.execSQL("CREATE TABLE IF NOT EXISTS record_identities(record_id INTEGER NOT NULL,scope TEXT NOT NULL,value TEXT NOT NULL,PRIMARY KEY(record_id,scope))")
        db.execSQL("CREATE INDEX IF NOT EXISTS identities_lookup ON record_identities(scope,value)")
        db.execSQL("CREATE TABLE IF NOT EXISTS record_deletions(record_id INTEGER PRIMARY KEY NOT NULL,expires_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS records_state_time ON records(state,occurred_at DESC,id DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS records_time_id ON records(occurred_at DESC,id DESC)")
    }

    private fun identities(record:LedgerRecord)=(record.identities+TransactionIdentities.from(record.capture,record.bill)).distinct()
    private fun identitiesConflict(old:LedgerRecord,capture:Capture,bill:ParsedBill):Boolean {
        val incoming=TransactionIdentities.from(capture,bill)
        return old.identities.any { previous->incoming.any { it.scope==previous.scope && it.value!=previous.value } }
    }
    private fun primaryIssuerConflictsWithCapture(capture:Capture,bill:ParsedBill):Boolean {
        val id=bill.transactionId ?: return false
        if(TransactionIdentities.reservedPrimary(capture,id))return true
        val claimed=TransactionIdentities.from(capture,bill).filter { it.value==id }
        return claimed.isNotEmpty() && claimed.none { it.scope==TransactionIdentities.scope(capture) }
    }
    private fun persistIdentities(db:SQLiteDatabase,id:Long,ids:List<TransactionIdentity>) {
        val valid=ids.distinct();require(valid.groupBy { it.scope }.all { (_,items)->items.size==1 }) { "交易标识冲突" }
        db.delete("record_identities","record_id=?",arrayOf(id.toString()))
        valid.forEach { identity-> require(TransactionIdentities.valid(identity))
            db.insertOrThrow("record_identities",null,ContentValues().apply {
                put("record_id",id);put("scope",identity.scope);put("value",identity.value)
            })
        }
        db.update("records",ContentValues().apply { put("transaction_identities",TransactionIdentities.encode(valid)) },"id=?",arrayOf(id.toString()))
    }

    private fun identityMatch(db:SQLiteDatabase,capture:Capture,bill:ParsedBill):LedgerRecord? {
        val incoming=TransactionIdentities.from(capture,bill)
        if(incoming.isEmpty())return null
        val ids=incoming.flatMap { identity->db.rawQuery("SELECT record_id FROM record_identities WHERE scope=? AND value=?",arrayOf(identity.scope,identity.value))
            .use { c->buildList { while(c.moveToNext())add(c.getLong(0)) } } }.distinct()
        if(ids.size!=1)return null
        val old=get(ids.single())?:return null
        if(old.state!=RecordState.POSTED || old.bill.direction!=bill.direction || (old.bill.refund?.originalAmountCents ?: old.bill.amountCents)!=bill.amountCents)return null
        val combined=(old.identities+incoming).distinct()
        if(combined.groupBy { it.scope }.any { (_,items)->items.size>1 })return null
        return old.copy(identities=combined)
    }

    /** Read-only resolution for feedback after an already-known capture. */
    fun matchingIdentity(capture:Capture,bill:ParsedBill):LedgerRecord? = identityMatch(readableDatabase,capture,bill)?.let { get(it.id) }

    private fun reviewReason(manual: Boolean, detail: String): String = when {
        !manual -> detail
        detail.isBlank() -> IMAGE_REVIEW
        else -> "$IMAGE_REVIEW。$detail"
    }

    private fun LedgerRecord.includesRefund(refund: RefundInfo): Boolean {
        if (bill.refund == refund) return true
        if (state != RecordState.POSTED || bill.refund?.provider != refund.provider) return false
        return captureHistory(id).any { entry ->
            entry.kind in setOf("partial_refund", "full_refund") && entry.refundMode == refund.mode &&
                entry.refundId == refund.refundId && entry.refundAmountCents == refund.refundedCents
        }
    }

    /** 手选和分享只定位原记录，自动识别也不能消耗尚未确认的截图证据。 */
    internal fun matchingImageReview(capture: Capture, bill: ParsedBill, image: ByteArray?, imported: Boolean): LedgerRecord? {
        val gross = bill.refund?.originalAmountCents ?: bill.amountCents ?: return null
        val direction = bill.direction ?: return null
        val scope = if (imported) "" else " AND state='REVIEW' AND source='IMAGE'"
        val candidates = query("direction=? AND (amount=? OR refund_original=?)$scope",
            arrayOf(direction.name, gross.toString(), gross.toString()))
        val incoming = TransactionIdentities.from(capture, bill)
        val provider = TransactionIdentities.scope(capture)
        val primary = bill.transactionId?.takeUnless { it.isBlank() || primaryIssuerConflictsWithCapture(capture, bill) }
        val fingerprint by lazy { image?.let { bytes ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        } }
        return candidates.singleOrNull { old ->
            if (!imported && !old.isImageReview()) return@singleOrNull false
            if ((old.bill.refund?.originalAmountCents ?: old.bill.amountCents) != gross) return@singleOrNull false
            if (incoming.any { id -> old.identities.any { it.scope == id.scope && it.value != id.value } }) return@singleOrNull false
            val refund = bill.refund
            if (refund != null && !old.includesRefund(refund)) return@singleOrNull false
            if (refund == null && old.bill.refund != null && old.state != RecordState.POSTED) return@singleOrNull false
            val sameIdentity = incoming.any { it in old.identities } ||
                (primary != null && primary == old.bill.transactionId && provider != null && provider == TransactionIdentities.scope(old.capture) &&
                    !primaryIssuerConflictsWithCapture(old.capture, old.bill))
            sameIdentity || (image != null && (primary == null || old.bill.transactionId.isNullOrBlank() || primary == old.bill.transactionId) &&
                screenshots.fingerprint(imageOwner(old.id)) == fingerprint)
        }
    }

    private fun createShareProviderColumn(db:SQLiteDatabase) {
        // 用户标注不参与退款、去重或账户匹配，原始支付证据保留在 capture 中。
        val exists=db.rawQuery("PRAGMA table_info(records)",null).use { c ->
            generateSequence { if(c.moveToNext())c.getString(1) else null }.any { it=="user_provider" }
        }
        if(!exists)db.execSQL("ALTER TABLE records ADD COLUMN user_provider TEXT CHECK(user_provider IS NULL OR (user_provider IN ('wechat','alipay') AND source='IMAGE' AND origin='share'))")
    }

    private fun createRefunds(db: SQLiteDatabase) {
        val columns=db.rawQuery("PRAGMA table_info(records)",null).use { c -> buildSet { while(c.moveToNext())add(c.getString(1)) } }
        mapOf("refund_provider" to "TEXT","refund_original" to "INTEGER","refund_amount" to "INTEGER",
            "refund_mode" to "TEXT","refund_id" to "TEXT").forEach { (column,type) ->
            if(column !in columns)db.execSQL("ALTER TABLE records ADD COLUMN $column $type")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS capture_history(record_id INTEGER NOT NULL,sequence INTEGER NOT NULL,
            at INTEGER NOT NULL,kind TEXT NOT NULL,amount INTEGER,refunded INTEGER NOT NULL,
            raw_text TEXT NOT NULL,refund_mode TEXT NOT NULL,refund_id TEXT,refund_amount INTEGER,
            PRIMARY KEY(record_id,sequence))""")
    }

    private fun createMerchantIcons(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE merchant_icons (record_id INTEGER PRIMARY KEY NOT NULL, merchant_key TEXT NOT NULL)")
        db.execSQL("CREATE INDEX merchant_icons_key ON merchant_icons(merchant_key)")
        db.execSQL("CREATE TABLE merchant_icon_assets (merchant_key TEXT PRIMARY KEY NOT NULL, image BLOB NOT NULL)")
    }

    private fun linkMerchantIcon(db: SQLiteDatabase, id: Long, merchant: String, image: ByteArray?) {
        val key = MerchantNames.key(merchant) ?: return
        // References also exist for bills without a crop, so a later icon serves earlier same-name bills.
        db.insertWithOnConflict("merchant_icons", null, ContentValues().apply {
            put("record_id", id); put("merchant_key", key)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        if (image != null) {
            val existing=db.query("merchant_icon_assets",arrayOf("image"),"merchant_key=?",arrayOf(key),null,null,null).use { if(it.moveToFirst())it.getBlob(0) else null }
            if(existing==null || !IconLocalization.usableThumbnail(existing) && IconLocalization.usableThumbnail(image))
                db.insertWithOnConflict("merchant_icon_assets", null, ContentValues().apply {
                    put("merchant_key", key); put("image", image)
                }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun iconKey(db: SQLiteDatabase, id: Long): String? = db.query("merchant_icons", arrayOf("merchant_key"),
        "record_id = ?", arrayOf(id.toString()), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun pruneIcon(db: SQLiteDatabase, key: String?) {
        if (key != null) db.execSQL("DELETE FROM merchant_icon_assets WHERE merchant_key = ? AND NOT EXISTS " +
            "(SELECT 1 FROM merchant_icons WHERE merchant_key = ?)", arrayOf(key, key))
    }

    /** Enrich a proven payment without replacing financial fields or user-authored names.
     * A short OCR truncation is repairable only when its original raw line survives and
     * the new screenshot independently corroborates the longer display name. */
    private fun enrichPaymentPresentation(db:SQLiteDatabase,original:LedgerRecord,capture:Capture,bill:ParsedBill,image:ByteArray?):LedgerRecord {
        fun compact(value:String)=java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC)
            .filterNot(Char::isWhitespace).lowercase(java.util.Locale.ROOT)
        val before=compact(original.bill.merchant);val after=compact(bill.merchant)
        val sameName=MerchantNames.key(bill.merchant)?.let { it==MerchantNames.key(original.bill.merchant) }==true
        val incomingLines=capture.text.lineSequence().map(::compact).filter(String::isNotBlank).toList()
        val sharedIdentity=original.identities.any { it in TransactionIdentities.from(capture,bill) }
        val originalEvidence=original.capture.text.lineSequence().map(::compact).any { it==before }
        val corroborated=incomingLines.count { it==after }>=2 ||
            incomingLines.any { it==after } && incomingLines.any { it.contains(after) && it.endsWith("公司") }
        val repair=!sameName && bill.reliable && sharedIdentity &&
            original.capture.source in setOf(Source.OCR,Source.IMAGE) && capture.source in setOf(Source.OCR,Source.IMAGE) &&
            (LocalOcrBillParser.isMerchantInterfaceText(before) ||
                before.length>=3 && after.length-before.length in 1..2 && after.startsWith(before)) &&
            originalEvidence && corroborated && MerchantNames.key(bill.merchant)!=null
        val result=if(repair) {
            check(db.update("records",ContentValues().apply { put("merchant",bill.merchant) },"id=?",arrayOf(original.id.toString()))==1)
            val previousKey=iconKey(db,original.id)
            MerchantKnowledge.rekey(db, original.uid, bill.merchant)
            linkMerchantIcon(db,original.id,bill.merchant,image?:merchantIcon(original.id))
            pruneIcon(db,previousKey)
            original.copy(bill=original.bill.copy(merchant=bill.merchant))
        }else original
        if(sameName)linkMerchantIcon(db,original.id,original.bill.merchant,image)
        return result
    }

    /** Internal pre-release v4 used one PNG per record; preserve these when upgrading a preview. */
    private fun migratePreviewIcons(db: SQLiteDatabase) {
        db.rawQuery("SELECT l.merchant_key, a.image FROM legacy_merchant_icons a JOIN merchant_icons l ON a.record_id = l.record_id ORDER BY a.record_id", null).use { cursor ->
            while (cursor.moveToNext()) {
                val input = cursor.getBlob(1)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(input, 0, input.size, bounds)
                if (bounds.outWidth !in 1..128 || bounds.outHeight !in 1..128) continue
                val bitmap = BitmapFactory.decodeByteArray(input, 0, input.size) ?: continue
                try {
                    val image = MerchantIconEncoding.encode(bitmap) ?: continue
                    db.insertWithOnConflict("merchant_icon_assets", null, ContentValues().apply {
                        put("merchant_key", cursor.getString(0)); put("image", image)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                } finally { bitmap.recycle() }
            }
        }
        db.execSQL("DROP TABLE legacy_merchant_icons")
    }

    private fun createCaptureImages(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE capture_images (record_id INTEGER PRIMARY KEY NOT NULL, image BLOB)")
    }

    private fun createAccountsAndCategories(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE accounts (
            id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE,
            name TEXT NOT NULL, description TEXT NOT NULL, amount INTEGER NOT NULL CHECK(amount >= 0),
            kind TEXT NOT NULL, type TEXT NOT NULL CHECK(type IN ('ASSET', 'LIABILITY')))""")
        CategoryState.create(db)
        db.execSQL("""CREATE TABLE custom_categories (
            name TEXT NOT NULL, direction TEXT NOT NULL CHECK(direction IN ('EXPENSE', 'INCOME')),
            parent TEXT,
            PRIMARY KEY(direction, name))""")
    }

    fun hasCaptureEvent(key:String):Boolean=readableDatabase.rawQuery("SELECT 1 FROM capture_events WHERE event_key=?",arrayOf(key)).use { it.moveToFirst() }

    @Synchronized fun rememberCaptureEvent(key:String) {
        writableDatabase.insertWithOnConflict("capture_events",null,ContentValues().apply {
            put("event_key",key);put("received_at",System.currentTimeMillis())
        },SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized
    fun ingest(capture: Capture, bill: ParsedBill, eventKey: String? = null, screenshot: ByteArray? = null, merchantIcon: ByteArray? = null, requireReview: Boolean = false, defaultCategory: String? = null): IngestResult {
        return ingestNormalized(capture, bill, eventKey, screenshot, merchantIcon, requireReview, defaultCategory)
    }

    private fun ingestNormalized(capture: Capture, bill: ParsedBill, eventKey: String? = null, screenshot: ByteArray? = null, merchantIcon: ByteArray? = null, requireReview: Boolean = false, defaultCategory: String? = null): IngestResult {
        require(screenshot == null || screenshot.isNotEmpty() && screenshot.size <= 5 * 1024 * 1024) { "Invalid screenshot size" }
        require(merchantIcon == null || merchantIcon.isNotEmpty() && merchantIcon.size <= 128 * 1024) { "Invalid icon size" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val incomingIdentities=TransactionIdentities.from(capture,bill)
            val primaryIssuerConflict=primaryIssuerConflictsWithCapture(capture,bill)
            val recentlyDeleted=db.rawQuery("SELECT r.* FROM records r JOIN record_deletions d ON d.record_id=r.id",null).use { c->
                buildList { while(c.moveToNext())add(read(c)) }
            }.any { old ->
                old.bill.amountCents==bill.amountCents && old.bill.direction==bill.direction &&
                    (old.identities.any { it in incomingIdentities } ||
                        old.capture.origin==capture.origin && old.capture.text.filterNot(Char::isWhitespace)==capture.text.filterNot(Char::isWhitespace))
            }
            if(recentlyDeleted) { db.setTransactionSuccessful();return IngestResult.Skipped("账单已删除") }
            if (eventKey != null) {
                val replay = db.rawQuery("SELECT 1 FROM capture_events WHERE event_key = ?", arrayOf(eventKey)).use { it.moveToFirst() }
                if (replay) { db.setTransactionSuccessful(); return IngestResult.DuplicateSkipped }
                db.insertOrThrow("capture_events", null, ContentValues().apply {
                    put("event_key", eventKey); put("received_at", capture.receivedAt)
                })
                db.delete("capture_events", "received_at < ?", arrayOf((capture.receivedAt - 7 * 86_400_000L).toString()))
            }
            val imported = requireReview && capture.isImportedImage()
            if (matchingImageReview(capture, bill, screenshot, imported) != null) {
                db.setTransactionSuccessful()
                return IngestResult.DuplicateSkipped
            }
            if (!requireReview && hasPendingImagePayment(capture, bill)) {
                db.setTransactionSuccessful()
                return IngestResult.Skipped("同一笔交易有截图待确认，请先核对")
            }
            if (bill.refund != null) {
                val result = ingestRefund(db, capture, bill, screenshot, requireReview, merchantIcon)
                db.setTransactionSuccessful()
                return result
            }
            val identified=if(!requireReview && bill.reliable)identityMatch(db,capture,bill) else null
            if(identified!=null) {
                val enriched=identified.identities!=get(identified.id)?.identities
                persistIdentities(db,identified.id,identified.identities)
                val supplemented=appendPaymentScreenshot(db,identified,capture,screenshot)
                val presented=enrichPaymentPresentation(db,identified,capture,bill,merchantIcon)
                db.setTransactionSuccessful()
                return if(supplemented || enriched || presented!=identified) IngestResult.Saved(presented,supplemented=supplemented)
                    else IngestResult.DuplicateSkipped
            }
            val automatic = if(!requireReview) uniqueAutomaticPayment(capture,bill) else null
            if(automatic!=null) {
                val completed=completePaymentIdentity(db,automatic,bill)
                val supplemented=appendPaymentScreenshot(db,completed,capture,screenshot)
                linkMerchantIcon(db,completed.id,completed.bill.merchant,merchantIcon)
                db.setTransactionSuccessful()
                return IngestResult.Saved(completed,supplemented=supplemented)
            }
            val repeated=if(!requireReview && eventKey==null)uniqueRepeatedPayment(capture,bill) else null
            if(repeated!=null) {
                val supplemented=appendPaymentScreenshot(db,repeated,capture,screenshot)
                linkMerchantIcon(db,repeated.id,repeated.bill.merchant,merchantIcon)
                db.setTransactionSuccessful()
                return IngestResult.Saved(repeated,supplemented=supplemented)
            }
            // Reopening the original payment must never undo a later refund or add another expense.
            val refundedOriginals = if(bill.direction==Direction.EXPENSE && !primaryIssuerConflict)query(
                "state='POSTED' AND refund_provider IS NOT NULL AND refund_original=?",
                arrayOf(bill.amountCents?.toString() ?: "")).filter {
                    it.state == RecordState.POSTED && it.bill.refund != null &&
                        paymentProvider(it.capture) == paymentProvider(capture) &&
                        paymentProvider(capture) != null && it.bill.refund!!.originalAmountCents == bill.amountCents
                } else emptyList()
            val refundedOriginal = refundedOriginals.singleOrNull { old ->
                    (!bill.transactionId.isNullOrBlank() && old.bill.transactionId==bill.transactionId) ||
                        (screenshot!=null && screenshots.matches(imageOwner(old.id),screenshot) &&
                            (bill.transactionId.isNullOrBlank() || old.bill.transactionId.isNullOrBlank() || old.bill.transactionId==bill.transactionId))
                }
            if (refundedOriginal != null) {
                val supplemented = !imported && bill.reliable && appendPaymentScreenshot(db, refundedOriginal, capture, screenshot)
                db.setTransactionSuccessful()
                return if (supplemented) IngestResult.Saved(refundedOriginal, supplemented=true) else IngestResult.DuplicateSkipped
            }
            // Without a transaction ID an equal amount/name/time is only a candidate: a new purchase
            // can look the same. Keep it outside totals until the user decides which payment it is.
            val nearbyRefunds = refundedOriginals.filter { old ->
                (bill.transactionId.isNullOrBlank() || old.bill.transactionId.isNullOrBlank()) &&
                    bill.timeExplicit && old.bill.timeExplicit && kotlin.math.abs(bill.occurredAt-old.bill.occurredAt)<=120_000
            }
            val merchant = MerchantNames.key(bill.merchant)
            val refundedPaymentCandidates = nearbyRefunds.filter { merchant != null && MerchantNames.key(it.bill.merchant) == merchant }
            val refundedPaymentCandidate=refundedPaymentCandidates.firstOrNull()
            val nearRecords = db.query("records", null,
                "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id) AND amount=? AND COALESCE(direction,'')=? AND (transaction_id = ? OR occurred_at BETWEEN ? AND ? OR received_at BETWEEN ? AND ?)",
                arrayOf(bill.amountCents?.toString() ?: "",bill.direction?.name ?: "",bill.transactionId ?: "", (bill.occurredAt - 120_000).toString(),
                    (bill.occurredAt + 120_000).toString(), (capture.receivedAt - 120_000).toString(),
                    (capture.receivedAt + 120_000).toString()), null, null, "id DESC")
                .use { cursor -> buildList { while (cursor.moveToNext()) {
                    val old=read(cursor)
                    if(!(primaryIssuerConflict && old.bill.transactionId==bill.transactionId) &&
                        old.identities.none { oldId->incomingIdentities.any { it.scope==oldId.scope && it.value!=oldId.value } })add(old)
                } } }
            val near = nearRecords.map { it.existing() }
            val detected = DuplicateDetector.find(capture, bill, near)
            val identityOwners=incomingIdentities.flatMap { identity->db.rawQuery("SELECT record_id FROM record_identities WHERE scope=? AND value=?",arrayOf(identity.scope,identity.value))
                .use { c->buildList { while(c.moveToNext())add(c.getLong(0)) } } }.distinct()
            // A shared alias with conflicting other issuer IDs is ambiguous, even when
            // the old single-ID detector could otherwise choose the first row.
            val duplicate=if(detected is Duplicate.Exact && identityOwners.size>1)Duplicate.Possible(detected.id) else detected
            if (duplicate is Duplicate.Exact) {
                val previous = requireNotNull(get(duplicate.id))
                if (imported || previous.isImageReview()) {
                    db.setTransactionSuccessful()
                    return IngestResult.DuplicateSkipped
                }
                val promoted=previous.state==RecordState.REVIEW && !previous.requiresDuplicateConfirmation && previous.bill.refund==null &&
                    previous.capture.source in setOf(Source.OCR,Source.IMAGE) && !requireReview && bill.reliable
                val promotion = if (promoted) automaticCategory(bill, defaultCategory) else null
                val original=if(promotion != null)previous.copy(bill=promotion.bill,state=RecordState.POSTED,reason=bill.reason,duplicateId=null)
                    else enrichPaymentPresentation(db,previous,capture,bill,merchantIcon)
                if(promoted)check(db.update("records",values(original),"id=?",arrayOf(original.id.toString()))==1)
                if(promoted)AccountPostings.synchronize(db,original.id,assignDefault=true)
                if (promotion != null) {
                    MerchantKnowledge.rekey(db, original.uid, original.bill.merchant)
                    MerchantKnowledge.promoteLocal(db, original.uid, promotion.learnable)
                }
                if(promoted)linkMerchantIcon(db,original.id,original.bill.merchant,merchantIcon)
                // 草稿转正也是一种自动入账，低权重记下商户分类。
                if(promoted)original.bill.direction?.let { direction ->
                    MerchantProfiles.learn(db,original.bill.merchant,direction,original.bill.category, recordUid = original.uid)
                }
                persistIdentities(db,original.id,(original.identities+incomingIdentities).distinct())
                val supplemented = bill.reliable && appendPaymentScreenshot(db, original, capture, screenshot)
                db.setTransactionSuccessful()
                return if (supplemented || promoted || original!=previous) IngestResult.Saved(requireNotNull(get(original.id)), supplemented=supplemented) else IngestResult.DuplicateSkipped
            }
            val automaticCandidates=automaticPaymentCandidates(capture,bill)
            val automaticCandidate=automaticCandidates.firstOrNull { isAutomaticPayment(it) }
            val possible = duplicate as? Duplicate.Possible ?: refundedPaymentCandidate?.let { Duplicate.Possible(it.id) }
                ?: automaticCandidate?.let { Duplicate.Possible(it.id) }
            // 缺少可信商户时只保留核对原因，不能用最近一笔的主键补单号、补图或在启动时合并。
            val weakRefund = nearbyRefunds.any { old ->
                (merchant == null || MerchantNames.key(old.bill.merchant) == null) && !identitiesConflict(old, capture, bill)
            }
            val reviewOnly = weakRefund || nearRecords.any { weakPaymentMatch(it, capture, bill, merchant) }
            // An explicit shake is enrichment once duplicate evidence is found. It
            // must not turn the same payment into another review draft or debit.
            if(!reviewOnly && possible!=null && capture.source==Source.OCR && eventKey==null && screenshot!=null && !requireReview && bill.reliable) {
                // Approximate live-capture times may only be completed by uniqueAutomaticPayment.
                val candidates=(nearRecords.filter { DuplicateDetector.find(capture,bill,listOf(it.existing()))!=Duplicate.None }+refundedPaymentCandidates)
                    .distinctBy { it.id }.filter { it.state==RecordState.POSTED && !identitiesConflict(it,capture,bill) &&
                        merchant != null && MerchantNames.key(it.bill.merchant) != null &&
                        paymentProvider(it.capture)==paymentProvider(capture) && paymentProvider(capture)!=null &&
                        (bill.transactionId.isNullOrBlank() || it.bill.transactionId.isNullOrBlank() || bill.transactionId==it.bill.transactionId) }
                    .sortedBy { kotlin.math.abs(it.bill.occurredAt-bill.occurredAt) }
                if(candidates.isEmpty() && automaticCandidates.size>1) {
                    db.setTransactionSuccessful();return IngestResult.Skipped("已有多笔相近账单，未新增，请打开原账单补图")
                }
                if(candidates.isNotEmpty()) {
                val first=candidates.firstOrNull()
                val target=first?.takeIf { candidates.size==1 ||
                    kotlin.math.abs(it.bill.occurredAt-bill.occurredAt)<kotlin.math.abs(candidates[1].bill.occurredAt-bill.occurredAt) }
                if(target==null) { db.setTransactionSuccessful();return IngestResult.Skipped("已有多笔相近账单，未新增，请打开原账单补图") }
                // A later distinct payment must be distinguishable from this supplemented one.
                if(target.bill.transactionId.isNullOrBlank() && !bill.transactionId.isNullOrBlank())
                    check(db.update("records",ContentValues().apply { put("transaction_id",bill.transactionId) },"id=?",arrayOf(target.id.toString()))==1)
                persistIdentities(db,target.id,(target.identities+incomingIdentities).distinct())
                val supplemented=appendPaymentScreenshot(db,target,capture,screenshot)
                if(MerchantNames.key(target.bill.merchant)==MerchantNames.key(bill.merchant))linkMerchantIcon(db,target.id,target.bill.merchant,merchantIcon)
                db.setTransactionSuccessful()
                return IngestResult.Saved(requireNotNull(get(target.id)),supplemented=supplemented)
                }
            }
            val detail = if(refundedPaymentCandidate!=null || weakRefund) REFUNDED_PAYMENT_REASON
                else if (possible != null || reviewOnly) DUPLICATE_REASON else bill.reason
            val reason = reviewReason(imported && capture.origin == "image", detail)
            val state = if (!requireReview && bill.reliable && bill.amountCents != null && bill.direction != null && possible == null && !reviewOnly)
                RecordState.POSTED else RecordState.REVIEW
            // 只在新增识别账单时统一渠道兜底，保留上游去重、退款和入账判定的原始证据。
            val incoming = if ((capture.source == Source.OCR || capture.source == Source.IMAGE) &&
                capture.origin.substringAfter(':') == PaymentApps.ALIPAY && isChannelPlaceholder(bill.merchant)) {
                bill.copy(merchant = merchantFallback(capture.origin, bill.direction))
            } else bill
            val decision = automaticCategory(incoming, defaultCategory.takeIf { state == RecordState.POSTED })
            val classified = decision.bill
            val record = LedgerRecord(capture = capture, bill = classified.copy(reason = reason),
                state = state,
                reason = reason,
                duplicateId = if (reviewOnly) null else possible?.id)
            val id = MerchantKnowledge.insert(db, record, values(record), eligible = state == RecordState.POSTED && decision.learnable)
            AccountPostings.synchronize(db,id,assignDefault=true)
            persistIdentities(db,id,identities(record))
            if (screenshot != null) {
                screenshots.put(imageOwner(id), screenshot, capture.receivedAt, "HISTORY")
                db.insertOrThrow("capture_images", null, ContentValues().apply { put("record_id", id) })
            }
            insertHistory(db, id, RecordCaptureHistory(1,capture.receivedAt,"payment",bill.amountCents,0,capture.text,screenshot != null))
            linkMerchantIcon(db, id, bill.merchant, merchantIcon)
            // 自动入账也喂商户档案：只写低权重 auto，兜底分类和用户档案由 learn() 自行跳过。
            if (state == RecordState.POSTED) classified.direction?.let { direction ->
                MerchantProfiles.learn(db, classified.merchant, direction, classified.category, recordUid = record.uid)
            }
            db.setTransactionSuccessful()
            return IngestResult.Saved(requireNotNull(get(id)))
        } finally { db.endTransaction() }
    }

    /** 候选已按金额、方向及标识冲突筛过。接收时间只用于同页重扫，详情按付款时间核对。 */
    private fun weakPaymentMatch(old: LedgerRecord, capture: Capture, bill: ParsedBill, merchant: String?): Boolean {
        // 退款记录的 amount 是净额，原付款由 nearbyRefunds 按原额核对。
        if (old.state != RecordState.POSTED || old.bill.refund != null ||
            capture.source !in setOf(Source.OCR, Source.IMAGE) ||
            !bill.transactionId.isNullOrBlank() && !old.bill.transactionId.isNullOrBlank() ||
            merchant != null && MerchantNames.key(old.bill.merchant) != null) return false
        val provider = paymentProvider(capture)
        if (provider != null && paymentProvider(old.capture) != provider) return false
        if (provider == null && old.capture.origin != capture.origin) return false
        if (provider != null && bill.timeExplicit && (old.bill.timeExplicit || isAutomaticPayment(old)) &&
            kotlin.math.abs(bill.occurredAt - old.bill.occurredAt) <= 120_000) return true
        return old.capture.source in setOf(Source.OCR, Source.IMAGE) &&
            !bill.reason.startsWith("已识别即时支付成功页") && capture.text.isNotBlank() &&
            kotlin.math.abs(capture.receivedAt - old.capture.receivedAt) <= 120_000 &&
            old.capture.text.filterNot(Char::isWhitespace) == capture.text.filterNot(Char::isWhitespace)
    }

    /** Without an identifier only the identical captured payload can supplement a payment.
     * Merchant/amount/minute alone can describe two genuine purchases. */
    private fun uniqueRepeatedPayment(capture:Capture,bill:ParsedBill):LedgerRecord? {
        if(!bill.reliable || bill.refund!=null || bill.reason.startsWith("已识别即时支付成功页") || capture.source !in setOf(Source.OCR,Source.IMAGE) ||
            bill.amountCents==null || bill.direction==null)return null
        val merchant=MerchantNames.key(bill.merchant)?:return null
        val provider=paymentProvider(capture)
        return query("state='POSTED' AND refund_provider IS NULL AND source IN ('OCR','IMAGE') AND amount=? AND direction=? AND received_at BETWEEN ? AND ?",
            arrayOf(bill.amountCents.toString(),bill.direction!!.name,(capture.receivedAt-120_000).toString(),(capture.receivedAt+120_000).toString())).filter { old ->
            val sameChannel=if(provider!=null)paymentProvider(old.capture)==provider else old.capture.origin==capture.origin
            val noConflictingId=bill.transactionId.isNullOrBlank() || old.bill.transactionId.isNullOrBlank() || bill.transactionId==old.bill.transactionId
            val sameTime=old.capture.text.filterNot(Char::isWhitespace)==capture.text.filterNot(Char::isWhitespace) &&
                kotlin.math.abs(capture.receivedAt-old.capture.receivedAt)<=120_000
            old.state==RecordState.POSTED && old.bill.refund==null && old.capture.source in setOf(Source.OCR,Source.IMAGE) && sameChannel && noConflictingId && !identitiesConflict(old,capture,bill) &&
                (bill.transactionId.isNullOrBlank() || old.bill.transactionId.isNullOrBlank()) &&
                old.bill.amountCents==bill.amountCents && old.bill.direction==bill.direction &&
                MerchantNames.key(old.bill.merchant)==merchant && sameTime
        }.singleOrNull()
    }

    /** Upgrade only earlier linked duplicate drafts, retaining all evidence on the posted payment. */
    @Synchronized fun reconcilePendingDuplicates():Map<Long,Long> {
        val merged=mutableMapOf<Long,Long>()
        // Older shopping captures did not populate order IDs. Recover only explicit
        // labelled identity from stored OCR; never infer identity from amount/name.
        val db=writableDatabase
        // A narrow projection also handles Unicode-blank legacy IDs exactly as Kotlin
        // does, without decoding OCR text for the already-identified history.
        val unidentified=db.rawQuery("SELECT id,transaction_id FROM records WHERE source IN ('OCR','IMAGE') AND refund_provider IS NULL "+
            "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id)",null).use { c ->
            buildList { while(c.moveToNext())if(c.isNull(1) || c.getString(1).isBlank())add(c.getLong(0)) }
        }
        for(recordId in unidentified) {
            val record=get(recordId)?:continue
            if (record.isImageReview()) continue
            // 追加迁移来的旧证据只是历史原文，不能当作本机识别的正式依据。
            val texts=(listOf(record.capture.text)+captureHistory(record.id).filter { isFormalCaptureHistory(it.kind) }.map { it.rawText }).distinct()
            val id=texts.mapNotNull { raw -> LocalOcrBillParser.transactionId(raw.lines().map { LocalOcrLine(it) }) }.distinct().singleOrNull()?:continue
            db.update("records",ContentValues().apply { put("transaction_id",id) },"id=?",arrayOf(record.id.toString()))
            persistIdentities(db,record.id,(record.identities+TransactionIdentities.from(record.capture,record.bill.copy(transactionId=id))).distinct())
        }
        // Only IDs repeated with the same financial fields can belong to a duplicate group.
        // Scope, conflicting identities and user-note checks remain in Kotlin below.
        val groups=query("state='POSTED' AND refund_provider IS NULL AND source IN ('OCR','IMAGE') AND transaction_id IN ("+
            "SELECT transaction_id FROM records WHERE state='POSTED' AND refund_provider IS NULL AND source IN ('OCR','IMAGE') "+
            "AND amount IS NOT NULL AND direction IS NOT NULL AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id) "+
            "GROUP BY transaction_id,amount,direction HAVING COUNT(*)>1)",null).filter { it.state==RecordState.POSTED && it.bill.refund==null &&
            !primaryIssuerConflictsWithCapture(it.capture,it.bill) &&
            it.capture.source in setOf(Source.OCR,Source.IMAGE) && !it.bill.transactionId.isNullOrBlank() &&
            it.bill.amountCents!=null && it.bill.direction!=null && DuplicateDetector.identityScope(it.capture)!=null }
            .groupBy { listOf(DuplicateDetector.identityScope(it.capture),it.bill.transactionId,it.bill.amountCents,it.bill.direction) }
        for(copies in groups.values.filter { it.size>1 }) {
            val ordered=copies.sortedWith(compareBy<LedgerRecord> { it.capture.receivedAt }.thenBy { it.id })
            val original=ordered.first()
            for(copy in ordered.drop(1)) {
                // Conflicting user notes require an explicit edit; don't discard one.
                val current=get(original.id)?:continue
                if(current.note.isNotBlank() && copy.note.isNotBlank() && current.note!=copy.note)continue
                db.beginTransaction()
                try {
                    val all=captureHistory(copy.id)
                    val entries=all.filter { isFormalCaptureHistory(it.kind) }
                    if(all.isEmpty())appendPaymentScreenshot(db,current,copy.capture,screenshot(copy.id))
                    else entries.forEach { entry -> appendPaymentScreenshot(db,current,copy.capture.copy(text=entry.rawText,receivedAt=entry.at),historyScreenshot(copy.id,entry.sequence)) }
                    if(current.note.isBlank() && copy.note.isNotBlank())db.update("records",ContentValues().apply { put("note",copy.note) },"id=?",arrayOf(current.id.toString()))
                    if(MerchantNames.key(current.bill.merchant)==MerchantNames.key(copy.bill.merchant))linkMerchantIcon(db,current.id,current.bill.merchant,merchantIcon(copy.id))
                    delete(copy.id);merged[copy.id]=current.id
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }
        for(pending in query("state='REVIEW' AND duplicate_id IS NOT NULL AND reason LIKE '疑似与已有账单重复%'",null)) {
            if (pending.isImageReview()) continue
            val original=uniqueRepeatedPayment(pending.capture,pending.bill)?:continue
            val db=writableDatabase;db.beginTransaction()
            try {
                val all=captureHistory(pending.id)
                val entries=all.filter { isFormalCaptureHistory(it.kind) }
                if(all.isEmpty())appendPaymentScreenshot(db,original,pending.capture,screenshot(pending.id))
                else entries.forEach { entry -> appendPaymentScreenshot(db,original,pending.capture.copy(text=entry.rawText,receivedAt=entry.at),historyScreenshot(pending.id,entry.sequence)) }
                linkMerchantIcon(db,original.id,original.bill.merchant,merchantIcon(pending.id))
                delete(pending.id);merged[pending.id]=original.id
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return merged
    }

    @Synchronized fun repairMerchantLabel(id:Long,recognized:ParsedBill,icon:ByteArray?):Boolean {
        val old=get(id)?:return false
        if(old.capture.source !in setOf(Source.OCR,Source.IMAGE) || !LocalOcrBillParser.isMerchantInterfaceText(old.bill.merchant) ||
            !recognized.reliable || recognized.amountCents!=old.bill.amountCents || recognized.direction!=old.bill.direction ||
            LocalOcrBillParser.isMerchantInterfaceText(recognized.merchant) || MerchantNames.key(recognized.merchant)==null)return false
        if(old.bill.merchant !in setOf("全称","名称") && old.capture.text.lineSequence().none {
            it.filterNot(Char::isWhitespace)==old.bill.merchant.filterNot(Char::isWhitespace)
        })return false
        val db=writableDatabase;db.beginTransaction()
        try {
            db.update("records",ContentValues().apply { put("merchant",recognized.merchant) },"id=?",arrayOf(id.toString()))
            val previousKey=iconKey(db,id)
            MerchantKnowledge.rekey(db, old.uid, recognized.merchant)
            linkMerchantIcon(db,id,recognized.merchant,icon);pruneIcon(db,previousKey);db.setTransactionSuccessful();return true
        } finally { db.endTransaction() }
    }

    fun merchantLabelRepairCandidates():List<LedgerRecord> = query("source IN ('OCR','IMAGE') AND " +
        "(merchant IN ('全称','名称') OR merchant LIKE '%门店%' OR merchant LIKE '%人喜欢%' OR merchant LIKE '%人收藏%' OR merchant LIKE '%人关注%')",null)
        .filter { LocalOcrBillParser.isMerchantInterfaceText(it.bill.merchant) }

    @Synchronized fun discardStandaloneRefundReceipts():List<Long> = readableDatabase.rawQuery(
        "SELECT id,raw_text FROM records WHERE source IN ('OCR','IMAGE') AND refund_provider IS NULL "+
            "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id) ORDER BY occurred_at DESC,id DESC",null).use { c ->
        buildList { while(c.moveToNext())if(StandaloneRefundReceipt.matches(c.getString(1)))add(c.getLong(0)) }
    }.also { ids -> ids.forEach(::delete) }

    /** Withdraw only untouched machine drafts that the recognition gate now rejects. */
    @Synchronized fun discardRejectedDrafts():Map<Long,String> = query("state='REVIEW' AND source IN ('OCR','IMAGE')",null).filter {
        it.state==RecordState.REVIEW && it.note.isBlank() &&
            it.capture.source in setOf(Source.OCR,Source.IMAGE)
    }.mapNotNull { record -> TransactionRejection.reason(record.capture.text)?.let { record.id to it } }
        .toMap().also { drafts -> drafts.keys.forEach(::delete) }

    fun saveEdited(record: LedgerRecord, selectedAccountUid: String? = null, accountSelectionSpecified: Boolean = false,
                   intent: ChoiceIntent? = null): LedgerRecord = saveWithRequest(record, selectedAccountUid,
        accountSelectionSpecified, intent, intent?.editRequest(record, selectedAccountUid, accountSelectionSpecified))

    internal fun savedRequest(request: SaveRequest): Pair<Long, String>? = MerchantChoiceStore.previous(readableDatabase, request)

    @Synchronized
    internal fun saveWithRequest(record: LedgerRecord, selectedAccountUid: String?, accountSelectionSpecified: Boolean,
                                 intent: ChoiceIntent?, request: SaveRequest?, taskId: Long = 0,
                                 categoryOnce: Boolean = false): LedgerRecord {
        val db = writableDatabase
        db.beginTransaction()
        try {
            require(intent == null || request != null)
            require(taskId == 0L || taskId > 0 && record.id == 0L) { "补录只能新增账单" }
            request?.let { MerchantChoiceStore.previous(db, it) }?.let { (id, uid) ->
                val saved = requireNotNull(get(id)?.takeIf { it.uid == uid }) { "账单已不存在" }
                db.setTransactionSuccessful()
                return saved
            }
            BillTags.validate(record.tags)
            require(BillTags.LEGACY_REIMBURSEMENT !in record.tags) { "请使用是否报销属性，不要创建报销标签" }
            val amount = record.bill.amountCents
            val previous = if (record.id == 0L) null else checkNotNull(get(record.id)) { "账单已不存在，请刷新后重试" }
            if (request != null) {
                require(request.recordUid == previous?.uid && request.expectedRev == (previous?.revision ?: 0L)) { "账单已变更，请重新打开" }
                require(previous == null || previous.state == RecordState.POSTED || previous.state == RecordState.REVIEW) { "账单不可编辑" }
            }
            val direction = requireNotNull(record.bill.direction) { "请选择收入或支出" }
            require(!categoryOnce || previous?.state == RecordState.POSTED) { "仅已入账账单可单次调整分类" }
            val changedCategory = previous?.bill?.category != record.bill.category || previous.bill.direction != direction
            if (previous?.state == RecordState.REVIEW || intent != null || request != null && changedCategory) {
                require(record.bill.category in categoryNames(direction)) { "分类已变更，请重新选择" }
            }
            if (intent != null) {
                val origin = when (previous?.state) {
                    null -> ChoiceOrigin.MANUAL
                    RecordState.REVIEW -> ChoiceOrigin.REVIEW
                    else -> ChoiceOrigin.EDIT
                }
                require(intent.origin == origin && request?.opId == intent.opId) { "请重新确认分类" }
                intent.validate(previous?.uid, previous?.revision ?: 0L, direction, record.bill.category)
            }
            require(previous == null || previous.uid == record.uid) { "账单标识不能修改" }
            require(previous==null && record.accountUid==null || previous!=null && record.accountUid==previous.accountUid) { "请通过账户选择更改关联" }
            require(record.bill.refund == null || record.id != 0L && previous?.state == RecordState.POSTED) { "请通过关联原账单确认退款" }
            require(amount != null && (amount > 0 || amount == 0L && validRefundSummary(record.bill))) { "请输入有效金额" }
            require(record.bill.refund == null || validRefundSummary(record.bill)) { "退款账单金额必须等于原付金额减累计退款" }
            if (record.id != 0L) {
                require(previous?.bill?.refund == null || record.bill.refund == previous.bill.refund && amount == previous.bill.amountCents) { "退款账单请保留实付金额" }
            }
            require(amount <= Money.MAX_CENTS) { "金额过大" }
            // 旧渠道标注只读兼容，确认与编辑均不得创建或修改它，也不参与账户路由。
            val userProvider=previous?.userProvider
            // Category/note edits must not erase the native success-page provenance used by later details.
            val provenance=previous?.takeIf { isAutomaticPayment(it) && it.bill.amountCents==record.bill.amountCents &&
                it.bill.direction==record.bill.direction && it.bill.merchant==record.bill.merchant &&
                it.bill.occurredAt==record.bill.occurredAt && it.bill.timeExplicit==record.bill.timeExplicit }?.reason.orEmpty()
            // 先校验表单原分类仍可用，再按最终商户重读偏好。主动确认的选择优先。
            val bill = if (previous?.state == RecordState.REVIEW && intent == null) {
                automaticCategory(record.bill, null).bill
            } else record.bill
            val posted = record.copy(userProvider=userProvider,accountEffect=previous?.accountEffect ?: 0,identities=previous?.identities ?: record.identities,bill = bill.copy(reliable = true, reason = provenance),
                state = RecordState.POSTED, reason = provenance, duplicateId = null)
            val previousKey = if (record.id == 0L) null else iconKey(db, record.id)
            val fields = values(posted)
            if (posted.capture.source == Source.MANUAL) {
                val eligible = if (previous != null && previous.bill.merchant.trim() == bill.merchant.trim()) {
                    previous.manualMerchantEligible
                } else MerchantNames.key(bill.merchant) != null
                fields.put("manual_merchant", if (eligible) 1 else 0)
            }
            val id = if (record.id == 0L) {
                MerchantKnowledge.insert(db, posted, fields, eligible = record.state != RecordState.REVIEW || intent != null)
            } else {
                check(previous!=null && db.update("records", fields,
                    "id = ? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id)", arrayOf(record.id.toString())) == 1) { "账单已被删除" }
                if (previous.state == RecordState.REVIEW) MerchantKnowledge.promoteLocal(db, posted.uid, intent != null)
                record.id
            }
            if(accountSelectionSpecified)AccountPostings.select(db,id,selectedAccountUid)
            else AccountPostings.synchronize(db,id,assignDefault=previous==null || previous.state!=RecordState.POSTED)
            persistIdentities(db,id,identities(posted))
            if (record.id == 0L) insertHistory(db,id,RecordCaptureHistory(1,record.capture.receivedAt,"payment",amount,0,record.capture.text,false))
            db.delete("merchant_icons", "record_id = ?", arrayOf(id.toString()))
            if (previous != null && previous.bill.merchant != bill.merchant) MerchantKnowledge.rekey(db, posted.uid, bill.merchant)
            linkMerchantIcon(db, id, posted.bill.merchant, null)
            pruneIcon(db, previousKey)
            ReimbursementStore.validateStoredRelationships(db)
            val saved = requireNotNull(get(id))
            if (taskId > 0) bindTask(db, taskId, saved)
            if (categoryOnce && intent == null) MerchantKnowledge.promoteLocal(db, saved.uid, false)
            if (request != null) {
                MerchantChoiceStore.rememberSave(db, saved, request)
                if (intent != null) {
                    val changed = previous?.bill?.category != saved.bill.category || previous.bill.direction != saved.bill.direction
                    MerchantChoiceStore.applyChoice(db, saved, intent, request, changed, categoryOnce)
                }
            }
            db.setTransactionSuccessful()
            return saved
        } finally { db.endTransaction() }
    }

    /** Tag changes preserve category, financial fields and any other bill tags. */
    @Synchronized fun setTag(id:Long,uid:String,tag:String,enabled:Boolean):LedgerRecord {
        BillTags.validate(listOf(tag))
        require(tag!=BillTags.LEGACY_REIMBURSEMENT) { "请使用是否报销属性" }
        val record=requireNotNull(get(id)) { "账单已不存在" }
        require(record.uid==uid && record.state==RecordState.POSTED) { "账单已变更，请重新打开" }
        val tags=if(enabled)(record.tags+tag).distinct() else record.tags-tag
        check(writableDatabase.update("records",ContentValues().apply { put("tags",BillTags.toStorage(tags)) },
            "id=? AND uid=?",arrayOf(id.toString(),uid))==1)
        return requireNotNull(get(id))
    }

    /** Independent metadata: category, amounts, refund history and custom labels stay unchanged. */
    @Synchronized fun setRequiresReimbursement(id:Long,uid:String,enabled:Boolean):LedgerRecord {
        val record=requireNotNull(get(id)) { "账单已不存在" }
        require(record.uid==uid && record.state==RecordState.POSTED) { "账单已变更，请重新打开" }
        check(writableDatabase.update("records",ContentValues().apply { put("requires_reimbursement",if(enabled)1 else 0) },
            "id=? AND uid=? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id)",arrayOf(id.toString(),uid))==1)
        return requireNotNull(get(id))
    }

    fun get(id: Long): LedgerRecord? = readableDatabase.query("records", null, "id = ? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id)",
        arrayOf(id.toString()), null, null, null).use { if (it.moveToFirst()) read(it) else null }

    fun captureHistory(recordId: Long): List<RecordCaptureHistory> = readableDatabase.query("capture_history", null,
        "record_id=?",arrayOf(recordId.toString()),null,null,"sequence ASC").use { c -> buildList {
        while(c.moveToNext()) {
            fun text(key:String)=c.getString(c.getColumnIndexOrThrow(key))
            fun number(key:String)=c.getLong(c.getColumnIndexOrThrow(key))
            fun optional(key:String):Long?=c.getColumnIndexOrThrow(key).let { if(c.isNull(it))null else c.getLong(it) }
            val sequence=number("sequence").toInt()
            add(RecordCaptureHistory(sequence,number("at"),text("kind"),optional("amount"),number("refunded"),text("raw_text"),
                screenshots.contains(historyOwner(recordId,sequence)),text("refund_mode"),text("refund_id"),optional("refund_amount")))
        }
    } }

    fun historyScreenshot(recordId: Long, sequence: Int): ByteArray? {
        val exists=readableDatabase.rawQuery("SELECT 1 FROM capture_history WHERE record_id=? AND sequence=?",
            arrayOf(recordId.toString(),sequence.toString())).use { it.moveToFirst() }
        if(!exists)return null
        return screenshots.image(historyOwner(recordId,sequence))
    }

    /** Lightweight change tokens; the home screen never needs every OCR transcript. */
    fun historyRevisions(availableOwners: Set<String>,recordIds:Set<Long>?=null): Map<Long,String> = readableDatabase.rawQuery(
        "SELECT record_id,sequence,at FROM capture_history"+idFilter(recordIds)+" ORDER BY record_id,sequence",null).use { cursor ->
        val values=linkedMapOf<Long,LongArray>()
        while(cursor.moveToNext()) {
            val id=cursor.getLong(0);val sequence=cursor.getInt(1)
            val summary=values.getOrPut(id) { longArrayOf(0,0,0,0) }
            summary[0]++;summary[1]=sequence.toLong();summary[2]=maxOf(summary[2],cursor.getLong(2))
            if(historyOwner(id,sequence) in availableOwners)summary[3]++
        }
        values.mapValues { it.value.joinToString(":") }
    }

    private fun idFilter(ids:Set<Long>?,column:String="record_id"):String {
        if(ids==null)return ""
        require(ids.all { it>0 })
        return if(ids.isEmpty())" WHERE 0" else " WHERE $column IN (${ids.joinToString(",")})"
    }

    fun availableScreenshotOwners(recordIds:Set<Long>):Set<String> {
        if(recordIds.isEmpty())return emptySet()
        val owners=recordIds.mapTo(mutableSetOf(),::imageOwner)
        readableDatabase.rawQuery("SELECT record_id,sequence FROM capture_history"+idFilter(recordIds),null).use { c->
            while(c.moveToNext())owners.add(historyOwner(c.getLong(0),c.getInt(1)))
        }
        return screenshots.availableOwners(owners)
    }

    /** Full history for rendering: avoid a separate history and screenshot query for each bill. */
    fun captureHistories(availableOwners: Set<String> = screenshots.availableOwners()): Map<Long,List<RecordCaptureHistory>> =
        readableDatabase.query("capture_history",null,null,null,null,null,"record_id ASC, sequence ASC").use { c ->
            val grouped=linkedMapOf<Long,MutableList<RecordCaptureHistory>>()
            fun text(key:String)=c.getString(c.getColumnIndexOrThrow(key))
            fun number(key:String)=c.getLong(c.getColumnIndexOrThrow(key))
            fun optional(key:String):Long?=c.getColumnIndexOrThrow(key).let { if(c.isNull(it))null else c.getLong(it) }
            while(c.moveToNext()) {
                val id=number("record_id");val sequence=number("sequence").toInt()
                grouped.getOrPut(id) { mutableListOf() }.add(RecordCaptureHistory(sequence,number("at"),text("kind"),
                    optional("amount"),number("refunded"),text("raw_text"),historyOwner(id,sequence) in availableOwners,
                    text("refund_mode"),text("refund_id"),optional("refund_amount")))
            }
            grouped
        }

    private fun insertHistory(db: SQLiteDatabase, id: Long, entry: RecordCaptureHistory) {
        db.insertOrThrow("capture_history",null,ContentValues().apply {
            put("record_id",id);put("sequence",entry.sequence);put("at",entry.at);put("kind",entry.kind)
            put("amount",entry.amountCents);put("refunded",entry.refundedCents);put("raw_text",entry.rawText)
            put("refund_mode",entry.refundMode);put("refund_id",entry.refundId);put("refund_amount",entry.refundAmountCents)
        })
    }

    /** Identity has already been checked by the caller. Evidence cannot change financial fields. */
    private fun appendPaymentScreenshot(db: SQLiteDatabase, original: LedgerRecord, capture: Capture, image: ByteArray?, kind: String = "payment_supplement"): Boolean {
        if (image == null || capture.source !in setOf(Source.OCR, Source.IMAGE)) return false
        val history = captureHistory(original.id)
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        if (screenshots.fingerprint(imageOwner(original.id)) == fingerprint || history.any {
                screenshots.fingerprint(historyOwner(original.id,it.sequence)) == fingerprint
            }) return false
        if (history.isEmpty()) insertHistory(db,original.id,RecordCaptureHistory(1,original.capture.receivedAt,
            "payment",original.bill.amountCents,0,original.capture.text,screenshots.contains(imageOwner(original.id))))
        val sequence = (history.maxOfOrNull { it.sequence } ?: 1) + 1
        val owner = historyOwner(original.id,sequence)
        screenshots.put(owner,image,capture.receivedAt,"HISTORY")
        try {
            insertHistory(db,original.id,RecordCaptureHistory(sequence,capture.receivedAt,kind,
                original.bill.amountCents,original.bill.refund?.refundedCents ?: 0,capture.text,true))
        } catch (error: Throwable) {
            screenshots.release(owner)
            throw error
        }
        return true
    }

    /** Backup restore supplies only newly imported UIDs. Existing evidence is immutable. */
    @Synchronized fun restoreHistory(recordId:Long, entries:List<RestoredCaptureHistory>) =
        restoreHistory(recordId,entries) { it.image }

    /** ZIP restore supplies metadata first and loads at most one attachment for each insertion. */
    @Synchronized fun restoreHistory(recordId:Long, entries:List<RestoredCaptureHistory>,
                                    imageProvider:(RestoredCaptureHistory)->ByteArray?) =
        restoreHistory(recordId, entries, null, imageProvider)

    @Synchronized internal fun restoreHistory(recordId: Long, entries: List<RestoredCaptureHistory>,
                                             migrationOwners: MutableList<String>?,
                                             imageProvider: (RestoredCaptureHistory) -> ByteArray?) {
        val record=requireNotNull(get(recordId)) { "账单已不存在" }
        LedgerBackup.validateHistory(record,entries)
        val db=writableDatabase
        val newImageOwners=mutableListOf<String>()
        db.beginTransaction()
        try {
            val existing=captureHistory(recordId).map { it.sequence }.toSet()
            entries.filter { it.entry.sequence !in existing }.forEach { restored ->
                val image=imageProvider(restored)
                require(image==null || image.isNotEmpty() && image.size<=5*1024*1024)
                image?.let {
                    val owner=historyOwner(recordId,restored.entry.sequence)
                    val exists = screenshots.contains(owner)
                    if (exists && migrationOwners != null) throw LegacyMigration.NonEmpty()
                    if (!exists) {
                        screenshots.put(owner,image,restored.entry.at,"HISTORY")
                        (migrationOwners ?: newImageOwners).add(owner)
                    }
                }
                insertHistory(db,recordId,restored.entry)
                if(restored.entry.sequence==1 && image!=null)db.insertWithOnConflict("capture_images",null,
                    ContentValues().apply { put("record_id",recordId) },SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } catch(error:Throwable) {
            newImageOwners.forEach(screenshots::release)
            throw error
        } finally { db.endTransaction() }
    }

    /** SQL only narrows candidates; provider and conflict checks remain authoritative. */
    private fun paymentIdentityCandidates(state: RecordState, bill: ParsedBill, provider: String?): List<LedgerRecord> {
        val id=bill.transactionId?.takeIf(String::isNotBlank) ?: return emptyList()
        if (provider == null) return emptyList()
        return query("state=? AND (transaction_id=? OR EXISTS(SELECT 1 FROM record_identities i "+
            "WHERE i.record_id=records.id AND i.scope=? AND i.value=?))",arrayOf(state.name,id,provider,id))
    }

    private fun postedRefundIdentityCandidates(bill: ParsedBill) =
        paymentIdentityCandidates(RecordState.POSTED, bill, bill.refund?.provider)

    private fun hasPendingImagePayment(capture: Capture, bill: ParsedBill): Boolean {
        val provider = bill.refund?.provider ?: paymentProvider(capture) ?: return false
        val pending = paymentIdentityCandidates(RecordState.REVIEW, bill, provider)
        if (bill.refund != null) return pending.any { it.blocksAutomaticRefund(bill) }
        // 退款截图先到，原支付识别后到也不能单独生成支出。
        return pending.any { old -> old.isImageReview() && old.bill.refund?.provider == provider &&
            (old.bill.transactionId == bill.transactionId || old.identities.any { it.scope == provider && it.value == bill.transactionId }) }
    }

    private fun refundAmountCandidates(bill:ParsedBill):List<LedgerRecord> {
        val refund=bill.refund ?: return emptyList()
        // selectionArgs are strings; CASE has no column affinity, so compare an integer parameter.
        return query("state='POSTED' AND direction='EXPENSE' AND "+
            "(CASE WHEN refund_provider IS NULL THEN amount ELSE refund_original END)=CAST(? AS INTEGER) AND "+
            "(occurred_at BETWEEN ? AND ? OR transaction_id=? OR EXISTS(SELECT 1 FROM record_identities i "+
            "WHERE i.record_id=records.id AND i.scope=? AND i.value=?))",
            arrayOf(refund.originalAmountCents.toString(),(bill.occurredAt-120_000).toString(),(bill.occurredAt+120_000).toString(),
                bill.transactionId ?: "",refund.provider,bill.transactionId ?: ""))
    }

    private fun compatibleRefund(original:LedgerRecord, incoming:ParsedBill):Boolean {
        val refund=incoming.refund ?: return false
        return original.state==RecordState.POSTED && original.bill.direction==Direction.EXPENSE &&
            (paymentProvider(original.capture)==refund.provider || refundIdentityMatches(original,incoming)) &&
            (original.bill.refund?.originalAmountCents ?: original.bill.amountCents)==refund.originalAmountCents &&
            (original.bill.refund==null || validRefundSummary(original.bill)) &&
            (original.bill.transactionId.isNullOrBlank() || incoming.transactionId.isNullOrBlank() || refundIdentityMatches(original,incoming))
    }

    private fun isAutomaticPayment(record:LedgerRecord):Boolean = record.state==RecordState.POSTED &&
        record.capture.source==Source.OCR && !record.bill.timeExplicit && record.bill.transactionId.isNullOrBlank() &&
        record.reason.startsWith("已识别即时支付成功页") &&
        kotlin.math.abs(record.capture.receivedAt-record.bill.occurredAt)<=15_000

    /** Only a unique native live capture can gain identity from an explicitly timed order detail. */
    private fun uniqueAutomaticPayment(capture:Capture,bill:ParsedBill):LedgerRecord? {
        val provider=paymentProvider(capture) ?: return null
        if(!bill.transactionId.isNullOrBlank() && query("state='POSTED' AND transaction_id=?",arrayOf(bill.transactionId!!)).any { it.state==RecordState.POSTED && paymentProvider(it.capture)==provider &&
                it.bill.transactionId==bill.transactionId })return null
        // Count even candidates with conflicting IDs; ambiguity must never pick an arbitrary payment.
        return automaticPaymentCandidates(capture,bill).singleOrNull()?.takeIf {
            isAutomaticPayment(it) && it.bill.refund==null && it.bill.occurredAt-bill.occurredAt in -5_000L..120_000L
        }
    }

    private fun automaticPaymentCandidates(capture:Capture,bill:ParsedBill):List<LedgerRecord> {
        if(!bill.reliable || !bill.timeExplicit || bill.transactionId.isNullOrBlank() ||
            capture.source !in setOf(Source.OCR,Source.IMAGE) || bill.direction!=Direction.EXPENSE || primaryIssuerConflictsWithCapture(capture,bill))return emptyList()
        val provider=paymentProvider(capture) ?: return emptyList()
        if(bill.refund?.provider?.let { it!=provider }==true)return emptyList()
        val merchant=MerchantNames.key(bill.merchant) ?: return emptyList()
        val gross=bill.refund?.originalAmountCents ?: bill.amountCents ?: return emptyList()
        return query("state='POSTED' AND direction='EXPENSE' AND "+
            "(CASE WHEN refund_provider IS NULL THEN amount ELSE refund_original END)=CAST(? AS INTEGER) AND occurred_at BETWEEN ? AND ?",
            arrayOf(gross.toString(),(bill.occurredAt-120_000).toString(),(bill.occurredAt+120_000).toString())).filter { old -> old.state==RecordState.POSTED && old.bill.direction==Direction.EXPENSE &&
            paymentProvider(old.capture)==provider && !identitiesConflict(old,capture,bill) && (old.bill.refund?.originalAmountCents ?: old.bill.amountCents)==gross &&
            MerchantNames.key(old.bill.merchant)==merchant && kotlin.math.abs(old.bill.occurredAt-bill.occurredAt)<=120_000 }
    }

    private fun completePaymentIdentity(db:SQLiteDatabase,original:LedgerRecord,bill:ParsedBill):LedgerRecord {
        val completed=original.copy(bill=original.bill.copy(transactionId=bill.transactionId,
            occurredAt=bill.occurredAt,timeExplicit=true,reason=""),reason="")
        check(db.update("records",values(completed),"id=?",arrayOf(original.id.toString()))==1)
        persistIdentities(db,original.id,(original.identities+TransactionIdentities.from(original.capture,bill)).distinct())
        return requireNotNull(get(completed.id))
    }

    private fun matchingRefundCandidates(capture:Capture,bill:ParsedBill):List<LedgerRecord> {
        if(!validRefundEvidence(bill) || paymentProvider(capture)?.let { it!=bill.refund?.provider }==true)return emptyList()
        val merchant=MerchantNames.key(bill.merchant)
        return refundAmountCandidates(bill).filter { candidate -> compatibleRefund(candidate,bill) &&
            (refundIdentityMatches(candidate,bill) ||
                merchant!=null && merchant==MerchantNames.key(candidate.bill.merchant) &&
                    kotlin.math.abs(candidate.bill.occurredAt-bill.occurredAt)<=120_000) }
    }

    fun refundCandidates(pendingId:Long):List<LedgerRecord> {
        val pending=get(pendingId) ?: return emptyList()
        if(pending.state!=RecordState.REVIEW || !validRefundEvidence(pending.bill))return emptyList()
        return matchingRefundCandidates(pending.capture,pending.bill).filter { it.id!=pendingId }
    }

    @Synchronized fun confirmRefund(pendingId:Long,targetId:Long):IngestResult.Saved {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val pending=requireNotNull(get(pendingId)) { "待确认退款已不存在" }
            require(pending.state==RecordState.REVIEW && validRefundEvidence(pending.bill)) { "退款证据不完整，请重新识别" }
            require(paymentProvider(pending.capture)?.let { it==pending.bill.refund?.provider }!=false) { "退款平台与截图来源冲突，请重新识别" }
            require(refundCandidates(pendingId).any { it.id==targetId }) { "原账单已变更或与退款不匹配，请重新选择" }
            val original=requireNotNull(get(targetId))
            val reason=refundConflict(original,pending.bill)
            require(reason==null) { reason ?: "退款状态冲突" }
            val result=applyRefund(db,original,pending.capture,pending.bill,screenshot(pendingId))
            delete(pendingId)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun ingestRefund(db:SQLiteDatabase,capture:Capture,bill:ParsedBill,image:ByteArray?,requireReview:Boolean,merchantIcon:ByteArray?=null):IngestResult {
        val refund=requireNotNull(bill.refund)
        val exact=if(!bill.transactionId.isNullOrBlank())postedRefundIdentityCandidates(bill).filter {
            compatibleRefund(it,bill) && refundIdentityMatches(it,bill)
        } else emptyList()
        val target=exact.singleOrNull() ?: if(exact.isEmpty())uniqueAutomaticPayment(capture,bill) else null
        val conflict=target?.let { refundConflict(it,bill) }
        val providerConflict=paymentProvider(capture)?.let { it!=refund.provider }==true
        if(!requireReview && bill.reliable && validRefundEvidence(bill) && !providerConflict && target!=null && conflict==null) {
            val original=if(isAutomaticPayment(target))completePaymentIdentity(db,target,bill) else target
            val result=applyRefund(db,original,capture,bill,image)
            if(MerchantNames.key(original.bill.merchant)==MerchantNames.key(bill.merchant))
                linkMerchantIcon(db,original.id,original.bill.merchant,merchantIcon)
            return result
        }
        val candidates=matchingRefundCandidates(capture,bill)
        val identityConflict=!bill.transactionId.isNullOrBlank() && postedRefundIdentityCandidates(bill).any {
            it.state==RecordState.POSTED && refundIdentityMatches(it,bill)
        }
        if(!requireReview && canCreateNetRefund(capture,bill))
            return insertNetRefund(db,capture,bill,image,merchantIcon)
        val detail=when {
            !validRefundEvidence(bill) -> "退款金额或口径不完整，请重新识别成功退款详情"
            providerConflict -> "退款平台与截图来源冲突，请重新识别"
            conflict!=null -> conflict
            !bill.reliable && bill.reason.isNotBlank() -> bill.reason
            candidates.isNotEmpty() -> "发现可能对应的原支出，请核对后更新"
            identityConflict -> "原交易单号对应的金额或状态冲突，请重新核对"
            refund.mode=="single" -> "只有单次退款信息，暂无法确定最终支出，请打开完整付款详情重新识别"
            requireReview && canCreateNetRefund(capture,bill) -> "请核对原付款与累计退款，确认账本中没有原付款"
            else -> "付款与退款信息不完整，请打开完整付款详情重新识别"
        }
        val manual = requireReview && capture.source == Source.IMAGE && capture.origin == "image"
        val reason = reviewReason(manual, detail)
        val pending=LedgerRecord(capture=capture,bill=bill.copy(reason=reason),state=RecordState.REVIEW,reason=reason)
        val id=MerchantKnowledge.insert(db, pending, values(pending))
        persistIdentities(db,id,identities(pending))
        image?.let {
            screenshots.put(imageOwner(id),it,capture.receivedAt,"HISTORY")
            db.insertOrThrow("capture_images",null,ContentValues().apply { put("record_id",id) })
        }
        insertHistory(db,id,RecordCaptureHistory(1,capture.receivedAt,"refund_pending",bill.amountCents,refund.refundedCents,capture.text,image!=null,
            refund.mode,refund.refundId,refund.refundedCents))
        return IngestResult.Saved(requireNotNull(get(id)))
    }

    private fun canCreateNetRefund(capture:Capture,bill:ParsedBill):Boolean {
        val refund=bill.refund ?: return false
        return bill.reliable && bill.timeExplicit && !bill.transactionId.isNullOrBlank() && refund.refundedCents>0 && validRefundSummary(bill) &&
            paymentProvider(capture)?.let { it==refund.provider }!=false && matchingRefundCandidates(capture,bill).isEmpty() &&
            postedRefundIdentityCandidates(bill).none { it.state==RecordState.POSTED && refundIdentityMatches(it,bill) } &&
            !hasUnidentifiedRefundPayment(capture, bill)
    }

    // 弱证据只能阻止另记净支出，不能据此向用户推荐关联对象。
    private fun hasUnidentifiedRefundPayment(capture: Capture, bill: ParsedBill): Boolean {
        val merchant = MerchantNames.key(bill.merchant)
        return refundAmountCandidates(bill).any { old ->
            old.bill.transactionId.isNullOrBlank() && compatibleRefund(old, bill) &&
                !identitiesConflict(old, capture, bill) && kotlin.math.abs(old.bill.occurredAt - bill.occurredAt) <= 120_000 &&
                (merchant == null || MerchantNames.key(old.bill.merchant) == null)
        }
    }

    @Synchronized fun netRefundPreview(pending:LedgerRecord):JSONObject? {
        val bill=pending.bill
        val refund=bill.refund ?: return null
        val transactionId=bill.transactionId ?: return null
        if(!pending.isImageReview() || pending.duplicateId!=null || !canCreateNetRefund(pending.capture,bill) ||
            paymentProvider(pending.capture)!=refund.provider || primaryIssuerConflictsWithCapture(pending.capture,bill))return null
        // 其他待核记录和可撤销删除的原单也可能在确认后变成重复支出。
        val conflict=readableDatabase.rawQuery("""
            SELECT 1 FROM records r WHERE r.id<>? AND (
                r.transaction_id=? OR EXISTS(SELECT 1 FROM record_identities i
                    WHERE i.record_id=r.id AND i.scope=? AND i.value=?) OR
                (r.direction='EXPENSE' AND COALESCE(r.refund_original,r.amount)=? AND
                    r.occurred_at BETWEEN ? AND ? AND r.merchant=?)
            ) LIMIT 1
        """,arrayOf(pending.id.toString(),transactionId,refund.provider,transactionId,
            refund.originalAmountCents.toString(),(bill.occurredAt-120_000).toString(),
            (bill.occurredAt+120_000).toString(),bill.merchant)).use { it.moveToFirst() }
        if(conflict)return null
        val account=if(pending.accountUid==null)defaultAccount() else accounts().find { it.uid==pending.accountUid } ?: return null
        val token=JSONArray().put(pending.uid).put(bill.transactionId).put(bill.merchant).put(bill.occurredAt)
            .put(refund.provider).put(refund.originalAmountCents).put(refund.refundedCents).put(bill.amountCents)
            .put(account?.uid).put(account?.name).put(account?.type?.name).toString()
        return JSONObject().put("token",token).put("account",account?.name ?: "不关联账户")
    }

    @Synchronized fun confirmNetRefund(id:Long,token:String):LedgerRecord {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val pending=requireNotNull(get(id)) { "待核退款已不存在" }
            require(netRefundPreview(pending)?.getString("token")==token) { "退款、原付款或账户已变更，请重新打开账单核对" }
            settleNetRefund(db,pending,assignDefault=true)
            val posted=requireNotNull(get(id))
            db.setTransactionSuccessful()
            return posted
        } finally { db.endTransaction() }
    }

    private fun settleNetRefund(db:SQLiteDatabase,pending:LedgerRecord,assignDefault:Boolean) {
        val settled=pending.copy(state=RecordState.POSTED,reason="",bill=pending.bill.copy(reason=""))
        check(db.update("records",values(settled),"id=? AND state='REVIEW'",arrayOf(pending.id.toString()))==1)
        AccountPostings.synchronize(db,pending.id,assignDefault)
        db.update("capture_history",ContentValues().apply {
            put("kind",if(pending.bill.amountCents==0L)"full_refund" else "partial_refund")
        },"record_id=? AND sequence=1 AND kind='refund_pending'",arrayOf(pending.id.toString()))
    }

    private fun insertNetRefund(db:SQLiteDatabase,capture:Capture,bill:ParsedBill,image:ByteArray?,merchantIcon:ByteArray?):IngestResult.Saved {
        val refund=requireNotNull(bill.refund)
        require(refund.mode=="cumulative" && validRefundSummary(bill))
        val record=LedgerRecord(capture=capture,bill=bill.copy(reason=""),state=RecordState.POSTED,reason="")
        val id=MerchantKnowledge.insert(db, record, values(record))
        AccountPostings.synchronize(db,id,assignDefault=true)
        persistIdentities(db,id,identities(record))
        try {
            image?.let {
                screenshots.put(imageOwner(id),it,capture.receivedAt,"HISTORY")
                db.insertOrThrow("capture_images",null,ContentValues().apply { put("record_id",id) })
            }
            insertHistory(db,id,RecordCaptureHistory(1,capture.receivedAt,
                if(refund.refundedCents==refund.originalAmountCents)"full_refund" else "partial_refund",
                bill.amountCents,refund.refundedCents,capture.text,image!=null,"cumulative",null,refund.refundedCents))
            linkMerchantIcon(db,id,bill.merchant,merchantIcon)
            return IngestResult.Saved(requireNotNull(get(id)))
        } catch(error:Throwable) { screenshots.release(imageOwner(id));throw error }
    }

    /** Repair old staged refunds only where the same current ingestion checks can settle them. */
    @Synchronized fun reconcilePendingRefunds():Map<Long,Long> {
        val resolved=mutableMapOf<Long,Long>()
        for(pending in query("state='REVIEW' AND refund_provider IS NOT NULL AND reliable=1 AND time_explicit=1",null).filter { !it.isImageReview() && it.bill.refund!=null && it.bill.reliable && it.bill.timeExplicit &&
            !it.bill.transactionId.isNullOrBlank() && validRefundEvidence(it.bill) }) {
            if (hasPendingImagePayment(pending.capture, pending.bill) ||
                matchingImageReview(pending.capture, pending.bill, null, imported=false) != null) continue
            val db=writableDatabase
            db.beginTransaction()
            try {
                val target=postedRefundIdentityCandidates(pending.bill).filter { compatibleRefund(it,pending.bill) && refundIdentityMatches(it,pending.bill) }.singleOrNull()
                    ?: uniqueAutomaticPayment(pending.capture,pending.bill)
                if(target!=null && refundConflict(target,pending.bill)==null && paymentProvider(pending.capture)==pending.bill.refund!!.provider) {
                    val original=if(isAutomaticPayment(target))completePaymentIdentity(db,target,pending.bill) else target
                    applyRefund(db,original,pending.capture,pending.bill,screenshot(pending.id))
                    delete(pending.id);resolved[pending.id]=original.id
                } else if(canCreateNetRefund(pending.capture,pending.bill)) {
                    settleNetRefund(db,pending,assignDefault=false)
                    resolved[pending.id]=pending.id
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return resolved
    }

    private fun refundConflict(original:LedgerRecord,bill:ParsedBill):String? {
        val refund=requireNotNull(bill.refund)
        if(!validRefundEvidence(bill))return "退款证据不完整，请重新识别"
        val history=captureHistory(original.id).filter { it.kind in setOf("partial_refund","full_refund") }
        if(history.any { it.refundMode!=refund.mode })return "累计退款与单次退款口径不同，请核对原账单"
        if(original.bill.refund!=null && history.isEmpty())return "原账单缺少退款明细，暂不能叠加退款"
        if(refund.mode=="single") {
            val prior=history.find { it.refundId==refund.refundId }
            if(prior!=null && prior.refundAmountCents!=refund.refundedCents)return "相同退款单号的金额冲突，请重新核对"
            val current=original.bill.refund?.refundedCents ?: 0
            if(prior==null && refund.refundedCents>refund.originalAmountCents-current)return "累计退款超过原付款金额，请核对退款明细"
        }
        return null
    }

    private fun applyRefund(db:SQLiteDatabase,original:LedgerRecord,capture:Capture,bill:ParsedBill,image:ByteArray?):IngestResult.Saved {
        val incoming=requireNotNull(bill.refund)
        val current=original.bill.refund?.refundedCents ?: 0L
        val history=if(incoming.mode=="single")captureHistory(original.id) else null
        // 旧迁移证据不参与单号去重，否则旧退款会挡住同号的正式退款。
        val prior=history?.any { isFormalRefundCaptureHistory(it.kind) && it.refundId==incoming.refundId }==true
        val total=if(incoming.mode=="single")if(prior)current else current+incoming.refundedCents else maxOf(current,incoming.refundedCents)
        if(total==current && original.bill.refund!=null) {
            // Another view of the same successful refund may add evidence, but an older
            // cumulative page must not replace the more recent financial state.
            val supplemented=(incoming.mode=="single" || incoming.refundedCents==current) &&
                appendPaymentScreenshot(db,original,capture,image,"refund_supplement")
            return IngestResult.Saved(original,supplemented=supplemented)
        }
        val entries=history ?: captureHistory(original.id)
        if(entries.isEmpty())insertHistory(db,original.id,RecordCaptureHistory(1,original.capture.receivedAt,
            "payment",original.bill.amountCents,0,original.capture.text,screenshots.contains(imageOwner(original.id))))
        val sequence=(entries.maxOfOrNull { it.sequence } ?: 1)+1
        // Save bytes before changing financial data; failure leaves the original amount intact.
        image?.let { screenshots.put(historyOwner(original.id,sequence),it,capture.receivedAt,"HISTORY") }
        try {
            val summary=incoming.copy(refundedCents=total,mode="cumulative",refundId=null)
            val updated=original.copy(bill=original.bill.copy(amountCents=incoming.originalAmountCents-total,refund=summary,
                transactionId=original.bill.transactionId ?: bill.transactionId))
            check(db.update("records",values(updated),"id=?",arrayOf(original.id.toString()))==1)
            AccountPostings.synchronize(db,original.id)
            persistIdentities(db,original.id,identities(updated))
            insertHistory(db,original.id,RecordCaptureHistory(sequence,capture.receivedAt,if(total==incoming.originalAmountCents)"full_refund" else "partial_refund",
                updated.bill.amountCents,total,capture.text,image!=null,incoming.mode,incoming.refundId,incoming.refundedCents))
            return IngestResult.Saved(requireNotNull(get(original.id)),updated=true)
        } catch(error:Throwable) {
            // The ledger transaction will roll back; release its uncommitted external image reference too.
            if(image!=null)screenshots.release(historyOwner(original.id,sequence))
            throw error
        }
    }

    fun posted(start: Long, end: Long): List<LedgerRecord> = query(
        "state = ? AND occurred_at >= ? AND occurred_at < ?",
        arrayOf(RecordState.POSTED.name, start.toString(), end.toString()))

    fun pending(): List<LedgerRecord> = query("state = ?", arrayOf(RecordState.REVIEW.name))
    fun all(): List<LedgerRecord> = query(null, null)
    internal fun activeRecordIdsByUid():Map<String,Long> = readableDatabase.rawQuery(
        "SELECT uid,id FROM records r WHERE NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)",null
    ).use { c->buildMap { while(c.moveToNext())put(c.getString(0),c.getLong(1)) } }
    fun screenshotIds(availableOwners: Set<String> = screenshots.availableOwners(),recordIds:Set<Long>?=null): Set<Long> =
        readableDatabase.rawQuery("SELECT record_id FROM capture_images"+idFilter(recordIds),null)
            .use { cursor -> buildSet { while (cursor.moveToNext()) { val id=cursor.getLong(0); if(imageOwner(id) in availableOwners)add(id) } } }

    fun merchantIconKeys(recordIds:Set<Long>?=null): Map<Long, String> {
        if(recordIds?.isEmpty()==true)return emptyMap()
        return readableDatabase.rawQuery("SELECT l.record_id, l.merchant_key FROM merchant_icons l " +
            "JOIN merchant_icon_assets a ON l.merchant_key = a.merchant_key"+idFilter(recordIds,"l.record_id"), null)
            .use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getLong(0), cursor.getString(1)) } }
    }

    fun merchantIconIds(): Set<Long> = merchantIconKeys().keys

    fun merchantIconRevisions(recordIds:Set<Long>?=null):Map<String,Int> = readableDatabase.rawQuery(
        if(recordIds==null)"SELECT merchant_key,image FROM merchant_icon_assets"
        else "SELECT DISTINCT a.merchant_key,a.image FROM merchant_icon_assets a JOIN merchant_icons l ON l.merchant_key=a.merchant_key"+idFilter(recordIds,"l.record_id"),null).use { cursor ->
        buildMap { while(cursor.moveToNext())put(cursor.getString(0),cursor.getBlob(1).contentHashCode()) }
    }

    fun merchantIconAsset(key: String): ByteArray? = readableDatabase.query("merchant_icon_assets", arrayOf("image"),
        "merchant_key = ?", arrayOf(key), null, null, null).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun merchantIcon(id: Long): ByteArray? = readableDatabase.rawQuery("SELECT a.image FROM merchant_icons l " +
        "JOIN merchant_icon_assets a ON l.merchant_key = a.merchant_key WHERE l.record_id = ?",
        arrayOf(id.toString())).use { cursor -> if (cursor.moveToFirst()) cursor.getBlob(0) else null }

    /** Restored artwork must not replace an icon already learned from a local bill. */
    @Synchronized fun restoreMerchantIcon(id:Long,image:ByteArray) {
        val record=requireNotNull(get(id)) { "账单已不存在" }
        require(image.isNotEmpty() && image.size<=5*1024*1024)
        val key=MerchantNames.key(record.bill.merchant) ?: return
        writableDatabase.insertWithOnConflict("merchant_icon_assets",null,ContentValues().apply {
            put("merchant_key",key);put("image",image)
        },SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun attachScreenshot(id:Long,image:ByteArray) {
        require(image.isNotEmpty()&&image.size<=5*1024*1024)
        require(get(id)!=null)
        screenshots.put(imageOwner(id),image,System.currentTimeMillis(),"HISTORY")
        writableDatabase.insertWithOnConflict("capture_images",null,ContentValues().apply { put("record_id",id) },SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun screenshot(id: Long): ByteArray? {
        readableDatabase // Finish a legacy migration before consulting the shared store.
        return screenshots.image(imageOwner(id))
    }

    /** The surrounding restore transaction rolls financial rows back; media lives in another database. */
    @Synchronized internal fun releaseRestoredMedia(id:Long) {
        captureHistory(id).forEach { screenshots.release(historyOwner(id,it.sequence)) }
        screenshots.release(imageOwner(id))
    }

    @Synchronized fun delete(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previousKey = iconKey(db, id)
            AccountPostings.reverse(db,id)
            db.delete("record_deletions","record_id=?",arrayOf(id.toString()))
            db.delete("record_identities","record_id=?",arrayOf(id.toString()))
            db.delete("merchant_icons", "record_id = ?", arrayOf(id.toString()))
            db.delete("capture_images", "record_id = ?", arrayOf(id.toString()))
            captureHistory(id).forEach { screenshots.release(historyOwner(id,it.sequence)) }
            db.delete("capture_history", "record_id = ?", arrayOf(id.toString()))
            db.delete("records", "id = ?", arrayOf(id.toString()))
            screenshots.release(imageOwner(id))
            pruneIcon(db, previousKey)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** The deletion deadline is durable: process death cannot resurrect a removed bill. */
    @Synchronized fun softDelete(id:Long,now:Long=System.currentTimeMillis()):Boolean {
        if(get(id)==null)return false
        val db=writableDatabase;db.beginTransaction()
        try {
        return synchronized(screenshots) {
            val deleted=writableDatabase.insertWithOnConflict("record_deletions",null,ContentValues().apply {
                put("record_id",id);put("expires_at",now+UNDO_WINDOW_MS)
            },SQLiteDatabase.CONFLICT_IGNORE)!=-1L
            if(deleted) { AccountPostings.synchronize(db,id);markDeletedMedia(id,"UNDO") }
            db.setTransactionSuccessful();deleted
        }
        } finally { db.endTransaction() }
    }

    private fun markDeletedMedia(id:Long,state:String) {
        screenshots.state(imageOwner(id),state)
        captureHistory(id).forEach { screenshots.state(historyOwner(id,it.sequence),state) }
    }

    @Synchronized fun undoDelete(id:Long,now:Long=System.currentTimeMillis()):Boolean {
        val db=writableDatabase;db.beginTransaction()
        try {
        val restored=db.delete("record_deletions","record_id=? AND expires_at>?",arrayOf(id.toString(),now.toString()))==1
        if(restored) { AccountPostings.synchronize(db,id);markDeletedMedia(id,"HISTORY") }
        db.setTransactionSuccessful();return restored
        } finally { db.endTransaction() }
    }

    fun pendingDeletion(now:Long=System.currentTimeMillis()):DeletedRecord? = readableDatabase.rawQuery(
        "SELECT record_id,expires_at FROM record_deletions WHERE expires_at>? ORDER BY expires_at DESC,record_id DESC LIMIT 1",arrayOf(now.toString())
    ).use { c-> if(c.moveToFirst())DeletedRecord(c.getLong(0),c.getLong(1)) else null }

    @Synchronized fun purgeExpiredDeletes(now:Long=System.currentTimeMillis()):List<Long> {
        val ids=readableDatabase.rawQuery("SELECT record_id FROM record_deletions WHERE expires_at<=?",arrayOf(now.toString()))
            .use { c->buildList { while(c.moveToNext())add(c.getLong(0)) } }
        ids.forEach(::delete)
        return ids
    }

    companion object { const val DATABASE_VERSION = 29
        const val UNDO_WINDOW_MS=6_000L
        private const val PREFS_CATEGORY_MIGRATION = "ledger_category_migration"
        private const val KEY_CATEGORY_MIGRATION_CHANGED = "changed"
        private const val KEY_CATEGORY_MIGRATION_AT = "at"
    }

    fun accounts(): List<LedgerAccount> = readableDatabase.query("accounts", null, null, null,
        null, null, "id ASC").use { cursor -> buildList { while (cursor.moveToNext()) add(readAccount(cursor)) } }

    fun getAccount(id: Long): LedgerAccount? = readableDatabase.query("accounts", null, "id = ?",
        arrayOf(id.toString()), null, null, null).use { if (it.moveToFirst()) readAccount(it) else null }

    @Synchronized
    fun saveAccount(account: LedgerAccount): LedgerAccount {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val original=if(account.id==0L)null else getAccount(account.id)
            require(account.name.codePointCount(0,account.name.length)<=LedgerAccount.MAX_EDITABLE_NAME_LENGTH ||
                original?.uid==account.uid && original.name==account.name) { "账户名称最多 20 个字符" }
            account.validate()
            val nameKey=LedgerAccount.nameKey(account.name)
            require(nameKey.isNotEmpty()) { "账户名称需为 1 至 40 个字符" }
            require(accounts().none { it.id!=account.id && LedgerAccount.nameKey(it.name)==nameKey }) { "账户名称已存在，请使用其他名称" }
            if(account.id!=0L && getAccount(account.id)?.type!=account.type)AccountTransfers.requireNoHistory(db,account.uid)
            if(account.id!=0L && getAccount(account.id)?.type!=account.type)require(!db.rawQuery("SELECT 1 FROM records WHERE account_uid=? LIMIT 1",arrayOf(account.uid)).use { it.moveToFirst() }) { "账户已关联账单，不能更改资产或负债类型" }
            val saved=if (account.id == 0L) account.copy(id = db.insertOrThrow("accounts", null, accountValues(account))) else {
                check(db.update("accounts", accountValues(account), "id = ? AND uid = ?",
                    arrayOf(account.id.toString(), account.uid)) == 1) { "账户已不存在" }
                account
            }
            db.setTransactionSuccessful()
            return saved
        } finally { db.endTransaction() }
    }

    @Synchronized fun deleteAccount(id: Long) {
        val db=writableDatabase;db.beginTransaction()
        try {
            getAccount(id)?.let { account ->
                AccountTransfers.requireNoHistory(db,account.uid)
                db.update("records",ContentValues().apply { putNull("account_uid");put("account_effect",0) },"account_uid=?",arrayOf(account.uid))
                AccountPostings.clearDeletedAccount(db,account.uid)
                db.delete("accounts","id=?",arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun defaultAccount(channel:String?=null):LedgerAccount?=AccountPostings.defaultUid(readableDatabase,channel)?.let { uid->
        readableDatabase.query("accounts",null,"uid=?",arrayOf(uid),null,null,null).use { if(it.moveToFirst())readAccount(it) else null }
    }
    @Synchronized fun setDefaultAccount(uid:String?)=AccountPostings.setDefault(writableDatabase,uid)
    fun channelDefaultAccounts():Map<String,String> = AccountPostings.channelDefaults(readableDatabase)
    @Synchronized fun setChannelDefaultAccount(channel:String,uid:String?)=AccountPostings.setChannelDefault(writableDatabase,channel,uid)
    @Synchronized fun setRecordAccount(id:Long,uid:String,accountUid:String?):LedgerRecord {
        val db=writableDatabase;db.beginTransaction()
        try {
            val current=requireNotNull(get(id)) { "账单已不存在" }
            require(current.uid==uid && current.state==RecordState.POSTED) { "账单已变更，请重新打开" }
            AccountPostings.select(db,id,accountUid)
            db.setTransactionSuccessful();return requireNotNull(get(id))
        } finally { db.endTransaction() }
    }

    internal fun categoryRenames() = CategoryNames.read(readableDatabase)

    internal fun categoryLabel(direction: Direction?, path: String): String =
        if (direction == null) path else CategoryNames.labels(categoryRenames(), direction, path)

    /** 目录的每次成功变更都推进版本，即便连续两次操作恢复了原状。 */
    @Synchronized private fun categoryWrite(change: (SQLiteDatabase) -> Boolean): Boolean {
        categoryOperations.recover()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val changed = change(db)
            if (changed) CategoryOperations.bump(db)
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    internal fun renameCategory(rename: CategoryRename) {
        categoryWrite { db ->
            applyRename(db, rename)
            true
        }
    }

    private fun applyRename(db: SQLiteDatabase, rename: CategoryRename) {
        requireUniqueCategory(rename.direction, rename.path)
        require(rename.name.none { it.isISOControl() }) { "分类名称无效" }
        rename.validateForEdit()
        CategoryNames.renameError(rename, categoryRenames(), customCategories())?.let { throw IllegalArgumentException(it) }
        CategoryNames.set(db, rename)
    }

    @Synchronized internal fun mergeCategoryRenames(incoming: List<CategoryRename>) {
        val local = categoryRenames().toMutableList()
        val custom = customCategories()
        // 合并备份时，本机改名和已用名称优先，避免覆盖用户在本机的修改。
        for (rename in incoming) {
            if (local.none { it.direction == rename.direction && it.path == rename.path } &&
                CategoryNames.nameAvailable(rename, local, custom)) {
                CategoryNames.set(writableDatabase, rename)
                local += rename
            }
        }
    }

    internal fun categoryIcons() = CategoryIcons.read(readableDatabase)

    internal fun editCategory(direction: Direction, path: String, name: String?, icon: String?) {
        categoryWrite { db ->
            if (name != null) applyRename(db, CategoryRename(direction, path, name))
            else requireUniqueCategory(direction, path)
            icon?.let { CategoryIcon(direction, path, it).validate() }
            CategoryIcons.set(db, direction, path, icon)
            true
        }
    }

    private fun requireUniqueCategory(direction: Direction, path: String): CategoryNode =
        requireNotNull(tree(direction, true).findUniqueCategory(path)) { "分类「$path」不存在或与子分类路径冲突" }

    @Synchronized internal fun mergeCategoryIcons(incoming: List<CategoryIcon>) {
        if (incoming.isEmpty()) return
        val local = categoryIcons().mapTo(mutableSetOf()) { it.direction to it.path }
        val paths = Direction.entries.associateWith { categoryNames(it).toSet() }
        for (item in incoming) {
            item.validate()
            // 与分类名称一致，备份只补齐本机没有的设置。
            if (item.path in paths.getValue(item.direction) && local.add(item.direction to item.path)) {
                CategoryIcons.set(writableDatabase, item.direction, item.path, item.icon)
            }
        }
    }

    fun catalogPaths(direction: Direction): List<String> {
        return catalogPaths(direction, customCategories())
    }

    private fun catalogPaths(direction: Direction, categories: List<CustomCategory>): List<String> {
        val builtIn = CategoryCatalog.builtInNames(direction)
        // 自定义一级存自身名称，自定义二级存“一级/二级”，与 records.category 的约定一致。
        val custom = categories.filter { it.direction == direction }
            .map { if (it.parent == null) it.name else "${it.parent}/${it.name}" }
        return (builtIn + custom).distinct()
    }

    fun categoryNames(direction: Direction): List<String> =
        categoryNames(readableDatabase, direction)

    internal fun categoryNames(db: SQLiteDatabase, direction: Direction): List<String> =
        CategoryCatalog.usable(catalogPaths(direction, customCategories(db)), direction, CategoryState.disabled(db, direction))

    /** 只含一级，用于自动入账默认类别等不应落到二级的配置。 */
    fun topLevelCategoryNames(direction: Direction): List<String> =
        CategoryCatalog.usable((CategoryCatalog.topLevelNames(direction) +
            customCategories().filter { it.direction == direction && it.parent == null }.map { it.name }).distinct(),
            direction, CategoryState.disabled(readableDatabase, direction))

    private data class AutomaticCategory(val bill: ParsedBill, val learnable: Boolean)

    private fun automaticCategory(bill: ParsedBill, defaultCategory: String?): AutomaticCategory {
        val direction = bill.direction ?: return AutomaticCategory(bill, false)
        val paths = catalogPaths(direction)
        val valid = CategoryCatalog.usable(paths, direction, CategoryState.disabled(readableDatabase, direction))
        val key = MerchantNames.key(bill.merchant)
        if (key != null && bill.sceneClues.isNotEmpty()) {
            val rules = MerchantScenes.read(readableDatabase, key, direction)[key to direction].orEmpty()
            val path = MerchantScenes.match(rules, bill.sceneClues, valid.toSet())
            if (path != null && !MerchantKnowledge.forgotten(readableDatabase, key, direction)) {
                return AutomaticCategory(bill.copy(category = path, categorySource = ChoiceSource.SCENE), false)
            }
        }
        // 上游已综合历史和模型。事务内按最终商户重读手选，并再次验证识别结果和渠道默认值。
        val result = decide(DecisionInput(direction, key, valid.toSet(), local = bill.category,
            manual = key?.let { merchantPreference(it, direction) },
            brand = key?.let { resolveAlias(it, direction)?.preference(it, direction) }, catalogPaths = paths.toSet(),
            channelDefault = defaultCategory?.takeIf { it in topLevelCategoryNames(direction) }))
        // 仍沿用识别阶段的品牌分类时，即使已经解绑，也不让本笔成为门店学习证据。
        val source = if (result.source == ChoiceSource.LOCAL) bill.categorySource ?: result.source else result.source
        return AutomaticCategory(bill.copy(category = result.path, categorySource = source), source != ChoiceSource.BRAND)
    }

    internal fun resolveAlias(key: String, direction: Direction): AliasMatch? =
        MerchantAliases.resolve(readableDatabase, key, direction)

    fun merchantPreference(key: String, direction: Direction): MerchantPreference? =
        MerchantChoiceStore.preference(readableDatabase, key, direction)

    @Synchronized fun updateBillCategory(id: Long, uid: String, category: String): Boolean {
        val record = get(id) ?: return false
        val direction = record.bill.direction ?: return false
        if (record.uid != uid || record.state != RecordState.POSTED || category !in categoryNames(direction)) return false
        updateBillCategory(id, ChoiceIntent(UUID.randomUUID().toString(), uid, record.revision,
            Key(direction, category), ChoiceOrigin.RESULT, true))
        return true
    }

    @Synchronized fun updateBillCategory(id: Long, intent: ChoiceIntent, categoryOnce: Boolean = false): ChoiceReceipt {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val request = intent.cardRequest(id, categoryOnce)
            MerchantChoiceStore.receipt(db, request)?.let {
                db.setTransactionSuccessful()
                return it
            }
            val row = requireNotNull(get(id)) { "账单已不存在" }
            val category = intent.key.path
            require(row.state == RecordState.POSTED && intent.origin == ChoiceOrigin.RESULT) { "账单不可编辑" }
            intent.validate(row.uid, row.revision, row.bill.direction, category)
            require(category in categoryNames(intent.key.direction)) { "分类已变更，请重新选择" }
            // 即使确认同一项，也推进版本，防止旧弹窗覆盖稍后的主动选择。
            check(db.update("records", ContentValues().apply {
                put("category", category)
                if (row.capture.source == Source.MANUAL) put("manual_merchant", if (row.manualMerchantEligible) 1 else 0)
            },
                "id=? AND uid=?", arrayOf(id.toString(), row.uid)) == 1)
            val saved = requireNotNull(get(id))
            MerchantChoiceStore.rememberSave(db, saved, request)
            val receipt = MerchantChoiceStore.applyChoice(db, saved, intent, request, category != row.bill.category, categoryOnce)
            db.setTransactionSuccessful()
            return receipt
        } finally { db.endTransaction() }
    }

    /** 商户记忆与历史统计，供识别阶段决策分类。 */
    fun merchantCategory(merchantKey: String, direction: Direction): String? =
        MerchantProfiles.get(readableDatabase, merchantKey, direction)?.category?.takeIf { it.isNotBlank() }

    /** 从备份恢复商户档案：本地已有记录保持不动，只补缺失的。 */
    @Synchronized
    fun mergeMerchantProfiles(profiles: List<MerchantProfile>): Int =
        if (profiles.isEmpty()) 0 else MerchantProfiles.mergeMissing(writableDatabase, profiles)

    fun merchantProfile(merchantKey: String, direction: Direction): MerchantProfile? =
        MerchantProfiles.get(readableDatabase, merchantKey, direction)

    fun categoryHistory(merchant: String, direction: Direction): Map<String, Int> =
        MerchantProfiles.history(readableDatabase, merchant, direction)

    /** 最近更新的商户档案，识别时注入提示词。 */
    fun recentProfiles(
        direction: Direction,
        limit: Int = MerchantProfiles.RECENT_LIMIT,
        trustedOnly: Boolean = false,
    ): List<MerchantProfile> = MerchantProfiles.recent(readableDatabase, direction, limit, trustedOnly)

    internal val knowledge by lazy { MerchantKnowledge(this) }

    /** 兼容旧桥，删除也要持久化遗忘界限。 */
    @Synchronized
    fun deleteMerchantProfile(merchantKey: String, direction: Direction): Boolean =
        knowledge.forget(merchantKey, direction)

    /**
     * 重新分析历史账单，补齐丢失或缺失的商户档案。
     * 只新增不覆盖：已有档案（含用户手改的 user 档）保持原样，返回新增条数。
     */
    @Synchronized
    fun rebuildMerchantProfiles(): Int = MerchantProfiles.backfillFromRecords(writableDatabase)

    /** 用户确认入账：写入商户档案，标签和备注一并保留。 */
    @Synchronized
    fun rememberMerchant(record: LedgerRecord) {
        if (record.excludesManualMerchant()) return
        val key = MerchantNames.key(record.bill.merchant) ?: return
        val direction = record.bill.direction ?: return
        if (MerchantKnowledge.hasDecision(writableDatabase, key, direction)) return
        if (record.id != 0L && !MerchantKnowledge.canLearn(writableDatabase, record.uid, key, direction)) return
        MerchantProfiles.upsert(writableDatabase, MerchantProfile(
            merchantKey = key, direction = direction, merchantName = record.bill.merchant,
            category = record.bill.category, tags = record.tags, note = record.note,
            source = MerchantProfiles.SOURCE_USER, updatedAt = System.currentTimeMillis()))
    }

    fun customCategories(): List<CustomCategory> = customCategories(readableDatabase)

    private fun customCategories(db: SQLiteDatabase): List<CustomCategory> = db.query("custom_categories", null,
        null, null, null, null, "direction ASC, rowid ASC").use { cursor -> buildList {
        val parentIndex = cursor.getColumnIndexOrThrow("parent")
        while (cursor.moveToNext()) add(CustomCategory(cursor.getString(cursor.getColumnIndexOrThrow("name")),
            Direction.valueOf(cursor.getString(cursor.getColumnIndexOrThrow("direction"))),
            if (cursor.isNull(parentIndex)) null else cursor.getString(parentIndex)))
    } }

    /** 每个收支方向被隐藏（封存）的分类路径；一级是名字，二级是「父/子」。 */
    fun disabledCategories(): Map<Direction, Set<String>> = Direction.entries.associateWith { direction ->
        CategoryState.disabled(readableDatabase, direction)
    }

    /** 两级分类只读投影。旧库的排序表可能尚未创建，读取时不建表。 */
    @Synchronized fun tree(direction: Direction, includeArchived: Boolean): List<CategoryNode> {
        val db = readableDatabase
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN " +
            "('category_order', 'category_child_order')", null).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        val args = arrayOf(direction.name)
        val order = mutableListOf<String>()
        val children = mutableMapOf<String, MutableList<String>>()
        if ("category_order" in tables) {
            db.rawQuery("SELECT path FROM category_order WHERE direction=? ORDER BY position", args).use { rows ->
                while (rows.moveToNext()) order.add(rows.getString(0))
            }
        }
        if ("category_child_order" in tables) {
            db.rawQuery("SELECT parent,name FROM category_child_order WHERE direction=? ORDER BY position", args).use { rows ->
                while (rows.moveToNext()) children.getOrPut(rows.getString(0)) { mutableListOf() }.add(rows.getString(1))
            }
        }
        return CategoryTree(customCategories(), categoryRenames(), categoryIcons(),
            CategoryState.disabled(db, direction), order, children).tree(direction, includeArchived)
    }

    /** 一级分类的自定义顺序；没有记录的按内置顺序跟在后头。 */
    fun categoryOrder(direction: Direction): List<String> = CategoryState.order(readableDatabase, direction)

    /** 二级分类的顺序（同一父级内）。 */
    fun childOrder(direction: Direction, parent: String): List<String> =
        CategoryState.childOrder(readableDatabase, direction, parent)

    /** 旧版单步移动仍按可见项换位，封存节点留在原槽。 */
    @Synchronized
    fun moveCategory(direction: Direction, path: String, delta: Int): Boolean {
        if (delta == 0) return false
        val tree = tree(direction, true)
        val node = tree.findUniqueCategory(path) ?: return false
        val parent = node.parentKey?.path
        val siblings = if (parent == null) tree else tree.findUniqueCategory(parent)?.children ?: return false
        val ambiguous = tree.ambiguousCategoryPaths()
        fun fixed(entry: CategoryNode) = entry.effectiveDisabled || entry.key.path in ambiguous
        val visible = siblings.filterNot(::fixed).toMutableList()
        val index = visible.indexOfFirst { it.key.path == path }
        val target = index + delta
        if (index < 0 || target !in visible.indices) return false
        visible.add(target, visible.removeAt(index))
        val iterator = visible.iterator()
        return saveCategoryOrder(direction, parent, siblings.map {
            if (fixed(it)) it.localName else iterator.next().localName
        })
    }

    fun saveCategoryOrder(direction: Direction, parent: String?, paths: List<String>): Boolean = categoryWrite { db ->
        val tree = tree(direction, true)
        val siblings = if (parent.isNullOrEmpty()) tree else tree.findUniqueCategory(parent)?.takeIf { it.parentKey == null }?.children
        if (siblings.isNullOrEmpty()) return@categoryWrite false
        try {
            validateCategoryOrder(siblings, paths, tree.ambiguousCategoryPaths())
        } catch (_: IllegalArgumentException) {
            return@categoryWrite false
        }
        if (parent.isNullOrEmpty()) CategoryState.saveOrder(db, direction, paths)
        else CategoryState.saveChildOrder(db, direction, parent, paths)
        true
    }

    fun resetCategoryOrder(direction: Direction) {
        categoryWrite { db ->
            CategoryState.resetOrder(db, direction)
            true
        }
    }

    fun setCategoryDisabled(direction: Direction, path: String, disabled: Boolean) {
        categoryWrite { db ->
            requireUniqueCategory(direction, path)
            CategoryState.set(db, direction, path, disabled)
            true
        }
    }

    private fun categoryPath(category: CustomCategory): String =
        category.parent?.let { "$it/${category.name}" } ?: category.name

    fun addCategory(category: CustomCategory): Boolean = categoryWrite { db ->
        category.validate()
        require('／' !in category.name && category.name.none { it.isISOControl() }) { "分类名称无效" }
        val renames = categoryRenames()
        if (category.parent != null) {
            val parent = requireUniqueCategory(category.direction, category.parent)
            require(parent.parentKey == null && !parent.effectiveDisabled) { "上级分类不可用" }
            val conflict = CategoryNames.conflictingTopLevel(category.direction, category.parent, category.name, renames)
            require(conflict == null) { "「$conflict」已是内置一级分类，请换个子分类名称" }
        }
        val siblings = if (category.parent == null) CategoryCatalog.topLevelNames(category.direction)
            else CategoryCatalog.childNames(category.direction, category.parent)
        require(category.name !in siblings && renames.none {
            it.direction == category.direction && it.name == category.name &&
                CategoryCatalog.parentOf(category.direction, it.path) == category.parent
        }) { "同级分类已使用这个名称" }
        val inserted = db.insertWithOnConflict("custom_categories", null, categoryValues(category),
            SQLiteDatabase.CONFLICT_IGNORE) != -1L
        // 重新加回一个曾被封存的同名分类时，顺手恢复显示，避免「加了却看不到」。
        if (inserted) {
            CategoryState.set(db, category.direction, categoryPath(category), false)
            appendToOrder(category)
        }
        inserted
    }

    /**
     * 新分类插到「自定义顺序」的末尾。
     * 只在用户已经排过序时才写：没排过序时保持默认顺序，新分类自然落在内置分类之后。
     */
    private fun appendToOrder(category: CustomCategory) {
        val direction = category.direction
        val parent = category.parent
        if (parent == null) {
            val current = CategoryState.order(readableDatabase, direction)
            if (current.isNotEmpty() && category.name !in current) {
                CategoryState.saveOrder(writableDatabase, direction, current + category.name)
            }
        } else {
            val current = CategoryState.childOrder(readableDatabase, direction, parent)
            if (current.isNotEmpty() && category.name !in current) {
                CategoryState.saveChildOrder(writableDatabase, direction, parent, current + category.name)
            }
        }
    }

    internal fun deleteCategory(category: CustomCategory) {
        category.validate()
        categoryWrite { db ->
            val key = Key(category.direction, categoryPath(category))
            categoryOperations.removeUnreferenced(db, key)
            true
        }
    }

    @Synchronized
    fun merge(records: List<LedgerRecord>, accounts: List<LedgerAccount> = emptyList(),
              categories: List<CustomCategory> = emptyList()): Int = mergeRestored(records,accounts,categories,emptyList(), WriteKind.MERGE)

    /** Snapshot restore applies the net of all missing bill/transfer UUIDs once per existing account. */
    @Synchronized internal fun mergeRestored(records:List<LedgerRecord>,accounts:List<LedgerAccount>,
              categories:List<CustomCategory>,transfers:List<AccountTransfer>, writeKind: WriteKind = WriteKind.ZIP):Int {
        require(writeKind != WriteKind.LOCAL)
        val db = writableDatabase
        db.beginTransaction()
        try {
            mergeRestoredCategories(db, categories)
            var imported = 0
            val deltas=mutableMapOf<String,Long>()
            val existingAccounts=accounts().mapTo(mutableSetOf()) { it.uid }
            accounts.forEach { account ->
                account.validate()
                if(account.uid !in existingAccounts)db.insertOrThrow("accounts",null,accountValues(account.copy(id=0)))
            }
            records.forEach { record ->
                // UUIDs identify records in repeated backups. Existing local edits win.
                val exists = db.rawQuery("SELECT 1 FROM records WHERE uid = ?", arrayOf(record.uid)).use { it.moveToFirst() }
                if (!exists) {
                    val appliesToExisting=record.accountUid in existingAccounts
                    val amount=record.bill.amountCents
                    val direction=record.bill.direction
                    val effect=if(appliesToExisting && record.state==RecordState.POSTED && amount!=null && direction!=null)
                        AccountPostings.effect(requireNotNull(AccountPostings.account(db,requireNotNull(record.accountUid))).second,
                            amount,direction) else 0L
                    val restored=record.copy(id=0,duplicateId=null,accountEffect=if(appliesToExisting)effect else record.accountEffect)
                    val id = MerchantKnowledge.insert(db, restored, values(restored), writeKind)
                    // New accounts carry snapshot balances. Existing accounts receive only
                    // newly imported bills; re-importing a UUID can never debit twice.
                    if(appliesToExisting) {
                        val uid=requireNotNull(record.accountUid)
                        deltas[uid]=Math.addExact(deltas[uid]?:0L,effect)
                    }
                    persistIdentities(db,id,identities(record))
                    linkMerchantIcon(db, id, record.bill.merchant, null)
                    imported++
                }
            }
            require(transfers.map { it.uid }.distinct().size==transfers.size) { "转账标识重复" }
            AccountTransfers(this).restore(transfers,existingAccounts).forEach { (uid,delta)->
                deltas[uid]=Math.addExact(deltas[uid]?:0L,delta)
            }
            // A bill may offset a transfer or another bill in the same snapshot. Only
            // final balances are meaningful; replay order must not cause temporary overflow.
            deltas.forEach { (uid,delta)->AccountPostings.adjust(db,uid,delta) }
            ReimbursementStore.validateStoredRelationships(db)
            db.setTransactionSuccessful()
            return imported
        } finally { db.endTransaction() }
    }

    private fun mergeRestoredCategories(db: SQLiteDatabase, incoming: List<CustomCategory>) {
        if (incoming.isEmpty()) return
        val local = customCategories()
        val byName = local.associateBy { it.direction to it.name }.toMutableMap()
        val renames = categoryRenames()
        val paths = Direction.entries.associateWith { direction -> catalogPaths(direction).toMutableSet() }
        val added = mutableListOf<CustomCategory>()
        for (category in incoming.sortedBy { it.parent != null }) {
            category.validate()
            val identity = category.direction to category.name
            val current = byName[identity]
            if (current != null) {
                require(current.parent == category.parent) { "同名分类「${category.name}」的上级不同" }
                continue
            }
            val direction = category.direction
            val path = categoryPath(category)
            category.parent?.let { parent ->
                val builtInRoot = CategoryCatalog.isTopLevel(direction, parent)
                val customRoot = byName[direction to parent]?.let { it.parent == null } == true
                require((builtInRoot || customRoot) && (direction to parent) !in ambiguousRoots(local, direction)) {
                    "上级分类「$parent」不存在或路径冲突"
                }
                val conflict = CategoryNames.conflictingTopLevel(direction, parent, category.name, renames)
                require(conflict == null) { "「$conflict」已是内置一级分类，与子分类路径冲突" }
            }
            require(paths.getValue(direction).add(path)) { "分类「$path」路径冲突" }
            byName[identity] = category
            added += category
        }
        for (category in added) db.insertOrThrow("custom_categories", null, categoryValues(category))
        if (added.isNotEmpty()) CategoryOperations.bump(db)
    }

    private fun ambiguousRoots(categories: List<CustomCategory>, direction: Direction): Set<Pair<Direction, String>> =
        categories.filter { it.direction == direction && it.parent != null && CategoryCatalog.isTopLevel(direction, categoryPath(it)) }
            .mapTo(mutableSetOf()) { direction to categoryPath(it) }

    private fun accountValues(account: LedgerAccount) = ContentValues().apply {
        put("uid", account.uid); put("name", account.name); put("description", account.description)
        put("amount", maxOf(0,account.amountCents));put("balance_adjustment",minOf(0,account.amountCents)); put("kind", account.kind); put("type", account.type.name)
        put("included_in_assets",if(account.includedInAssets)1 else 0)
    }

    private fun categoryValues(category: CustomCategory) = ContentValues().apply {
        put("name", category.name); put("direction", category.direction.name); put("parent", category.parent)
    }

    private fun readAccount(cursor: Cursor) = LedgerAccount(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        uid = cursor.getString(cursor.getColumnIndexOrThrow("uid")),
        name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
        description = cursor.getString(cursor.getColumnIndexOrThrow("description")),
        amountCents = cursor.getLong(cursor.getColumnIndexOrThrow("amount"))+cursor.getLong(cursor.getColumnIndexOrThrow("balance_adjustment")),
        kind = cursor.getString(cursor.getColumnIndexOrThrow("kind")),
        type = AccountType.valueOf(cursor.getString(cursor.getColumnIndexOrThrow("type"))),
        includedInAssets = cursor.getInt(cursor.getColumnIndexOrThrow("included_in_assets"))==1)

    private fun query(where: String?, args: Array<String>?): List<LedgerRecord> = readableDatabase.query(
        "records", null, "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=records.id)"+(where?.let { " AND ($it)" }?:""), args, null, null, "occurred_at DESC, id DESC").use { cursor ->
        buildList { while (cursor.moveToNext()) add(read(cursor)) }
    }

    private fun storedCategory(bill: ParsedBill): String {
        val normalized = CategoryCatalog.normalizeLegacy(bill.direction, bill.category)
        if (normalized == bill.category || bill.direction == null) return normalized
        return if (bill.category in catalogPaths(requireNotNull(bill.direction))) bill.category else normalized
    }

    private fun values(r: LedgerRecord) = ContentValues().apply {
        // 待确认账单需在重开后按最终商户重判；入账后不再需要单独保存商品字段。
        put("scene_clues", r.bill.sceneClues.takeIf { r.state == RecordState.REVIEW && it.isNotEmpty() }
            ?.let { JSONArray(it).toString() })
        put("uid", r.uid); put("source", r.capture.source.name); put("origin", r.capture.origin)
        put("raw_text", r.capture.text); put("received_at", r.capture.receivedAt)
        put("amount", r.bill.amountCents); put("direction", r.bill.direction?.name)
        put("merchant", r.bill.merchant); put("category", storedCategory(r.bill))
        put("occurred_at", r.bill.occurredAt); put("transaction_id", r.bill.transactionId)
        put("reliable", if (r.bill.reliable) 1 else 0); put("time_explicit", if (r.bill.timeExplicit) 1 else 0)
        put("state", r.state.name); put("reason", r.reason); put("duplicate_id", r.duplicateId)
        put("note", r.note);put("tags",BillTags.toStorage(r.tags))
        put("requires_reimbursement",if(r.requiresReimbursement)1 else 0)
        put("user_provider",r.userProvider)
        put("account_uid",r.accountUid);put("account_effect",r.accountEffect)
        put("transaction_identities",TransactionIdentities.encode(identities(r)))
        put("refund_provider", r.bill.refund?.provider);put("refund_original", r.bill.refund?.originalAmountCents)
        put("refund_amount", r.bill.refund?.refundedCents);put("refund_mode",r.bill.refund?.mode);put("refund_id",r.bill.refund?.refundId)
    }

    private fun read(c: Cursor): LedgerRecord {
        fun text(key: String) = c.getString(c.getColumnIndexOrThrow(key))
        fun number(key: String) = c.getLong(c.getColumnIndexOrThrow(key))
        fun optionalNumber(key: String): Long? = c.getColumnIndexOrThrow(key).let { if (c.isNull(it)) null else c.getLong(it) }
        fun optionalText(key: String): String? = c.getColumnIndexOrThrow(key).let { if (c.isNull(it)) null else c.getString(it) }
        return LedgerRecord(number("id"), text("uid"), Capture(Source.valueOf(text("source")),
            text("origin"), text("raw_text"), number("received_at")),
            ParsedBill(optionalNumber("amount"), optionalText("direction")?.let(Direction::valueOf),
                text("merchant"), text("category"), number("occurred_at"), optionalText("transaction_id"),
                number("reliable") == 1L, text("reason"), number("time_explicit") == 1L,
                optionalText("refund_provider")?.let { RefundInfo(it,number("refund_original"),number("refund_amount"),text("refund_mode"),optionalText("refund_id")) },
                sceneClues = if (c.getColumnIndex("scene_clues") < 0) emptyList() else optionalText("scene_clues")?.let {
                    val fields = JSONArray(it)
                    List(fields.length()) { index -> fields.getString(index) }
                }.orEmpty()),
            RecordState.valueOf(text("state")), text("reason"), optionalNumber("duplicate_id"), text("note"),
            TransactionIdentities.decode(text("transaction_identities")),BillTags.fromStorage(text("tags")),number("requires_reimbursement")==1L,if(c.getColumnIndex("account_uid")>=0)optionalText("account_uid") else null,if(c.getColumnIndex("account_effect")>=0)number("account_effect") else 0,
            if(c.getColumnIndex("user_provider")>=0)optionalText("user_provider") else null).also { record ->
            if (c.getColumnIndex("edit_revision") >= 0) record.revision = number("edit_revision")
            if (c.getColumnIndex("manual_merchant") >= 0) {
                optionalNumber("manual_merchant")?.let { record.manualMerchantEligible = it == 1L }
            }
        }
    }
}
