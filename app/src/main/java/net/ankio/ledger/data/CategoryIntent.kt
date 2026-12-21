package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import java.security.MessageDigest

data class Key(val direction: Direction, val path: String)

enum class ChoiceOrigin { RESULT, EDIT, REVIEW, MANUAL }

data class ChoiceIntent(
    val opId: String,
    val recordUid: String?,
    val expectedRev: Long,
    val key: Key,
    val origin: ChoiceOrigin,
    val confirmed: Boolean,
) {
    internal fun validate(uid: String?, revision: Long, direction: Direction?, category: String) {
        require(confirmed && key.direction == direction && key.path == category) { "请重新确认分类" }
        require(recordUid == uid && expectedRev == revision) { "账单已变更，请重新打开" }
    }

    internal fun cardRequest(id: Long, categoryOnce: Boolean = false) = SaveRequest(opId, recordUid, expectedRev,
        payloadHash(if (categoryOnce) "result-once" else "result", id, recordUid, expectedRev, key.direction, key.path, origin, confirmed))

    // 新建重试时原生会重新分配 uid 和接收时间，指纹只取提交字段。
    internal fun editRequest(record: LedgerRecord, account: String?, specified: Boolean): SaveRequest {
        val bill = record.bill
        val hash = payloadHash("edit", record.id, recordUid, expectedRev, key.direction, key.path, origin,
            confirmed, bill.amountCents, bill.direction, bill.merchant, bill.category, bill.occurredAt,
            bill.transactionId, bill.timeExplicit, bill.refund, record.note, record.requiresReimbursement,
            account, specified, *record.tags.toTypedArray())
        return SaveRequest(opId, recordUid, expectedRev, hash)
    }
}

data class ChoiceReceipt(val opId: String, val recordUid: String, val seq: Long, val changed: Boolean, val learned: Boolean)

internal data class SaveRequest(val opId: String, val recordUid: String?, val expectedRev: Long, val payloadHash: String) {
    init {
        require(opId.isNotBlank() && opId.length <= 128 && expectedRev >= 0) { "保存操作标识无效" }
    }
}

internal fun payloadHash(vararg fields: Any?): String {
    val encoded = fields.joinToString("") { field -> field?.toString()?.let { "${it.length}:$it" } ?: "-" }
    return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray()).joinToString("") { "%02x".format(it) }
}
