package net.ankio.ledger.data

import android.graphics.BitmapFactory
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal data class MigrationTotal(val count: Int, val cents: Long)
internal data class MigrationMedia(val path: String, val sha256: String, val length: Long, val references: Int)
internal val migrationExclusions = listOf("凭据", "权限", "授权状态", "回收站实体", "恢复期限")

internal class ImportPreview internal constructor(
    val format: String, val version: Int, val sourceHash: String,
    val sections: Map<String, String>, val issues: List<String>,
    val assets: Map<String, Long> = emptyMap(), val counts: Map<String, MigrationTotal> = emptyMap(),
    val refunds: Map<String, Long> = emptyMap(), val transfers: Map<String, Long> = emptyMap(),
    val attachmentManifest: List<MigrationMedia> = emptyList(), val duplicateRecords: Int = 0,
    private val verified: String? = null
) {
    val excluded = migrationExclusions
    // 每次规划取得独立副本。媒体仅凭路径、摘要与长度引用，提交时须重新读取原包。
    internal fun manifest() = JSONObject(checkNotNull(verified))
}

internal fun JSONObject.rows(key: String): List<JSONObject> {
    if (!has(key)) return emptyList()
    val array = getJSONArray(key)
    return List(array.length()) { array.getJSONObject(it) }
}
internal fun JSONObject.namesSet() = keys().asSequence().toSet()
internal fun JSONObject.textOrNull(key: String) = if (isNull(key)) null else get(key) as String
internal fun JSONObject.integer(key: String): Long {
    val value = get(key)
    require(value is Int || value is Long)
    return (value as Number).toLong()
}
internal fun ByteArray.migrationHex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun ByteArray.migrationHash() = MessageDigest.getInstance("SHA-256").digest(this).migrationHex()
internal fun canonicalJson(value: Any?): String = when (value) {
    is JSONObject -> value.namesSet().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + canonicalJson(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

internal object ArchiveManifest {
    internal const val MAX_ZIP = 544L * 1024 * 1024
    private const val MANIFEST = "manifest.json"
    private val pathPattern = Regex("(images|originals)/([0-9a-f]{64})\\.bin")
    private val legacy = setOf("records", "accounts", "customCategories", "defaultAccountUid",
        "channelDefaultAccounts", "transfers", "histories", "reimbursement", "categoryNames",
        "categoryIcons", "merchantProfiles", "channels")
    internal val sections = legacy + setOf("monthlyBudgetCents", "categoryOrder", "categoryArchive",
        "merchantChoices", "forgottenThrough", "confirmedAliases", "resultPopup", "attachmentManifest")

    fun inspect(input: InputStream, cacheDir: File): ImportPreview = withArchive(input, cacheDir) {
        inspectZip(it, cacheDir.usableSpace, ::checkImage)
    }

    internal fun <T> withArchive(input: InputStream, cacheDir: File, action: (File) -> T): T =
        MigrationInputCache(cacheDir).capture(input, SourceKind.ZIP).use { action(it.file) }

    internal fun checkImage(bytes: ByteArray) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..32768 && bounds.outHeight in 1..32768)
        val options = BitmapFactory.Options().apply {
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 1024) {
                inSampleSize = inSampleSize.coerceAtLeast(1) * 2
            }
        }
        requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).recycle()
    }

    internal fun inspectZip(file: File, available: Long, imageCheck: (ByteArray) -> Unit): ImportPreview {
        var section = "archive"
        var format = ""
        var version = 0
        var hash = ""
        val states = linkedMapOf<String, String>()
        try {
            require(file.length() in 1..MAX_ZIP)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(32768)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            hash = digest.digest().migrationHex()
            val files = linkedMapOf<String, MigrationMedia>()
            var manifest: JSONObject? = null
            var total = 0L
            ZipFile(file).use { zip ->
                require(zip.size() in 1..LedgerArchive.MAX_ATTACHMENTS + 1)
                val seen = hashSetOf<String>()
                for (entry in zip.entries()) {
                    section = "archive"
                    val path = entry.name
                    require(!entry.isDirectory && seen.add(path))
                    val match = pathPattern.matchEntire(path)
                    require(match != null || path == MANIFEST)
                    section = match?.groupValues?.get(1) ?: "archive"
                    val limit = when (section) {
                        "images" -> LedgerArchive.MAX_IMAGE_BYTES.toLong()
                        "originals" -> ReimbursementStore.MAX_ATTACHMENT_BYTES
                        else -> LedgerArchive.MAX_MANIFEST_BYTES.toLong()
                    }
                    require(entry.size in 1..limit)
                    total += entry.size
                    require(total <= LedgerArchive.MAX_TOTAL_BYTES)
                    if (total > available) {
                        section = "space"
                        error("暂存空间不足")
                    }
                    val data = readEntry(zip, entry)
                    if (match == null) {
                        manifest = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
                    } else {
                        val sha = data.migrationHash()
                        require(sha == match.groupValues[2])
                        if (section == "images") imageCheck(data)
                        files[path] = MigrationMedia(path, sha, entry.size, 0)
                    }
                }
            }
            section = "archive"
            val root = requireNotNull(manifest)
            require(root.namesSet() == setOf("format", "version", "ledger", "merchantIcons"))
            section = "version"
            require(root.get("format") == "simple-ledger-archive" && root.get("version") == 1)
            val ledger = root.getJSONObject("ledger")
            format = ledger.get("format") as String
            version = ledger.get("version") as Int
            require(format == "simple-ledger" && version in 1..10)
            section = "currency"
            checkCurrency(ledger)
            if (version == 10) require(ledger.get("currency") == "CNY")
            section = "sections"
            val keys = ledger.namesSet() - setOf("format", "version", "currency")
            if (version == 10) {
                val declared = ledger.getJSONArray("sections")
                require(keys == sections + "sections" && declared.length() == sections.size)
                require(List(declared.length()) { declared.get(it) as String }.toSet() == sections)
                validateV10Fields(ledger)
            } else require(legacy.containsAll(keys))
            sections.forEach { key ->
                val exists = ledger.has(key) && !(version == 1 && key in setOf("accounts", "customCategories")) &&
                    !(version < 8 && key == "transfers")
                states[key] = if (exists) "PRESENT" else "MISSING"
            }
            section = "records"
            val decoded = decode(ledger)
            val backup = decoded.first
            section = "categories"
            validateDirectory(backup, ledger)
            if (version == 10) {
                section = "resultPopup"
                validatePopup(ledger.getJSONObject("resultPopup"))
                section = "monthlyBudgetCents"
                require(ledger.integer(section) in 0..Money.MAX_CENTS)
                section = "attachmentManifest"
                val entries = ledger.rows(section)
                require(entries.size == files.size && entries.map { it.getString("path") }.toSet() == files.keys)
                entries.forEach {
                    val media = files.getValue(it.getString("path"))
                    require(it.integer("length") == media.length && it.get("sha256") == media.sha256)
                }
            }
            section = "images"
            val refs = mutableMapOf<String, Int>()
            fun reference(path: String) {
                require(path in files)
                refs[path] = refs.getOrDefault(path, 0) + 1
            }
            val icons = root.getJSONObject("merchantIcons")
            val recordIds = backup.records.map { it.uid }.toSet()
            for (uid in icons.keys()) {
                require(uid in recordIds)
                reference("images/${icons.get(uid)}.bin")
            }
            ledger.optJSONObject("histories")?.let { histories ->
                for (uid in histories.keys()) histories.rows(uid).forEach { entry ->
                    entry.textOrNull("asset")?.let { reference("images/$it.bin") }
                }
            }
            require(files.keys.none { it.startsWith("images/") && it !in refs })
            section = "originals"
            backup.reimbursement?.rows("attachments")?.forEach {
                val path = "originals/${it.getString("sha256")}.bin"
                require(path !in refs && files[path]?.length == it.integer("size"))
                reference(path)
            }
            require(refs.keys == files.keys)
            val media = files.values.map { it.copy(references = refs.getValue(it.path)) }
            val assets = backup.accounts.groupBy { it.type.name }.mapValues { (_, rows) -> rows.sumOf { it.amountCents } }
            return ImportPreview(format, version, hash, states, emptyList(), assets,
                recordTotals(ledger.rows("records")), refundTotals(ledger.rows("records")),
                if (version >= 8) transferTotals(ledger.rows("transfers")) else emptyMap(),
                media, decoded.second, root.toString())
        } catch (e: Exception) {
            if (section == "records" && listOf("转账", "转出", "转入").any { e.message?.contains(it) == true }) {
                section = "transfers"
            }
            val unsupported = section in setOf("currency", "version")
            states[section] = if (unsupported) "UNSUPPORTED" else "CORRUPT"
            val reason = when (section) {
                "space" -> "暂存空间不足"
                "currency" -> "仅支持人民币"
                "version" -> "不支持此格式或版本"
                else -> if (e is LegacyMigration.Conflict) "同一账单标识对应不同内容" else "备份校验失败（$section）"
            }
            return ImportPreview(format, version, hash, states, listOf(reason))
        }
    }

    internal fun readEntry(zip: ZipFile, entry: ZipEntry): ByteArray {
        val bytes = ByteArray(entry.size.toInt())
        zip.getInputStream(entry).use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val count = input.read(bytes, offset, bytes.size - offset)
                require(count > 0)
                offset += count
            }
            require(input.read() == -1)
        }
        require(CRC32().apply { update(bytes) }.value == entry.crc)
        return bytes
    }

    private fun checkCurrency(value: Any?, depth: Int = 0) {
        require(depth < 32)
        when (value) {
            is JSONObject -> for (key in value.keys()) {
                if (key == "currency") require(value.get(key) == "CNY")
                checkCurrency(value.get(key), depth + 1)
            }
            is JSONArray -> for (i in 0 until value.length()) checkCurrency(value.get(i), depth + 1)
        }
    }

    internal fun decode(ledger: JSONObject): Pair<ValidatedBackup, Int> {
        ledger.optJSONObject("histories")?.let { histories ->
            for (uid in histories.keys()) require(histories.rows(uid).all { it.isNull("image") })
        }
        val version = ledger.getInt("version")
        // 仅投影公共字段供旧校验器读取，新能力由本入口独立校验。
        if (version == 10) ledger.put("version", 9)
        try {
            val preview = LegacyMigration.prepare(ledger)
            val backup = LedgerBackup.decodeMetadata(ledger)
            LegacyMigration.validateReferences(backup)
            backup.records.forEach { row -> backup.histories[row.uid]?.let { LedgerBackup.validateHistory(row, it) } }
            return backup to preview.duplicates
        } finally {
            ledger.put("version", version)
        }
    }

    // 预览会保留清单供重导出，不能把旧解码器忽略的扩展字段原样带出。
    internal fun validateV10Fields(ledger: JSONObject) {
        fun JSONObject.allow(fields: String) {
            require(fields.split(' ').containsAll(namesSet()))
        }
        fun rowsAllowed(section: String, fields: String) {
            ledger.rows(section).forEach { it.allow(fields) }
        }
        ledger.getJSONObject("channels").allow("ocr sms page notification")
        ledger.getJSONObject("channelDefaultAccounts").allow("wechat alipay")
        val categories = ledger.getJSONObject("customCategories")
        categories.allow("expense income")
        for (direction in categories.namesSet()) categories.rows(direction).forEach { it.allow("name parent") }
        rowsAllowed("accounts", "uid name description kind amountCents includedInAssets type")
        rowsAllowed("transfers", "uid fromUid toUid amountCents occurredAt note fromEffect toEffect")
        rowsAllowed("merchantProfiles", "key direction name category tags note source updatedAt scenes")
        ledger.rows("merchantProfiles").forEach { profile -> profile.rows("scenes").forEach { it.allow("id keywords path") } }
        rowsAllowed("categoryOrder", "direction parent names")
        rowsAllowed("categoryArchive", "direction path selfArchived")
        rowsAllowed("categoryNames", "direction path name")
        rowsAllowed("categoryIcons", "direction path icon")
        rowsAllowed("merchantChoices", "key direction path source recordUid at name mode")
        rowsAllowed("forgottenThrough", "key direction at name")
        rowsAllowed("confirmedAliases", "alias brand confirmed direction")
        rowsAllowed("attachmentManifest", "path length sha256")
        val histories = ledger.getJSONObject("histories")
        for (uid in histories.namesSet()) histories.rows(uid).forEach {
            it.allow("sequence at kind amountCents refundedCents rawText refundMode refundId refundAmountCents image asset")
        }
        for (row in ledger.rows("records")) {
            row.allow("uid source origin text receivedAt amount direction merchant occurredAt category transactionId " +
                "reliable timeExplicit state reason note tags requiresReimbursement identities accountUid accountEffect refund userProvider")
            if (!row.isNull("refund")) row.getJSONObject("refund").allow("provider originalAmountCents refundedCents mode refundId")
            row.rows("identities").forEach { it.allow("scope value") }
        }
    }

    private fun validateDirectory(backup: ValidatedBackup, ledger: JSONObject) {
        val paths = mutableMapOf<Pair<Direction, String>, String?>()
        for (direction in Direction.entries) for (group in CategoryCatalog.groups(direction)) {
            paths[direction to group.name] = null
            group.children.forEach { paths[direction to "${group.name}/$it"] = group.name }
        }
        for (cat in backup.categories.sortedBy { it.parent != null }) {
            val path = cat.parent?.let { "$it/${cat.name}" } ?: cat.name
            require(cat.direction to path !in paths)
            cat.parent?.let { require(cat.direction to it in paths && paths[cat.direction to it] == null) }
            paths[cat.direction to path] = cat.parent
        }
        val records = backup.records.associateBy { it.uid }
        for (key in listOf("categoryOrder", "categoryArchive", "categoryIcons", "categoryNames",
            "merchantChoices", "forgottenThrough", "confirmedAliases")) {
            val seen = hashSetOf<Pair<String, String?>>()
            val entries = ledger.rows(key)
            require(entries.size <= 100_000)
            for (item in entries) {
                if (key == "confirmedAliases") {
                    require(item.get("confirmed") == true && item.getString("brand").isNotBlank())
                    val alias = item.getString("alias")
                    val scope = item.textOrNull("direction")?.let { Direction.valueOf(it).name }
                    require(alias.isNotBlank() && alias != item.getString("brand") && seen.add(alias to scope))
                    continue
                }
                val direction = Direction.valueOf(item.getString("direction"))
                val path = item.textOrNull("path")
                val identity = when (key) {
                    "categoryOrder" -> item.textOrNull("parent")
                    "forgottenThrough", "merchantChoices" -> item.getString("key").also { require(it.isNotBlank()) }
                    else -> path
                }
                require(seen.add(direction.name to identity))
                if (key == "merchantChoices" && item.optString("mode") == "AUTO") require(path == "")
                else if (key !in setOf("categoryOrder", "forgottenThrough")) require(direction to requireNotNull(path) in paths)
                when (key) {
                    "categoryOrder" -> {
                        if (identity != null) require(direction to identity in paths && paths[direction to identity] == null)
                        val names = item.getJSONArray("names")
                        val unique = hashSetOf<String>()
                        for (index in 0 until names.length()) {
                            val name = names.get(index) as String
                            val ordered = direction to (identity?.let { "$it/$name" } ?: name)
                            require(unique.add(name) && ordered in paths && paths[ordered] == identity)
                        }
                    }
                    "categoryArchive" -> {
                        val archived = item.get("selfArchived") as Boolean
                        require(!archived || !CategoryState.isLocked(direction, requireNotNull(path)))
                    }
                    "merchantChoices" -> {
                        require(item.get("source") == "user" && item.integer("at") > 0)
                        if (item.isNull("recordUid")) {
                            require(item.getString("mode") in setOf("SET", "AUTO"))
                            require(MerchantNames.key(item.getString("name")) == identity)
                        } else {
                            val record = records.getValue(item.getString("recordUid"))
                            require(record.bill.direction == direction && record.bill.category == path)
                            require(item.optString("mode", "SET") == "SET")
                        }
                    }
                    "forgottenThrough" -> require(item.integer("at") >= 0)
                }
            }
        }
        if (ledger.getInt("version") == 10) {
            require(ledger.rows("merchantProfiles").all { it.get("source") in setOf("user", "auto") && it.integer("updatedAt") >= 0 })
            require(backup.merchantProfiles.all { profile -> profile.scenes.all { profile.direction to it.path in paths } })
            require(backup.merchantProfiles.all { it.direction to it.category in paths || (it.source == "auto" && it.category.isEmpty()) })
            require(backup.records.all { it.bill.direction == null || it.bill.category.isBlank() ||
                it.bill.direction to it.bill.category in paths })
        }
    }

    private fun validatePopup(popup: JSONObject) {
        require(popup.namesSet() == setOf("selected", "A", "B", "C"))
        require(popup.getString("selected") in setOf("A", "B", "C"))
        for (name in listOf("A", "B", "C")) {
            val style = popup.getJSONObject(name)
            require(style.length() == 5 && style.getString("size") in setOf("SMALL", "STANDARD", "LARGE"))
            require(style.integer("widthPercent") in 60..100 && style.integer("textSp") in 14..22)
            require(style.integer("radiusDp") in 8..32 && style.integer("durationSeconds") in 3..15)
        }
    }

    // 输出仅接受已经过完整校验的 v10 清单。权限、授权状态和采集开关不随包迁移。
    fun writeV10(preview: ImportPreview, output: OutputStream, media: (String) -> ByteArray) {
        require(preview.version == 10 && preview.issues.isEmpty())
        val root = preview.manifest()
        val ledger = root.getJSONObject("ledger")
        ledger.put("channels", JSONObject().put("ocr", false).put("sms", false).put("page", false).put("notification", false))
        val zip = ZipOutputStream(output)
        fun entry(path: String, data: ByteArray) {
            zip.putNextEntry(ZipEntry(path))
            zip.write(data)
            zip.closeEntry()
        }
        entry(MANIFEST, root.toString().toByteArray())
        for (item in preview.attachmentManifest) {
            val bytes = media(item.path)
            require(bytes.size.toLong() == item.length && bytes.migrationHash() == item.sha256)
            entry(item.path, bytes)
        }
        zip.finish()
    }
}

