package net.ankio.ledger.ui

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64

internal const val UPDATE_PACKAGE = "asia.xeu.shizhang"
internal const val UPDATE_CHANNEL = "shizhang-stable"
internal const val PREVIEW_CHANNEL = "shizhang-preview"
internal const val UPDATE_MANIFEST_LIMIT = 16 * 1024
internal const val UPDATE_APK_LIMIT = 128L * 1024 * 1024
internal val UPDATE_VERSION = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:\\.[0-9]+)?(?:-[0-9A-Za-z.-]+)?")

private val UPDATE_ASSET_PATH = Regex("/github-production-release-asset(?:-[0-9a-f]+)?/[0-9]+/[A-Za-z0-9._~-]+")

internal fun isUpdateAssetPath(path: String): Boolean =
    UPDATE_ASSET_PATH.matches(path) && path.substringAfterLast('/') !in setOf(".", "..")

internal class UpdateChannel(val repository: String, val aliases: Set<String> = emptySet(), val name: String = UPDATE_CHANNEL) {
    init {
        val slug = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        require(slug.matches(repository))
        require(aliases.all(slug::matches))
    }
    val manifestUrl = "https://github.com/$repository/raw/$name/update.json"
    val manifestRefUrl = "https://github.com/$repository/raw/refs/heads/$name/update.json"
    val rawManifestPath = "/$repository/$name/update.json"
    val rawManifestRefPath = "/$repository/refs/heads/$name/update.json"
    val assetPrefix = "https://github.com/$repository/releases/download/"
    private val assetPrefixes = (listOf(repository) + aliases).distinct().map { "https://github.com/$it/releases/download/" }

    fun assetTag(url: String): String {
        val prefix = assetPrefixes.firstOrNull(url::startsWith)
            ?: throw IllegalArgumentException("asset url outside trusted repository")
        return url.removePrefix(prefix).substringBefore('/')
    }

    fun canonicalAssetUrl(url: String): String {
        val prefix = assetPrefixes.firstOrNull(url::startsWith) ?: return url
        return if (prefix == assetPrefix) url else assetPrefix + url.removePrefix(prefix)
    }

    fun assetFilename(url: String, tag: String): String {
        val prefix = assetPrefixes.map { "$it$tag/" }.firstOrNull(url::startsWith)
            ?: throw IllegalArgumentException("asset url outside trusted tag")
        val name = url.removePrefix(prefix)
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.apk").matches(name))
        require(URI(url).toASCIIString() == url)
        return name
    }
}

internal data class UpdateManifest(
    val sequence: Long, val versionCode: Long, val versionName: String, val tag: String,
    val assetUrl: String, val assetPath: String, val filename: String, val sizeBytes: Long, val sha256: String,
    val expiresAt: Instant, val releaseNotes: String, val channelName: String = UPDATE_CHANNEL
)

internal data class UpdateCheckpoint(val sequence: Long, val payloadSha256: String, val versionCode: Long)

internal class VerifiedUpdate(val manifest: UpdateManifest, val payloadSha256: String, private val envelope: ByteArray) {
    private val checkpoint get() = UpdateCheckpoint(manifest.sequence, payloadSha256, manifest.versionCode)

    fun signedEnvelope(): ByteArray = envelope.copyOf()

    fun acceptAfter(previous: UpdateCheckpoint?): UpdateCheckpoint {
        val next = checkpoint
        if (previous != null && (next.sequence < previous.sequence || next.versionCode < previous.versionCode ||
                (next.sequence == previous.sequence && next.payloadSha256 != previous.payloadSha256))) {
            throw UpdateTrustFailure("更新清单未通过防回滚校验")
        }
        return next
    }

    fun requireCurrent(previous: UpdateCheckpoint?, now: Instant) {
        if (!now.isBefore(manifest.expiresAt)) throw UpdateExpired()
        if (checkpoint != previous) throw UpdateTrustFailure("此更新已被替换，请重新检查更新")
    }
}

internal open class UpdateTrustFailure(message: String, cause: Throwable? = null) : IOException(message, cause)
internal class UpdateExpired : UpdateTrustFailure("更新清单已过期，请确认系统日期与时间")

