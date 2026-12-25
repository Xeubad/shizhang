package net.ankio.ledger.assistant

import android.content.Context
import net.ankio.ledger.ocr.VisionAiConfig
import net.ankio.ledger.ocr.VisionAiSettings
import java.util.UUID

internal enum class AssistantMode(val wire: String) { AUTO("auto"), LOCAL_ONLY("local") }

/** 本机助手开关和两项模型授权独立保存。 */
data class AssistantConfig(
    val enabled: Boolean = true,
    val chatConsent: Boolean = false,
    val model: String = "",
    val consentBaseUrl: String = "",
    val summaryConsent: Boolean = false,
    val destinationId: String = "",
    val policyRevision: String = "initial",
    val localOnly: Boolean = false,
)

class AssistantSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    fun config(): AssistantConfig {
        val saved = preferences.all
        return AssistantConfig(
            enabled = saved["enabled"] != false,
            chatConsent = saved["chatConsent"] == true,
            model = saved["model"] as? String ?: "",
            consentBaseUrl = saved["consentBaseUrl"] as? String ?: "",
            summaryConsent = saved["summaryConsent"] == true,
            destinationId = saved["destinationId"] as? String ?: "",
            policyRevision = saved["policyRevision"] as? String ?: "initial",
            localOnly = saved["mode"] == AssistantMode.LOCAL_ONLY.wire,
        )
    }

    fun resolvedConfig(shared: VisionAiConfig): AssistantConfig = config().let {
        val configured = it.copy(model = shared.model.trim().ifBlank { it.model })
        if (isUnprovenGrant(configured, shared)) configured.copy(chatConsent = false, summaryConsent = false) else configured
    }

    // 旧版 AI 中心曾把合并勾选存作助手授权；没有记录能区分它与独立授权。
    internal fun isUnprovenGrant(config: AssistantConfig, shared: VisionAiConfig): Boolean =
        config.chatConsent && config.destinationId.isBlank() && shared.enabled && shared.consent

    fun allowsChat(config: AssistantConfig, service: VisionAiConfig): Boolean =
        config.enabled && !config.localOnly && config.chatConsent && service.hasApiKey && config.model.isNotBlank() &&
            service.baseUrl.isNotBlank() && config.consentBaseUrl == service.baseUrl

    fun allows(shared: VisionAiSettings): Boolean = synchronized(shared) {
        val service = shared.config()
        val config = resolvedConfig(service)
        allowsChat(config, service) && config.summaryConsent && shared.apiKey() != null
    }

    fun allows(config: AssistantConfig, baseUrl: String, apiKey: String?): Boolean =
        config.enabled && !config.localOnly && config.chatConsent && config.summaryConsent && config.model.isNotBlank() &&
            baseUrl.isNotBlank() && config.consentBaseUrl == baseUrl && !apiKey.isNullOrBlank()

    @JvmOverloads
    @Synchronized
    fun save(enabled: Boolean, chatConsent: Boolean, model: String, baseUrl: String, summaryConsent: Boolean = false) {
        val old = config()
        val address = baseUrl.trim()
        val chat = enabled && chatConsent && address.isNotEmpty()
        val summary = chat && summaryConsent
        val sameGrant = chat && old.chatConsent && old.summaryConsent == summary && old.consentBaseUrl == address
        val destination = if (!chat) "" else old.destinationId.takeIf { sameGrant && it.isNotBlank() } ?: token()
        check(preferences.edit().putBoolean("enabled", enabled).putBoolean("chatConsent", chat)
            .putBoolean("summaryConsent", summary).putString("model", model.trim())
            .putString("consentBaseUrl", if (chat) address else "").putString("destinationId", destination)
            .putString("policyRevision", token()).commit())
    }

    @Synchronized internal fun setMode(mode: AssistantMode) {
        if (config().localOnly == (mode == AssistantMode.LOCAL_ONLY)) return
        check(preferences.edit().putString("mode", mode.wire).putString("policyRevision", token()).commit())
    }

    @Synchronized internal fun settingsChanged() {
        check(preferences.edit().putString("policyRevision", token()).commit())
    }

    @Synchronized fun clearConsent() {
        check(preferences.edit().remove("chatConsent").remove("summaryConsent").remove("consentBaseUrl")
            .remove("destinationId").putString("policyRevision", token()).commit())
    }

    /** 老版本显式授权继续可用，但只有升级后实际送达的轮次才能获得送达记录。 */
    @Synchronized internal fun destinationId(): String {
        val current = config()
        if (!current.chatConsent) return ""
        if (current.destinationId.isNotBlank()) return current.destinationId
        val id = token()
        check(preferences.edit().putString("destinationId", id).commit())
        return id
    }

    private fun token() = UUID.randomUUID().toString()
}