internal fun recordTotals(rows: List<JSONObject>) = rows.groupBy {
    it.getString("state") + "." + (it.textOrNull("direction") ?: "UNKNOWN")
}.mapValues { (_, group) -> MigrationTotal(group.size, group.sumOf { it.optLong("amount", 0) }) }

internal fun refundTotals(rows: List<JSONObject>): Map<String, Long> {
    val refunds = rows.mapNotNull { it.optJSONObject("refund") }
    val original = refunds.sumOf { it.integer("originalAmountCents") }
    val refunded = refunds.sumOf { it.integer("refundedCents") }
    return mapOf("count" to refunds.size.toLong(), "original" to original, "refunded" to refunded, "net" to original - refunded)
}

internal fun transferTotals(rows: List<JSONObject>) = mapOf("count" to rows.size.toLong(),
    "amount" to rows.sumOf { it.integer("amountCents") }, "from" to rows.sumOf { it.integer("fromEffect") },
    "to" to rows.sumOf { it.integer("toEffect") })

internal enum class SourceKind { ZIP, LEGACY_JSON_READ_ONLY }

internal class InputLease internal constructor(
    val file: File, val sha256: String, val attemptId: String,
    private val bindAttempt: (String) -> Unit, private val release: () -> Unit
) : java.io.Closeable {
    fun bind(batchId: String) = bindAttempt(batchId)
    override fun close() = release()
}