internal class UpdateManifestVerifier(private val channel: UpdateChannel, der: ByteArray?) {
    private val key = der?.let { bytes ->
        runCatching {
            require(bytes.size in 1..512)
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes)) as ECPublicKey
            val p256 = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            val actual = publicKey.params
            require(actual.curve == p256.curve && actual.generator == p256.generator &&
                actual.order == p256.order && actual.cofactor == p256.cofactor)
            require(publicKey.encoded.contentEquals(bytes))
            publicKey
        }.getOrNull()
    }
    val available get() = key != null

    fun verify(envelope: ByteArray, now: Instant): VerifiedUpdate {
        val trustedKey = key ?: throw UpdateTrustFailure("当前构建没有可信的更新公钥")
        val verified = try {
            require(envelope.size in 1..UPDATE_MANIFEST_LIMIT)
            val originalEnvelope = envelope.copyOf()
            val outer = fields(originalEnvelope, setOf("payload", "signature"))
            val payload = base64(outer.getValue("payload"))
            val signature = base64(outer.getValue("signature"))
            require(payload.size in 1..8_192 && isDerSignature(signature))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(trustedKey)
            verifier.update(payload)
            require(verifier.verify(signature)) { "invalid update signature" }
            val values = fields(payload, PAYLOAD_STRINGS, PAYLOAD_NUMBERS)
            require(values.getValue("schemaVersion") == "1")
            require(values.getValue("channel") == channel.name && values.getValue("packageName") == UPDATE_PACKAGE)
            val versionName = values.getValue("versionName")
            require(UPDATE_VERSION.matches(versionName)) { "invalid update versionName: $versionName" }
            val tag = values.getValue("tag")
            require(tag == "v$versionName")
            val url = values.getValue("assetUrl")
            val assetPath = values.getValue("assetPath")
            require(isUpdateAssetPath(assetPath))
            val notes = values.getValue("releaseNotes")
            require(validReleaseNotes(notes))
            val sha256 = values.getValue("sha256")
            require(SHA256.matches(sha256))
            val expiry = values.getValue("expiresAt")
            require(UTC_SECONDS.matches(expiry))
            val expiresAt = Instant.parse(expiry)
            require(expiresAt.toString() == expiry)
            val manifest = UpdateManifest(
                positive(values, "sequence"), positive(values, "versionCode"), versionName, tag,
                url, assetPath, channel.assetFilename(url, tag), positive(values, "sizeBytes").also { require(it <= UPDATE_APK_LIMIT) },
                sha256, expiresAt, notes, channel.name
            )
            VerifiedUpdate(manifest, sha256Hex(MessageDigest.getInstance("SHA-256").digest(payload)), originalEnvelope)
        } catch (failure: Exception) {
            throw UpdateTrustFailure("更新清单格式或签名无效", failure)
        }
        if (!now.isBefore(verified.manifest.expiresAt)) throw UpdateExpired()
        return verified
    }

    private fun fields(bytes: ByteArray, strings: Set<String>, numbers: Set<String> = emptySet()): Map<String, String> {
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        require(!text.startsWith('\uFEFF'))
        return JsonReader(StringReader(text)).use { reader ->
            reader.strictness = Strictness.STRICT
            val parsed = mutableMapOf<String, String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(name !in parsed)
                val token = when (name) {
                    in strings -> JsonToken.STRING
                    in numbers -> JsonToken.NUMBER
                    else -> error("unknown update field")
                }
                require(reader.peek() == token)
                parsed[name] = reader.nextString()
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT && parsed.size == strings.size + numbers.size)
            parsed
        }
    }

    private fun base64(text: String): ByteArray {
        val bytes = Base64.getDecoder().decode(text)
        require(Base64.getEncoder().encodeToString(bytes) == text)
        return bytes
    }

    private fun isDerSignature(bytes: ByteArray): Boolean {
        if (bytes.size !in 8..72 || bytes[0] != 0x30.toByte() || bytes[1].toInt() != bytes.size - 2) return false
        var offset = 2
        repeat(2) {
            if (offset + 2 >= bytes.size || bytes[offset++] != 2.toByte()) return false
            val length = bytes[offset++].toInt()
            if (length !in 1..33 || offset + length > bytes.size || bytes[offset] < 0) return false
            if (length > 1 && bytes[offset] == 0.toByte() && bytes[offset + 1] >= 0) return false
            offset += length
        }
        return offset == bytes.size
    }

    private fun positive(values: Map<String, String>, field: String): Long {
        val text = values.getValue(field)
        require(POSITIVE.matches(text))
        return text.toLong()
    }

    private fun validReleaseNotes(text: String): Boolean {
        if (text.length !in 1..2000 || text.isBlank()) return false
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            if (codePoint in 0xD800..0xDFFF || codePoint in 0x7F..0x9F) return false
            if (codePoint < 0x20 && codePoint != 0x09 && codePoint != 0x0A && codePoint != 0x0D) return false
            offset += Character.charCount(codePoint)
        }
        return true
    }

    private companion object {
        val POSITIVE = Regex("[1-9][0-9]{0,18}")
        val SHA256 = Regex("[0-9a-f]{64}")
        val UTC_SECONDS = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
        val PAYLOAD_STRINGS = setOf("channel", "packageName", "versionName", "tag", "assetUrl", "assetPath",
            "sha256", "expiresAt", "releaseNotes")
        val PAYLOAD_NUMBERS = setOf("schemaVersion", "sequence", "versionCode", "sizeBytes")
    }
}

internal fun sha256Hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
