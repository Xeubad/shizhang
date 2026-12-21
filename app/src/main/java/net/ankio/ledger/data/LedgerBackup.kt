package net.ankio.ledger.data

import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

data class ValidatedBackup(val records: List<LedgerRecord>, val channels: Map<ChannelSettings.Channel, Boolean>,
    val accounts: List<LedgerAccount> = emptyList(), val categories: List<CustomCategory> = emptyList(),
    val histories:Map<String,List<RestoredCaptureHistory>> = emptyMap(),
    val reimbursement: JSONObject? = null, val defaultAccountUid:String? = null,
    val channelDefaultAccounts:Map<String,String> = emptyMap(),
    val transfers:List<AccountTransfer> = emptyList(),
    val categoryRenames: List<CategoryRename> = emptyList(),
    val categoryIcons: List<CategoryIcon> = emptyList(),
    val merchantProfiles: List<MerchantProfile> = emptyList())

object LedgerBackup {
    const val MAX_BYTES = 16 * 1024 * 1024
    internal const val MAX_RECORDS = 100_000
    private const val MAX_PROFILES = 5_000

    class ProfileLimitExceeded : IllegalArgumentException("商户档案超过 $MAX_PROFILES 份，无法完整备份或恢复")

    private fun validateProfile(profile: MerchantProfile) {
        require(profile.merchantKey.isNotBlank() && profile.merchantKey.length <= 128 &&
            (profile.category.isNotBlank() || profile.category.isEmpty() && profile.source == MerchantProfiles.SOURCE_AUTO) &&
            profile.category.length <= 1024 &&
            profile.merchantName.length <= 1024 && profile.note.length <= 500) { "商户档案字段无效" }
        require(profile.scenes.isEmpty() || MerchantNames.key(profile.merchantName) == profile.merchantKey) { "场景商户标识无效" }
        BillTags.validate(profile.tags)
    }

    internal fun encodeMetadata(store: LedgerStore, records: List<LedgerRecord>, channels: ChannelSettings): JSONObject {
        val profiles = JSONArray()
        val scenes = MerchantScenes.read(store.readableDatabase)
        for (direction in Direction.entries) {
            // 多读一份检测总量溢出，避免将截断后的备份报为成功。
            val remaining = MAX_PROFILES - profiles.length()
            val batch = store.recentProfiles(direction, limit = remaining + 1)
            if (batch.size > remaining) throw ProfileLimitExceeded()
            for (row in batch) {
                val profile = row.copy(scenes = scenes[row.merchantKey to direction].orEmpty())
                validateProfile(profile)
                profiles.put(JSONObject().put("key", profile.merchantKey).put("direction", direction.name)
                    .put("name", profile.merchantName).put("category", profile.category)
                    .put("tags", JSONArray(profile.tags)).put("note", profile.note)
                    .put("source", profile.source).put("updatedAt", profile.updatedAt).apply {
                        if (profile.scenes.isNotEmpty()) put("scenes", MerchantScenes.json(profile.scenes))
                    })
            }
        }
        return JSONObject(encode(records, channels, store.accounts(), store.customCategories(),
            store.defaultAccount()?.uid, store.channelDefaultAccounts(), AccountTransfers(store).list(),
            store.categoryRenames(), store.categoryIcons())).put("merchantProfiles", profiles)
    }