/** 私有快照的活跃持有与 pending 归属分别管理。冷启动的归属以数据库为准。 */
internal class MigrationInputCache(cacheDir: File, private val checkpoint: (String) -> Unit = {}) {
    private val root = File(cacheDir, "migration-input").canonicalFile

    private companion object {
        val lock = Any()
        val active = mutableSetOf<File>()
        val bound = mutableMapOf<File, String>()
        val namePattern = Regex("([a-f0-9]{32})\\.(tmp|snapshot)")
    }

    fun capture(input: InputStream, kind: SourceKind): InputLease {
        val id = UUID.randomUUID().toString().replace("-", "")
        val completed = File(root, "$id.snapshot")
        val partial = File(root, "$id.tmp")
        synchronized(lock) {
            check(root.isDirectory || root.mkdirs())
            check(partial.createNewFile())
            check(active.add(completed))
        }
        var leased = false
        try {
            val budget = minOf(root.usableSpace, when (kind) {
                SourceKind.ZIP -> ArchiveManifest.MAX_ZIP
                SourceKind.LEGACY_JSON_READ_ONLY -> LedgerBackup.MAX_BYTES.toLong()
            })
            val digest = MessageDigest.getInstance("SHA-256")
            checkpoint("afterInputTempCreated")
            FileOutputStream(partial).use { out ->
                val buffer = ByteArray(32768)
                var total = 0L
                var firstChunk = true
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (size == 0) continue
                    total += size
                    require(total <= budget) { "备份过大或暂存空间不足" }
                    digest.update(buffer, 0, size)
                    out.write(buffer, 0, size)
                    if (firstChunk) checkpoint("duringInputWrite")
                    firstChunk = false
                }
                out.fd.sync()
            }
            checkpoint("afterInputSync")
            Files.move(partial.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            checkpoint("afterInputPublished")
            val lease = InputLease(completed, digest.digest().migrationHex(), id, { batch ->
                check(bind(completed, batch) == id)
            }, { close(completed) })
            leased = true
            return lease
        } catch (failure: Exception) {
            synchronized(lock) {
                partial.delete()
                completed.delete()
            }
            throw failure
        } finally {
            if (!leased) synchronized(lock) { active.remove(completed) }
        }
    }

