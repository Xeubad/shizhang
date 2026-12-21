package net.ankio.ledger.ocr

import net.ankio.ledger.capture.RecognitionTiming
import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.LocalOcrBillParser
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.merchantFallback
import net.ankio.ledger.data.CategoryCatalog
import net.ankio.ledger.data.CategoryResolver
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantPreference
import net.ankio.ledger.data.DecisionInput

/** 提示词里的一条商户档案，只含商户名和分类，不含备注等私密内容。 */
data class CategoryHint(val merchant: String, val category: String)

/**
 * 识别阶段向账本询问分类建议。真实实现查商户档案和历史统计；
 * 不注入时退回内置分类列表，仅做合法性校验。
 */
fun interface CategoryMemory {
    fun suggest(merchant: String, direction: Direction): Suggestion

    data class Suggestion(
        val memory: String?,
        val history: Map<String, Int>,
        val categories: List<String>,
        val profiles: List<CategoryHint> = emptyList(),
        val manual: MerchantPreference? = null,
        val catalogPaths: List<String> = categories,
        val brand: MerchantPreference? = null,
    )

    companion object {
        val builtIn = CategoryMemory { _, direction ->
            Suggestion(null, emptyMap(), CategoryCatalog.builtInNames(direction))
        }
    }
}

/**
 * 统一识别入口。本地 OCR 始终执行，用于商户图标定位和零成本回退；
 * 视觉 AI 只覆盖手动入口，失败时原样返回本地结果并标注引擎来源。
 */