    /** Shared by archive preflight and database restore; no database mutation is needed. */
    internal fun validateHistory(record:LedgerRecord, entries:List<RestoredCaptureHistory>) {
        require(entries.map { it.entry.sequence } == (1..entries.size).toList()) { "识别记录序号不连续" }
        entries.forEach { restored ->
            val entry = restored.entry
            require(entry.kind in formalCaptureHistoryKinds + legacyCaptureHistoryKinds) { "识别历史事件类型不受支持" }
            require(entry.at > 0 && entry.rawText.length <= 32_768 &&
                (restored.image == null || restored.image.isNotEmpty() && restored.image.size <= 5 * 1024 * 1024))
            require(entry.amountCents == null || entry.amountCents in 0..Money.MAX_CENTS)
            require(entry.refundedCents in 0..Money.MAX_CENTS)
            require(entry.refundMode in setOf("cumulative", "single"))
            require(entry.refundId == null || entry.refundId.length in 1..160)
            require(entry.refundAmountCents == null || entry.refundAmountCents in 1..Money.MAX_CENTS)
        }
        val formal = entries.filter { isFormalCaptureHistory(it.entry.kind) }
        if (formal.isEmpty()) return
        val summary = record.bill.refund
        val first = formal.first().entry
        require(first.kind in setOf("payment", "refund_pending", "partial_refund", "full_refund",
            "payment_supplement", "refund_supplement")) { "正式识别历史首条类型无效" }
        if (first.kind == "refund_pending") {
            require(formal.size == 1 && record.state == RecordState.REVIEW && summary != null)
            require(first.amountCents == record.bill.amountCents && first.refundedCents == summary.refundedCents &&
                first.refundMode == summary.mode && first.refundId == summary.refundId &&
                first.refundAmountCents == summary.refundedCents) { "待确认退款历史与汇总不一致" }
        }
        if (first.kind == "payment") {
            require(first.refundedCents == 0L && first.refundId == null && first.refundAmountCents == null)
            if (summary != null) require(first.amountCents == summary.originalAmountCents) { "付款历史与退款汇总不一致" }
        }
        var previousRefund = 0L
        val ids = mutableSetOf<String>()
        val modes = mutableSetOf<String>()
        formal.forEachIndexed { index, restored ->
            val entry = restored.entry
            require(entry.refundedCents >= previousRefund)
            if (entry.kind in setOf("payment_supplement", "refund_supplement")) {
                require(entry.refundedCents == previousRefund &&
                    entry.refundId == null && entry.refundAmountCents == null) {
                    "补充截图不能改变退款金额、单号或金额"
                }
                if (entry.refundedCents > 0) {
                    requireNotNull(summary)
                    require(entry.amountCents == summary.originalAmountCents - entry.refundedCents) { "补充截图净额不一致" }
                }
            } else if (entry.kind in setOf("partial_refund", "full_refund")) {
                requireNotNull(summary) { "退款历史缺少汇总" }
                require(entry.amountCents == summary.originalAmountCents - entry.refundedCents)
                require(entry.refundedCents <= summary.refundedCents && entry.refundMode in setOf("single", "cumulative"))
                if (index == 0) require(entry.refundMode == "cumulative") { "首次入账需要完整累计退款信息" }
                modes.add(entry.refundMode)
                require(modes.size == 1) { "退款口径冲突" }
                if (entry.refundMode == "single") {
                    require(!entry.refundId.isNullOrBlank() && ids.add(entry.refundId))
                    require(entry.refundAmountCents == entry.refundedCents - previousRefund &&
                        entry.refundAmountCents!! > 0) { "单次退款金额不一致" }
                }
            }
            previousRefund = entry.refundedCents
        }
        if (formal.size > 1 || first.kind in setOf("partial_refund", "full_refund", "refund_supplement")) {
            require(previousRefund == (summary?.refundedCents ?: 0L)) { "退款历史与汇总不一致" }
        }
    }
    fun encode(store: LedgerStore, channels: ChannelSettings): String = synchronized(store) {
        val records=store.all()
        val root = encodeMetadata(store, records, channels)
        val histories=JSONObject()
        val grouped=store.captureHistories()
        var imageBytes=0L
        for(record in records) {
            val entries=JSONArray()
            for(entry in grouped[record.id].orEmpty()) {
                val image=store.historyScreenshot(record.id,entry.sequence)
                imageBytes+=(image?.size?:0)
                require(imageBytes*4/3<MAX_BYTES) { "截图超过备份容量，请先调整截图保留范围" }
                entries.put(historyJson(entry)
                    .put("image",image?.let { android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP) }?:JSONObject.NULL))
            }
            if(entries.length()>0)histories.put(record.uid,entries)
        }
        root.put("histories",histories)
        val reimbursement=ReimbursementStore(store.reimbursementContext,store).backupMetadata()
        require(reimbursement.getJSONArray("attachments").length()==0) { "报销原件请使用完整 ZIP 备份" }
        root.put("reimbursement",reimbursement)
        root.toString().also { require(it.toByteArray(Charsets.UTF_8).size<=MAX_BYTES) { "备份及截图超过 16 MB" } }
    }

    /** Only newly imported UUIDs receive history; restoring must not overwrite later local edits. */
    fun restore(store:LedgerStore,backup:ValidatedBackup,originalFiles:Map<String,java.io.File> = emptyMap(),restoreMedia:(LedgerRecord)->Unit={ record ->
        backup.histories[record.uid]?.let { store.restoreHistory(record.id,it) }
    }):Int = restoreBatch(store, backup, originalFiles, null, restoreMedia)

    internal fun restoreBatch(store: LedgerStore, backup: ValidatedBackup, originalFiles: Map<String, java.io.File>,
                              migrationOwners: MutableList<String>?, restoreMedia: (LedgerRecord) -> Unit): Int = synchronized(store) {
        validateChannelDefaults(backup.channelDefaultAccounts,backup.accounts)
        val old=store.activeRecordIdsByUid()
        val hadAccounts=store.accounts().isNotEmpty()
        val db=store.writableDatabase
        val createdOriginals=mutableListOf<java.io.File>()
        var successful=false
        db.beginTransaction()
        try {
            if (migrationOwners != null) store.requireEmptyForMigration(db)
            val count=store.mergeRestored(backup.records,backup.accounts,backup.categories,backup.transfers)
            store.mergeCategoryRenames(backup.categoryRenames)
            store.mergeMerchantProfiles(backup.merchantProfiles)
            store.mergeCategoryIcons(backup.categoryIcons)
            if(!hadAccounts) {
                if(backup.defaultAccountUid!=null)store.setDefaultAccount(backup.defaultAccountUid)
                backup.channelDefaultAccounts.forEach { (channel,uid)->store.setChannelDefaultAccount(channel,uid) }
            }
            for((uid,id) in store.activeRecordIdsByUid())if(uid !in old)restoreMedia(requireNotNull(store.get(id)))
            backup.reimbursement?.let { ReimbursementStore(store.reimbursementContext,store).restoreMetadata(it,originalFiles,createdOriginals) }
            ReimbursementStore.validateStoredRelationships(db)
            if (migrationOwners != null) {
                if (count != backup.records.size) throw LegacyMigration.Mismatch()
                LegacyMigration.reconcile(backup, store.all(), store.accounts(), AccountTransfers(store).list())
            }
            db.setTransactionSuccessful();successful=true;count
        } catch(error:Throwable) {
            // ScreenshotStore uses a separate database. Release all imported owners while
            // the uncommitted history rows still identify them, before rolling back the batch.
            if (migrationOwners == null) store.activeRecordIdsByUid().filterKeys { it !in old }.values.forEach(store::releaseRestoredMedia)
            throw error
        } finally {
            var ended=false
            try { db.endTransaction();ended=true } finally {
                if (!successful || !ended) {
                    try {
                        migrationOwners?.forEach(store::releaseMigrationOwner)
                    } finally {
                        createdOriginals.forEach { check(!it.exists() || it.delete()) { "无法清理本次恢复的临时原件" } }
                    }
                }
            }
        }
    }

    internal fun historyJson(e:RecordCaptureHistory)=JSONObject().put("sequence",e.sequence).put("at",e.at)
        .put("kind",e.kind).put("amountCents",e.amountCents?:JSONObject.NULL).put("refundedCents",e.refundedCents)
        .put("rawText",e.rawText).put("refundMode",e.refundMode).put("refundId",e.refundId?:JSONObject.NULL)
        .put("refundAmountCents",e.refundAmountCents?:JSONObject.NULL).put("image",JSONObject.NULL)

    fun encode(records: List<LedgerRecord>, channels: ChannelSettings,
               accounts: List<LedgerAccount> = emptyList(), categories: List<CustomCategory> = emptyList(), defaultAccountUid:String? = null,
               channelDefaultAccounts:Map<String,String> = emptyMap(), transfers:List<AccountTransfer> = emptyList(),
               categoryRenames: List<CategoryRename> = emptyList(), categoryIcons: List<CategoryIcon> = emptyList()): String {
        validateChannelDefaults(channelDefaultAccounts,accounts)
        val settings = JSONObject()
        ChannelSettings.Channel.entries.forEach { settings.put(it.key, channels.enabled(it)) }
        val array = JSONArray()
        records.forEach { r -> array.put(JSONObject().apply {
            put("uid", r.uid); put("source", r.capture.source.name); put("origin", r.capture.origin)
            put("text", r.capture.text); put("receivedAt", r.capture.receivedAt)
            put("amount", r.bill.amountCents ?: JSONObject.NULL)
            put("direction", r.bill.direction?.name ?: JSONObject.NULL)
            put("merchant", r.bill.merchant); put("category", r.bill.category)
            put("occurredAt", r.bill.occurredAt); put("transactionId", r.bill.transactionId ?: JSONObject.NULL)
            put("reliable", r.bill.reliable); put("timeExplicit", r.bill.timeExplicit)
            put("state", r.state.name); put("reason", r.reason)
            put("note", r.note);put("tags",JSONArray(BillTags.encode(r.tags)));put("requiresReimbursement",r.requiresReimbursement)
            if(r.userProvider!=null)put("userProvider",r.userProvider)
            put("identities",JSONArray(TransactionIdentities.encode(r.identities)))
            put("accountUid",r.accountUid ?: JSONObject.NULL);put("accountEffect",r.accountEffect)
            r.bill.refund?.let { refund -> put("refund",JSONObject().put("provider",refund.provider)
                .put("originalAmountCents",refund.originalAmountCents).put("refundedCents",refund.refundedCents)
                .put("mode",refund.mode).put("refundId",refund.refundId?:JSONObject.NULL)) }
        }) }
        val accountArray = JSONArray()
        accounts.forEach { account ->
            account.validate()
            accountArray.put(JSONObject().put("uid", account.uid).put("name", account.name)
                .put("description", account.description).put("amountCents", account.amountCents)
                .put("kind", account.kind).put("type", account.type.name).put("includedInAssets",account.includedInAssets))
        }
        val custom = JSONObject()
        Direction.entries.forEach { direction ->
            val values = JSONArray()
            categories.filter { it.direction == direction }.forEach {
                it.validate()
                values.put(JSONObject().put("name", it.name).put("parent", it.parent ?: JSONObject.NULL))
            }
            custom.put(if (direction == Direction.EXPENSE) "expense" else "income", values)
        }
        val accountsByUid=accounts.associateBy { it.uid }
        require(transfers.map { it.uid }.distinct().size==transfers.size) { "转账标识重复" }
        val transferArray=JSONArray()
        transfers.forEach { value ->
            value.validate()
            val from=requireNotNull(accountsByUid[value.fromUid]) { "转出账户不存在" }
            val to=requireNotNull(accountsByUid[value.toUid]) { "转入账户不存在" }
            transferArray.put(JSONObject().put("uid",value.uid).put("fromUid",value.fromUid).put("toUid",value.toUid)
                .put("amountCents",value.amountCents).put("occurredAt",value.occurredAt).put("note",value.note)
                .put("fromEffect",AccountTransfers.effect(from.type,value.amountCents,true))
                .put("toEffect",AccountTransfers.effect(to.type,value.amountCents,false)))
        }
        return JSONObject().put("format", "simple-ledger").put("version", 9)
            .put("channels", settings).put("records", array).put("accounts", accountArray)
            .put("customCategories", custom).put("defaultAccountUid",defaultAccountUid?:JSONObject.NULL)
            .put("channelDefaultAccounts",JSONObject(channelDefaultAccounts)).put("transfers",transferArray)
            .apply {
                // 可选字段让旧备份仍可读取，账单本身始终保存原始分类路径。
                if (categoryIcons.isNotEmpty()) put("categoryIcons", JSONArray(categoryIcons.map {
                    JSONObject().put("direction", it.direction.name).put("path", it.path).put("icon", it.icon)
                }))
                if (categoryRenames.isNotEmpty()) put("categoryNames", JSONArray(categoryRenames.map {
                    JSONObject().put("direction", it.direction.name).put("path", it.path).put("name", it.name)
                }))
            }.toString(2)
    }

    private fun validateChannelDefaults(defaults:Map<String,String>,accounts:List<LedgerAccount>) {
        defaults.forEach { (channel,uid)->
            require(channel in setOf("wechat","alipay")) { "不支持的默认账户支付渠道" }
            require(UUID.fromString(uid).toString()==uid && accounts.any { it.uid==uid }) { "支付渠道默认账户不存在或标识无效" }
        }
    }

    fun decode(stream: InputStream): ValidatedBackup {
        val source = readLegacyJson(stream)
        val media = LegacyJsonMedia()
        return decodeLegacyJson(source) { encoded -> media.check(encoded) }
    }

    internal fun readLegacyJson(stream: InputStream): LegacyJsonDocument {
        val buffer = ByteArray(8192)
        val collected = ByteArrayOutputStream()
        while (true) {
            val count = stream.read(buffer)
            if (count == -1) break
            require(collected.size() + count <= MAX_BYTES) { "备份文件超过 16 MB" }
            collected.write(buffer, 0, count)
        }
        val bytes = collected.toByteArray()
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("备份含无效或截断的 UTF-8 字节")
        }
        require('\u0000' !in text && text.trimStart().startsWith('{')) { "备份不是 JSON 对象" }
        val tokens = JSONTokener(text)
        val root = JSONObject(tokens)
        require(tokens.nextClean() == '\u0000') { "JSON 对象后还有内容" }
        val version = validatedVersion(root)
        val caps = LegacyJsonCapabilities(version)
        validateLegacyFields(root, caps)
        return LegacyJsonDocument(root, caps, bytes.migrationHash())
    }

    private fun validateLegacyFields(root: JSONObject, caps: LegacyJsonCapabilities) {
        fun emptyArray(key: String) {
            require(!root.has(key) || root.isNull(key) || root.optJSONArray(key)?.length() == 0) { "备份版本与 $key 数据不符" }
        }
        fun emptyObject(key: String) {
            require(!root.has(key) || root.optJSONObject(key)?.length() == 0) { "备份版本与 $key 数据不符" }
        }
        if (!caps.accounts) {
            emptyArray("accounts")
            if (root.has("customCategories") && !root.isNull("customCategories")) {
                val categories = root.optJSONObject("customCategories") ?: error("备份版本与自建分类不符")
                require(categories.keys().asSequence().all { it in setOf("expense", "income") &&
                    categories.optJSONArray(it)?.length() == 0 }) { "备份版本与自建分类不符" }
            }
        }
        if (!caps.accountLinks) {
            require(root.isNull("defaultAccountUid")) { "备份版本与默认账户不符" }
            val records = root.getJSONArray("records")
            require(records.length() <= MAX_RECORDS) { "备份记录过多" }
            for (index in 0 until records.length()) {
                val record = records.getJSONObject(index)
                val effect = record.opt("accountEffect")
                require(record.isNull("accountUid") && (!record.has("accountEffect") || effect == 0 || effect == 0L)) {
                    "备份版本与账单账户关联不符"
                }
            }
        }
        if (!caps.channelDefaults) emptyObject("channelDefaultAccounts")
        if (!caps.transfers) {
            emptyArray("transfers")
            if (caps.accounts) {
                val accounts = root.getJSONArray("accounts")
                require(accounts.length() <= 10_000) { "备份账户过多" }
                for (index in 0 until accounts.length()) {
                    val account = accounts.getJSONObject(index)
                    require(!account.has("includedInAssets") || account.get("includedInAssets") == true) {
                        "备份版本与计入资产开关不符"
                    }
                }
            }
        }
        require(!root.has("histories") || root.isNull("histories") || root.optJSONObject("histories") != null) { "截图历史格式错误" }
    }

    internal fun decodeLegacyJson(document: LegacyJsonDocument, imageDecoder: (String) -> ByteArray?): ValidatedBackup {
        val backup = decodeMetadata(document.root, imageDecoder)
        LegacyMigration.validateReferences(backup)
        backup.records.forEach { row -> backup.histories[row.uid]?.let { validateHistory(row, it) } }
        return backup
    }

    internal fun validatedVersion(root: JSONObject): Int {
        val version = root.get("version")
        require(root.get("format") == "simple-ledger" && version is Int && version in 1..9) { "备份格式或版本不支持" }
        return version
    }

    /** Reuse the legacy schema validation for ZIP metadata, whose image bytes live separately. */
    internal fun decodeMetadata(root: JSONObject, imageDecoder: ((String) -> ByteArray?)? = null): ValidatedBackup {
        val version = validatedVersion(root)
        val array = root.getJSONArray("records")
        require(array.length() <= MAX_RECORDS) { "备份记录过多" }
        val uids = mutableSetOf<String>()
        val records = (0 until array.length()).map { index ->
            val obj = array.getJSONObject(index)
            fun text(key: String, max: Int = 1024): String = ((obj.get(key) as? String)
                ?: error("字段类型错误：$key")).also { require(it.length <= max) { "字段过长：$key" } }
            fun integer(key: String): Long {
                val value = obj.get(key)
                require(value is Int || value is Long) { "字段必须是整数：$key" }
                return (value as Number).toLong()
            }
            fun positiveTime(key: String) = integer(key).also { require(it in 1..4_102_444_800_000L) { "时间格式错误" } }
            fun bool(key: String) = (obj.get(key) as? Boolean) ?: error("开关格式错误：$key")
            val uid = text("uid", 36)
            require(UUID.fromString(uid).toString() == uid && uids.add(uid)) { "账单标识错误或重复" }
            val amount = if (obj.isNull("amount")) null else integer("amount")
            require(!obj.has("refund") || obj.optJSONObject("refund") != null) { "退款信息格式错误" }
            val refund=obj.optJSONObject("refund")?.let { r ->
                fun cents(key:String):Long { val v=r.get(key);require(v is Long || v is Int);return (v as Number).toLong() }
                RefundInfo(r.getString("provider"),cents("originalAmountCents"),cents("refundedCents"),
                    r.optString("mode","cumulative"),if(r.isNull("refundId"))null else r.getString("refundId")).also {
                    require(it.provider in setOf("wechat","alipay") && it.originalAmountCents in 1..Money.MAX_CENTS &&
                        it.refundedCents in 1..it.originalAmountCents && it.mode in setOf("cumulative","single")) { "退款信息无效" }
                    require(it.mode!="single" || !it.refundId.isNullOrBlank()) { "退款单号缺失" }
                    require((it.refundId?.length?:0)<=160) { "退款单号过长" }
                }
            }
            require(amount == null || amount in 1..Money.MAX_CENTS || amount==0L && refund!=null && refund.refundedCents==refund.originalAmountCents) { "账单金额无效" }
            val direction = if (obj.isNull("direction")) null else Direction.valueOf(text("direction"))
            val state = RecordState.valueOf(text("state"))
            if(refund!=null)require(direction==Direction.EXPENSE && (state!=RecordState.POSTED || amount==refund.originalAmountCents-refund.refundedCents)) { "退款净额不一致" }
            require(state != RecordState.POSTED || amount != null && direction != null) { "已入账记录缺少金额或收支类型" }
            val tags=if(version>=4)BillTags.decode(obj.getJSONArray("tags").toString()) else emptyList()
            val reimbursement=if(version>=5)bool("requiresReimbursement") else BillTags.LEGACY_REIMBURSEMENT in tags
            val capture=Capture(Source.valueOf(text("source")), text("origin"), text("text", 32_768), positiveTime("receivedAt"))
            val userProvider=if(obj.isNull("userProvider")) null else text("userProvider",7).also {
                require(it in setOf("wechat","alipay") && capture.source==Source.IMAGE && capture.origin=="share") { "支付渠道无效" }
            }
            LedgerRecord(uid = uid,
                capture = capture,
                bill = ParsedBill(amount, direction, text("merchant"), text("category"), positiveTime("occurredAt"),
                    if (obj.isNull("transactionId")) null else text("transactionId"), bool("reliable"), text("reason"), bool("timeExplicit"),refund),
                state = state, reason = text("reason"), note = text("note", 500), tags=tags-BillTags.LEGACY_REIMBURSEMENT,requiresReimbursement=reimbursement,
                identities=obj.optJSONArray("identities")?.let { TransactionIdentities.decode(it.toString()) } ?: emptyList(),
                userProvider=userProvider,
                accountUid=if(version>=6 && !obj.isNull("accountUid"))text("accountUid",36) else null,
                accountEffect=if(version>=6)integer("accountEffect").also { require(it in -Money.MAX_CENTS..Money.MAX_CENTS) } else 0)
        }
        val settings = root.getJSONObject("channels")
        val channels = ChannelSettings.Channel.entries.associateWith { channel ->
            if(channel!=ChannelSettings.Channel.OCR) false
            else (settings.get(channel.key) as? Boolean) ?: error("渠道设置格式错误")
        }
        val accounts = if (version == 1) emptyList() else {
            val arrayOfAccounts = root.getJSONArray("accounts")
            require(arrayOfAccounts.length() <= 10_000) { "备份账户过多" }
            val accountUids = mutableSetOf<String>()
            (0 until arrayOfAccounts.length()).map { index ->
                val obj = arrayOfAccounts.getJSONObject(index)
                fun text(key: String, max: Int): String = ((obj.get(key) as? String)
                    ?: error("账户字段类型错误：$key")).also { require(it.length <= max) { "账户字段过长：$key" } }
                val amount = obj.get("amountCents")
                require(amount is Int || amount is Long) { "账户余额必须为整数分" }
                val account = LedgerAccount(uid = text("uid", 36), name = text("name", 40),
                    description = text("description", 80), amountCents = (amount as Number).toLong(),
                    kind = text("kind", 16), type = AccountType.valueOf(text("type", 16)),
                    includedInAssets=if(version>=8 && obj.has("includedInAssets"))(obj.get("includedInAssets") as? Boolean ?: error("计入资产开关格式错误")) else true)
                account.validate()
                require(accountUids.add(account.uid)) { "账户标识重复" }
                account
            }
        }
        val defaultAccountUid=if(version>=6 && !root.isNull("defaultAccountUid"))root.getString("defaultAccountUid") else null
        require(defaultAccountUid==null || accounts.any { it.uid==defaultAccountUid }) { "默认账户不存在" }
        val channelDefaultAccounts=if(version>=7 && root.has("channelDefaultAccounts")) {
            val defaults=root.getJSONObject("channelDefaultAccounts")
            defaults.keys().asSequence().associateWith { defaults.get(it) as? String ?: error("支付渠道默认账户格式错误") }
        }else emptyMap()
        validateChannelDefaults(channelDefaultAccounts,accounts)
        val accountsByUid=accounts.associateBy { it.uid }
        val transfers=if(version>=8) {
            val values=root.getJSONArray("transfers")
            require(values.length()<=100_000) { "备份转账记录过多" }
            val transferUids=mutableSetOf<String>()
            (0 until values.length()).map { index ->
                val obj=values.getJSONObject(index)
                fun integer(key:String):Long {
                    val value=obj.get(key);require(value is Int || value is Long) { "转账字段必须为整数：$key" }
                    return (value as Number).toLong()
                }
                fun text(key:String):String=obj.get(key) as? String ?: error("转账字段格式错误：$key")
                val transfer=AccountTransfer(text("uid"),text("fromUid"),text("toUid"),integer("amountCents"),integer("occurredAt"),text("note"))
                transfer.validate()
                require(transferUids.add(transfer.uid)) { "转账标识重复" }
                val from=requireNotNull(accountsByUid[transfer.fromUid]) { "转出账户不存在" }
                val to=requireNotNull(accountsByUid[transfer.toUid]) { "转入账户不存在" }
                require(integer("fromEffect")==AccountTransfers.effect(from.type,transfer.amountCents,true) &&
                    integer("toEffect")==AccountTransfers.effect(to.type,transfer.amountCents,false)) { "转账余额关联不一致" }
                transfer
            }
        } else emptyList()
        for(record in records) {
            val account=record.accountUid?.let { uid->accountsByUid[uid] ?: error("关联账户不存在") }
            val signed=if(record.bill.direction==Direction.EXPENSE)-(record.bill.amountCents?:0) else record.bill.amountCents?:0
            val expected=if(record.state!=RecordState.POSTED || account==null)0L else if(account.type==AccountType.LIABILITY)-signed else signed
            require(record.accountEffect==expected) { "账户余额关联不一致" }
        }
        val categories = if (version == 1) emptyList() else {
            val custom = root.getJSONObject("customCategories")
            Direction.entries.flatMap { direction ->
                val key = if (direction == Direction.EXPENSE) "expense" else "income"
                val names = custom.getJSONArray(key)
                require(names.length() <= 1_000) { "备份分类过多" }
                val unique = mutableSetOf<String>()
                (0 until names.length()).map { index ->
                    // v9 起自定义分类带 parent；旧备份仍是纯名称，按一级处理。
                    val value = names.get(index)
                    val category = if (version >= 9) {
                        val obj = value as? JSONObject ?: error("分类名称格式错误")
                        CustomCategory(obj.getString("name"), direction,
                            if (obj.isNull("parent")) null else obj.getString("parent"))
                    } else CustomCategory(value as? String ?: error("分类名称格式错误"), direction)
                    category.also {
                        it.validate()
                        require(unique.add(it.name)) { "分类名称重复" }
                    }
                }
            }
        }
        val histories=mutableMapOf<String,List<RestoredCaptureHistory>>()
        root.optJSONObject("histories")?.let { all ->
            require(all.length()<=records.size)
            for(uid in all.keys()) {
                require(uid in uids) { "截图没有关联账单" }
                val entries=all.getJSONArray(uid);require(entries.length()<=1000)
                histories[uid]=(0 until entries.length()).map { index ->
                    val e=entries.getJSONObject(index)
                    fun num(key:String):Long { val v=e.get(key);require(v is Int || v is Long);return (v as Number).toLong() }
                    val sequence=num("sequence");require(sequence==(index+1).toLong() && sequence<=Int.MAX_VALUE.toLong())
                    val at=num("at");require(at in 1..4_102_444_800_000L)
                    val kind=e.getString("kind");require(kind in formalCaptureHistoryKinds + legacyCaptureHistoryKinds)
                    val amount=if(e.isNull("amountCents"))null else num("amountCents");require(amount==null || amount in 0..Money.MAX_CENTS)
                    val refunded=num("refundedCents");require(refunded in 0..Money.MAX_CENTS)
                    val raw=e.getString("rawText");require(raw.length<=32_768)
                    val mode=e.optString("refundMode","cumulative");require(mode in setOf("cumulative","single"))
                    val refundId=if(e.isNull("refundId"))null else e.getString("refundId");require(refundId==null || refundId.length in 1..160)
                    val refundAmount=if(e.isNull("refundAmountCents"))null else num("refundAmountCents");require(refundAmount==null || refundAmount in 1..Money.MAX_CENTS)
                    val hasImage = !e.isNull("image")
                    val image = if (!hasImage) null else {
                        requireNotNull(imageDecoder) { "ZIP 历史不得包含内嵌图" }(
                            e.get("image") as? String ?: error("历史截图 Base64 类型错误"))
                    }
                    RestoredCaptureHistory(RecordCaptureHistory(sequence.toInt(),at,kind,amount,refunded,raw,hasImage,mode,refundId,refundAmount),image)
                }
            }
        }
        val reimbursement=if(root.has("reimbursement"))ReimbursementStore.validateBackup(root.getJSONObject("reimbursement"),records) else null
        val renames = if (!root.has("categoryNames")) emptyList() else {
            val values = root.getJSONArray("categoryNames")
            require(values.length() <= Direction.entries.sumOf { CategoryCatalog.builtInNames(it).size }) { "备份分类过多" }
            val seen = mutableSetOf<Pair<Direction, String>>()
            (0 until values.length()).map { index ->
                val item = values.getJSONObject(index)
                CategoryRename(Direction.valueOf(item.getString("direction")), item.getString("path"), item.getString("name")).also {
                    it.validate()
                    require(seen.add(it.direction to it.path)) { "备份分类重复" }
                }
            }
        }
        val icons = if (!root.has("categoryIcons")) emptyList() else {
            val entries = root.getJSONArray("categoryIcons")
            require(entries.length() <= categories.size + Direction.entries.sumOf { CategoryCatalog.builtInNames(it).size }) { "备份分类图标过多" }
            val seen = mutableSetOf<Pair<Direction, String>>()
            (0 until entries.length()).map { index ->
                val item = entries.getJSONObject(index)
                CategoryIcon(Direction.valueOf(item.getString("direction")), item.getString("path"), item.getString("icon")).also {
                    it.validate()
                    require(seen.add(it.direction to it.path)) { "备份分类图标重复" }
                }
            }
        }
        // 老备份没有这一节：缺省为空，不回退也不报错。
        val profiles = if (!root.has("merchantProfiles")) emptyList() else {
            val entries = requireNotNull(root.optJSONArray("merchantProfiles")) { "商户档案格式错误" }
            if (entries.length() > MAX_PROFILES) throw ProfileLimitExceeded()
            val seen = mutableSetOf<Pair<String, Direction>>()
            (0 until entries.length()).map { index ->
                val obj = requireNotNull(entries.optJSONObject(index)) { "商户档案格式错误" }
                fun text(field: String, default: String? = null): String {
                    if (!obj.has(field) && default != null) return default
                    return requireNotNull(obj.opt(field) as? String) { "商户档案字段无效：$field" }
                }
                val key = text("key")
                val direction = Direction.valueOf(text("direction"))
                require(seen.add(key to direction)) { "商户档案重复" }
                val tags = if (obj.has("tags")) BillTags.decode(obj.getJSONArray("tags").toString()) else emptyList()
                MerchantProfile(
                    merchantKey = key,
                    direction = direction,
                    merchantName = text("name", ""),
                    category = text("category"),
                    tags = tags,
                    note = text("note", ""),
                    source = text("source", MerchantProfiles.SOURCE_USER).ifBlank { MerchantProfiles.SOURCE_USER },
                    updatedAt = obj.optLong("updatedAt", 0L),
                    scenes = MerchantScenes.decode(obj),
                ).also(::validateProfile)
            }
        }
        return ValidatedBackup(records, channels, accounts, categories,histories,reimbursement,defaultAccountUid,channelDefaultAccounts,transfers,renames,icons,profiles)
    }
}