    fun bind(file: File, batch: String): String? = synchronized(lock) {
        val candidate = file.absoluteFile
        if (candidate.parentFile != root) return@synchronized null
        val id = requireNotNull(namePattern.matchEntire(candidate.name)).groupValues[1]
        check(candidate in active && candidate.isFile && candidate.extension == "snapshot")
        check(batch.matches(migrationDigestPattern) && bound[candidate].let { it == null || it == batch })
        bound[candidate] = batch
        id
    }

    fun finish(attempt: String, batch: String) = synchronized(lock) {
        require(attempt.matches(Regex("[a-f0-9]{32}")))
        val file = File(root, "$attempt.snapshot")
        check(bound[file].let { it == null || it == batch })
        if (file !in active) remove(file)
        remove(File(root, "$attempt.tmp"))
        bound.remove(file)
        Unit
    }

    fun reap(pendingAttempts: Set<String>) = synchronized(lock) {
        if (!root.exists()) return@synchronized
        for (file in checkNotNull(root.listFiles())) {
            val id = namePattern.matchEntire(file.name)?.groupValues?.get(1) ?: continue
            val completed = File(root, "$id.snapshot")
            if (id in pendingAttempts) continue
            bound.remove(completed)
            if (completed !in active) {
                remove(file)
                checkpoint("afterInputReaped")
            }
        }
    }

    private fun close(file: File) = synchronized(lock) {
        active.remove(file)
        if (file !in bound) remove(file)
    }

    private fun remove(file: File) {
        if (file.exists()) check(file.isFile && file.delete())
    }
}