class OcrClient internal constructor(
    private val backend: RecognitionBackend,
    private val vision: VisionAiClient,
    private val consentSnapshot: () -> ConsentSnapshot,
    private val categoryMemory: CategoryMemory,
) {
    constructor(
        context: Context,
        backend: RecognitionBackend = RecognitionBackend { image, prepared, guard, liveAt, expenseOnly, origin ->
            LocalRecognitionClient(context).recognizePrepared(
                image, onPrepared = prepared, stillAllowed = guard, livePaymentAt = liveAt, expenseOnly = expenseOnly, origin = origin)
        },
        vision: VisionAiClient = VisionAiClient(),
        visionSettings: VisionAiSettings = VisionAiSettings(context),
        categoryMemory: CategoryMemory = CategoryMemory.builtIn,
    ) : this(backend, vision, visionSettings::snapshot, categoryMemory)

    suspend fun recognize(bitmap: Bitmap, onPrepared: (ByteArray) -> Unit = {}, stillAllowed: () -> Boolean = { true }): RecognitionResult =
        recognizePrepared(prepareScreenshot(bitmap), onPrepared, stillAllowed)

    suspend fun recognizePrepared(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
    ): RecognitionResult = recognizePrepared(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly,
        RecognitionOrigin.parse(origin))

    internal suspend fun recognizePrepared(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit,
        stillAllowed: () -> Boolean,
        livePaymentAt: Long?,
        expenseOnly: Boolean,
        entry: RecognitionOrigin,
    ): RecognitionResult {
        val origin = entry.channel
        val consent = if (expenseOnly || livePaymentAt != null || entry.automatic ||
            entry.kind == RecognitionOrigin.Kind.UNKNOWN || !stillAllowed()) null
            else consentSnapshot().takeIf { allowRemote(entry, it) }
        fun permitted() = stillAllowed() && consent != null && consent.permits(entry, consentSnapshot())
        val visionFirst = consent != null && (origin == "share" || origin == "image")
        if (visionFirst) {
            var visionError: Exception? = null
            val bill = try {
                // 方向未知时把收支两套分类都交给模型，由模型按截图自行选择。
                val categories = (categoryMemory.suggest("", Direction.EXPENSE).categories +
                    categoryMemory.suggest("", Direction.INCOME).categories).distinct()
                vision.recognize(image, consent.config, requireNotNull(consent.key), System.currentTimeMillis(),
                    categories, allProfiles(), ::permitted)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                visionError = error
                null
            }
            // 模型失败或判定不是账单时仍跑本地，保证有回退结果和商户图标定位。
            val local = backend.recognize(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin)
            if (bill == null) {
                return fallback(local, visionError?.let { (it as? RecognitionException)?.userMessage ?: "视觉 AI 不可用，已回退本地识别" }
                    ?: "模型判断不是账单")
            }
            if (!stillAllowed()) throw CancellationException("识别已停止")
            return if (permitted()) merge(local, bill, origin) else classified(local)
        }
        val local = backend.recognize(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin)
        kotlinx.coroutines.currentCoroutineContext()[RecognitionTiming]?.enter(RecognitionTiming.Stage.CATEGORY)
        if (local.skipReason != null) return local
        val hint = categoryHint(local.bill)
        val resolved = classified(local, hint)
        // 摇一摇已命中商户偏好或历史时，截图和档案都留在本地。
        if (resolved.categorySource == CategoryResolver.MEMORY || resolved.categorySource == CategoryResolver.HISTORY ||
            consent == null || !permitted()) return resolved
        return try {
            val bill = vision.recognize(
                image, consent.config, requireNotNull(consent.key), System.currentTimeMillis(),
                hint.categories, hint.profiles, ::permitted,
            ) ?: return fallback(local, "模型判断不是账单")
            if (!stillAllowed()) throw CancellationException("识别已停止")
            if (permitted()) merge(local, bill, origin) else classified(local)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fallback(local, (error as? RecognitionException)?.userMessage ?: "视觉 AI 不可用，已回退本地识别")
        }
    }

    private fun categoryHint(bill: ParsedBill?): CategoryMemory.Suggestion =
        bill?.let { categoryMemory.suggest(LocalOcrBillParser.cleanMerchantName(it.merchant).orEmpty(), it.direction ?: Direction.EXPENSE) }
            ?: CategoryMemory.Suggestion(null, emptyMap(), emptyList())

    /** 方向未知时合并收支两套档案去重；条数与档案提示词保持同一个上限，避免白白截断。 */
    private fun allProfiles(): List<CategoryHint> =
        (categoryMemory.suggest("", Direction.EXPENSE).profiles +
            categoryMemory.suggest("", Direction.INCOME).profiles)
            .distinctBy { it.merchant }.take(MerchantProfiles.RECENT_LIMIT)

    private fun categoryDecision(
        bill: ParsedBill, aiSuggestion: String?, hint: CategoryMemory.Suggestion = categoryHint(bill),
    ): CategoryResolver.Decision {
        return CategoryResolver.resolve(DecisionInput(
            bill.direction ?: Direction.EXPENSE, MerchantNames.key(bill.merchant), hint.categories.toSet(),
            manual = hint.manual, brand = hint.brand, history = hint.history, ai = aiSuggestion, local = bill.category,
            legacyMemory = hint.memory, catalogPaths = hint.catalogPaths.toSet(),
        ))
    }

    private fun classified(local: RecognitionResult, hint: CategoryMemory.Suggestion = categoryHint(local.bill)): RecognitionResult {
        val bill = local.bill ?: return local
        val decision = categoryDecision(bill, null, hint)
        return local.copy(bill = bill.copy(category = decision.category, categorySource = decision.choiceSource),
            categorySource = decision.source)
    }

    fun prepareScreenshot(bitmap: Bitmap, maxDimension: Int = 1800): ByteArray {
        if (bitmap.isRecycled || bitmap.width < 1 || bitmap.height < 1) throw RecognitionException("截图已失效，请重新截图")
        val targetMax = maxDimension.coerceIn(720, 1800)
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > targetMax) Bitmap.createScaledBitmap(bitmap,
            maxOf(1, bitmap.width * targetMax / longest), maxOf(1, bitmap.height * targetMax / longest), true) else bitmap
        return try {
            val bytes = java.io.ByteArrayOutputStream().use { stream ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)) throw RecognitionException("截图处理失败，请重试")
                stream.toByteArray()
            }
            if (bytes.size > 5 * 1024 * 1024) throw RecognitionException("图片过大，请裁剪后重试")
            bytes
        } finally { if (scaled !== bitmap) scaled.recycle() }
    }

    private fun fallback(local: RecognitionResult, reason: String) = classified(local).copy(
        engine = "vision_ai_fallback",
        iconDetails = listOf("engine=vision_ai_fallback", "reason=$reason", local.iconDetails)
            .filter { it.isNotBlank() }.joinToString("; "),
    )

    /** 云端字段覆盖金额、方向、时间、订单号和退款；商户图标只在名称能对上时沿用本地裁图。 */
    private fun merge(local: RecognitionResult, bill: VisionBill, origin: String): RecognitionResult {
        val localBill = local.bill
        val amountMismatch = localBill?.amountCents != null && bill.amountCents != null &&
            localBill.amountCents != bill.amountCents
        val reliable = bill.amountCents != null && bill.amountCents > 0 && bill.direction != null &&
            !amountMismatch && (localBill == null || localBill.reliable)
        val localName = localBill?.merchant?.let(LocalOcrBillParser::cleanMerchantName)
        val trustedName = LocalOcrBillParser.cleanMerchantName(bill.merchant) ?: localName
        val merchant = trustedName ?: if (PaymentApps.supported(origin.substringAfter(':'))) {
            merchantFallback(origin, bill.direction ?: localBill?.direction)
        } else {
            localBill?.merchant?.takeIf { it == "支出记账" || it == "收入记账" } ?: "未填写商户"
        }
        val iconMatches = local.merchantIcon != null && localBill?.merchantTrusted == true && trustedName != null &&
            LocalIconLocator.merchantAnchorMatches(localBill.merchant, trustedName)
        val reasons = buildList {
            bill.reason.takeIf { it.isNotBlank() }?.let(::add)
            if (amountMismatch) add("金额与本地识别不一致")
        }.joinToString("；")
        // 只查最终商户与方向的记忆和历史。两个可信商户冲突时，舍弃旧商户的本地分类。
        val merged = ParsedBill(
            amountCents = bill.amountCents,
            direction = bill.direction ?: Direction.EXPENSE.takeIf { bill.amountCents != null },
            merchant = merchant,
            category = if (localName != null && localName != trustedName) "" else localBill?.category.orEmpty(),
            occurredAt = bill.occurredAt ?: localBill?.occurredAt ?: System.currentTimeMillis(),
            transactionId = bill.transactionId,
            reliable = reliable,
            reason = reasons,
            timeExplicit = bill.occurredAt != null,
            refund = bill.refund,
            sceneClues = localBill?.sceneClues.orEmpty(),
        )
        val decision = categoryDecision(merged, bill.category)
        return RecognitionResult(
            rawText = local.rawText,
            bill = merged.copy(category = decision.category, categorySource = decision.choiceSource),
            screenshot = local.screenshot,
            iconRegion = if (iconMatches) local.iconRegion else null,
            merchantIcon = if (iconMatches) local.merchantIcon else null,
            iconStatus = if (iconMatches) local.iconStatus else "not_located",
            iconDetails = listOf("engine=vision_ai", local.iconDetails).filter { it.isNotBlank() }.joinToString("; "),
            // 模型给出可靠账单时忽略本地「不像账单」的判定，否则分享订单页仍会被跳过。
            skipReason = if (reliable) null else local.skipReason,
            engine = "vision_ai",
            categorySource = decision.source,
        )
    }
}
