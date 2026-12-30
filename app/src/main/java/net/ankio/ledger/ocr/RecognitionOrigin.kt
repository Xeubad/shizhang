package net.ankio.ledger.ocr

import net.ankio.ledger.core.CapturePrivacy
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.core.Source

/** 包名仅用于渠道识别。自动标志和入口由原生任务提供，不能从裸包名推断授权。 */
internal data class RecognitionOrigin(val kind: Kind, val packageName: String?, val automatic: Boolean) {
    enum class Kind { PAYMENT, SHAKE, TILE, SCREENSHOT, ASSISTANT, IMAGE, SHARE, UNKNOWN }

    val channel: String get() = packageName ?: when (kind) {
        Kind.TILE -> "tile"
        Kind.SCREENSHOT -> "screenshot_watch"
        Kind.ASSISTANT -> "assistant"
        Kind.IMAGE -> "image"
        Kind.SHARE -> "share"
        else -> ""
    }

    fun matches(source: Source, stored: String): Boolean = when (kind) {
        Kind.SHAKE -> source == Source.OCR && !automatic && stored == "shake:$packageName"
        Kind.TILE -> source == Source.OCR && !automatic && stored == "tile:screen" && packageName == null
        Kind.SCREENSHOT -> source == Source.OCR && automatic && stored == "screenshot_watch" && packageName == null
        Kind.ASSISTANT -> source == Source.OCR && !automatic && stored == "assistant:screen" && packageName == null
        Kind.PAYMENT -> source == Source.OCR && automatic && stored == "payment_auto:$packageName"
        Kind.IMAGE, Kind.SHARE -> source == Source.IMAGE && stored == channel && !automatic && packageName == null
        Kind.UNKNOWN -> false
    }

    companion object {
        private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)+")
        fun queued(pkg: String, automatic: Boolean): RecognitionOrigin {
            val kind = when {
                automatic && PaymentApps.supported(pkg) -> Kind.PAYMENT
                !automatic && packagePattern.matches(pkg) && CapturePrivacy.manualPackageAllowed(pkg) -> Kind.SHAKE
                else -> Kind.UNKNOWN
            }
            return RecognitionOrigin(kind, pkg, automatic)
        }

        fun parse(raw: String): RecognitionOrigin = when {
            raw == "image" -> RecognitionOrigin(Kind.IMAGE, null, false)
            raw == "share" -> RecognitionOrigin(Kind.SHARE, null, false)
            raw == "tile:screen" -> RecognitionOrigin(Kind.TILE, null, false)
            raw == "screenshot_watch" -> RecognitionOrigin(Kind.SCREENSHOT, null, true)
            raw == "assistant:screen" -> RecognitionOrigin(Kind.ASSISTANT, null, false)
            raw.startsWith("payment_auto:") -> queued(raw.substringAfter(':'), true)
            raw.startsWith("shake:") -> queued(raw.substringAfter(':'), false)
            else -> RecognitionOrigin(Kind.UNKNOWN, raw, false)
        }
    }
}

internal class ConsentSnapshot(val config: VisionAiConfig, val key: String?, val capability: Boolean, val generation: Long = 0) {
    fun permits(origin: RecognitionOrigin, current: ConsentSnapshot?): Boolean =
        current != null && generation == current.generation && config == current.config && key == current.key &&
            allowRemote(origin, this) && allowRemote(origin, current)
}

internal fun allowRemote(origin: RecognitionOrigin, consent: ConsentSnapshot): Boolean {
    val config = consent.config
    if (origin.automatic || !config.enabled || !config.consent || !consent.capability || !config.hasApiKey ||
        consent.key.isNullOrBlank() || config.baseUrl.isBlank() || config.model.isBlank() || config.provider.isBlank()) return false
    return when (origin.kind) {
        RecognitionOrigin.Kind.IMAGE, RecognitionOrigin.Kind.SHARE,
        RecognitionOrigin.Kind.TILE, RecognitionOrigin.Kind.ASSISTANT -> origin.packageName == null
        RecognitionOrigin.Kind.SHAKE -> origin.packageName?.let { RecognitionOrigin.queued(it, false) == origin } == true
        else -> false
    }
}
