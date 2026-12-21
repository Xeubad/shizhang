package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import kotlin.math.max
import kotlin.math.ceil

internal const val UPDATE_PROBE_LIMIT = 64 * 1024
internal const val UPDATE_FIRST_BYTE_MS = 3_000L
internal const val UPDATE_IDLE_MS = 10_000L

internal data class UpdateDownloadEstimate(val bytesPerSecond: Long, val secondsLeft: Long)

internal class UpdateDownloadRate(private val total: Long) {
    private var anchorMs = 0L
    private var anchorBytes = 0L
    private var lastBytes = 0L
    private var lastDataMs = 0L
    private var bytesPerSecond = 0L

    fun record(now: Long, bytes: Long, restarted: Boolean) {
        if (restarted || bytes < lastBytes || now - lastDataMs >= 3_000) {
            anchorMs = now
            anchorBytes = bytes
            lastBytes = bytes
            lastDataMs = now
            bytesPerSecond = 0
            return
        }
        if (bytes > lastBytes) {
            lastBytes = bytes
            lastDataMs = now
        }
        val elapsed = now - anchorMs
        if (elapsed >= 1_000) {
            bytesPerSecond = (bytes - anchorBytes) * 1_000 / elapsed
            anchorMs = now
            anchorBytes = bytes
        }
    }

    fun estimate(now: Long): UpdateDownloadEstimate? {
        if (bytesPerSecond <= 0 || now - lastDataMs >= 3_000 || lastBytes >= total) return null
        val left = ceil((total - lastBytes).toDouble() / bytesPerSecond).toLong()
        return UpdateDownloadEstimate(bytesPerSecond, left)
    }
}

internal data class UpdateRequest(
    val source: UpdateSource,
    val resource: UpdateResource,
    val network: Long,
    val offset: Long = 0,
    val ifRange: String? = null,
    val probeBytes: Int? = null
) {
    val probe get() = probeBytes != null
}

internal interface UpdateResponse {
    val status: Int
    val firstByteMs: Long
    fun header(name: String): String?
    suspend fun read(buffer: ByteArray, limit: Int): Int
}

internal interface UpdateTransport {
    suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T
}

internal class UpdateTimeout : IOException("更新操作超时，请重试")
internal class UpdateUnavailable : IOException("更新线路不可用，请重试")
internal class UpdateNetworkChanged : IOException("网络已变化，重新连接 GitHub")

internal sealed interface UpdateCheck {
    data class Available(val verified: VerifiedUpdate, val source: UpdateSource) : UpdateCheck {
        val release get() = verified.manifest
    }
    data object Latest : UpdateCheck
    data object NoChannel : UpdateCheck
    data class Unconfirmed(val reason: String) : UpdateCheck
}

internal suspend fun selectUpdate(stable: UpdateCheck, previewEnabled: Boolean, preview: suspend () -> UpdateCheck): UpdateCheck {
    if (!previewEnabled) return stable
    val candidate = try { preview() } catch (_: IOException) { return stable }
    if (candidate !is UpdateCheck.Available) return stable
    return if (stable is UpdateCheck.Available && stable.release.versionCode >= candidate.release.versionCode) stable else candidate
}

internal class UpdateCheckService(
    private val sources: UpdateSources,
    private val transport: UpdateTransport,
    private val verifier: UpdateManifestVerifier,
    private val now: () -> Instant,
    private val accept: (VerifiedUpdate) -> Unit,
    private val generation: () -> Long = sources::generation,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val budgetMs: Long = 8_000
) {
    private class NeedsConsent(val network: Long) : IOException()

    suspend fun check(
        currentCode: Long, enabled: Boolean, allowPrompt: Boolean, askAcceleration: suspend () -> Boolean = { false }
    ): UpdateCheck {
        if (!enabled || !verifier.available) return UpdateCheck.Unconfirmed("当前构建未启用在线更新")
        suspend fun runWithinBudget(budget: Long, prompt: Boolean, failedNetwork: Long? = null): UpdateCheck =
            withTimeoutOrNull(budget) {
                while (true) {
                    val network = generation()
                    try {
                        return@withTimeoutOrNull attempt(currentCode, network, prompt, failedNetwork == network)
                    } catch (_: UpdateNetworkChanged) {
                        currentCoroutineContext().ensureActive()
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            } ?: UpdateCheck.Unconfirmed("检查更新超时，请重试")

        val started = clock()
        return try {
            runWithinBudget(budgetMs, allowPrompt)
        } catch (pending: NeedsConsent) {
            // 用户阅读授权说明的时间不占网络预算，所有实际请求共用一次预算。
            val remaining = budgetMs - (clock() - started)
            if (remaining > 0 && askAcceleration() && sources.canAccelerate()) {
                runWithinBudget(remaining, false, pending.network)
            } else UpdateCheck.Unconfirmed("GitHub 直连失败，请稍后重试")
        }
    }

    private suspend fun attempt(currentCode: Long, network: Long, allowPrompt: Boolean, directFailed: Boolean): UpdateCheck {
        val direct = UpdateSource.GITHUB
        val first = try {
            if (!directFailed && sources.available(UpdatePhase.MANIFEST, direct, network)) fetch(direct, network) else null
        } catch (changed: UpdateNetworkChanged) {
            throw changed
        } catch (trust: UpdateTrustFailure) {
            throw trust
        } catch (failure: IOException) {
            ensureNetwork(network)
            if (failure is UpdateHttpFailure && failure.status in setOf(404, 410)) return UpdateCheck.NoChannel
            sources.failed(UpdatePhase.MANIFEST, direct, network, failure)
            null
        }
        ensureNetwork(network)
        if (first != null) return decide(first, direct, currentCode, network)
        if (!sources.canAccelerate()) {
            if (allowPrompt && sources.needsConsent()) throw NeedsConsent(network)
            return UpdateCheck.Unconfirmed("GitHub 直连失败，请稍后重试")
        }
        val winner = sources.probe(UpdatePhase.MANIFEST, network, emptySet()) {
            probeUpdate(transport, it, UpdateResource.Manifest, network)
        }?.first
        ensureNetwork(network)
        if (winner == null) return UpdateCheck.Unconfirmed("暂无法连接可用的更新线路")
        return try {
            decide(fetch(winner, network), winner, currentCode, network)
        } catch (_: UpdateExpired) {
            UpdateCheck.Unconfirmed("暂无法确认更新，加速清单已过期")
        } catch (changed: UpdateNetworkChanged) {
            throw changed
        } catch (trust: UpdateTrustFailure) {
            throw trust
        } catch (failure: IOException) {
            ensureNetwork(network)
            sources.failed(UpdatePhase.MANIFEST, winner, network, failure)
            UpdateCheck.Unconfirmed("加速线路连接失败，请重试")
        }
    }

    private suspend fun fetch(source: UpdateSource, network: Long): VerifiedUpdate {
        val bytes = transport.read(UpdateRequest(source, UpdateResource.Manifest, network)) { response ->
            response.requireStatus(200)
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            while (output.size() <= UPDATE_MANIFEST_LIMIT) {
                val count = response.read(buffer, minOf(buffer.size, UPDATE_MANIFEST_LIMIT + 1 - output.size()))
                if (count < 0) break
                if (count == 0) throw EOFException("更新线路未返回有效数据")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        ensureNetwork(network)
        return verifier.verify(bytes, now())
    }

    private suspend fun decide(verified: VerifiedUpdate, source: UpdateSource, currentCode: Long, network: Long): UpdateCheck {
        ensureNetwork(network)
        currentCoroutineContext().ensureActive()
        accept(verified)
        sources.succeeded(UpdatePhase.MANIFEST, source, network)
        return when {
            verified.manifest.versionCode > currentCode -> UpdateCheck.Available(verified, source)
            source == UpdateSource.GITHUB -> UpdateCheck.Latest
            else -> UpdateCheck.Unconfirmed("暂无法确认更新，加速清单可能尚未刷新")
        }
    }

    private fun ensureNetwork(network: Long) {
        if (network != generation()) throw UpdateNetworkChanged()
    }
}

internal suspend fun probeUpdate(
    transport: UpdateTransport, source: UpdateSource, resource: UpdateResource, network: Long,
    apkSize: Long? = null,
    clock: () -> Long = { System.nanoTime() / 1_000_000 }
): RouteSample = withTimeoutOrNull(3_000) {
    require((resource is UpdateResource.Apk) == (apkSize != null))
    val expected = apkSize?.coerceIn(1, UPDATE_PROBE_LIMIT.toLong())?.toInt()
    val limit = expected ?: UPDATE_PROBE_LIMIT
    val start = clock()
    transport.read(UpdateRequest(source, resource, network, probeBytes = expected)) { response ->
        if (expected == null) {
            response.requireStatus(200)
        } else {
            response.requireStatus(206)
            if (response.header("Content-Range") != "bytes 0-${expected - 1}/$apkSize" ||
                response.header("Content-Length")?.let { it.toLongOrNull() != expected.toLong() } == true) {
                throw IOException("加速探测的字节范围与签名清单不一致")
            }
        }
        val buffer = ByteArray(8 * 1024)
        var count = 0
        while (count < limit) {
            val remaining = minOf(buffer.size, limit - count)
            val read = response.read(buffer, remaining)
            if (read < 0) break
            if (read == 0 || read > remaining) throw IOException("加速探测未返回有效数据")
            count += read
        }
        if (expected != null && (count != expected || response.read(buffer, 1) != -1)) {
            throw IOException("加速探测响应长度与请求范围不一致")
        }
        if (count == 0) throw EOFException("更新线路没有返回数据")
        RouteSample(response.firstByteMs, count * 1_000L / max(1, clock() - start - response.firstByteMs))
    }
} ?: throw UpdateTimeout()

internal fun UpdateResponse.requireStatus(vararg allowed: Int) {
    if (status !in allowed) throw UpdateHttpFailure(status, header("Retry-After"))
    if (header("Content-Encoding")?.let { !it.equals("identity", ignoreCase = true) } == true) {
        throw IOException("更新线路返回了不支持的压缩格式")
    }
}

internal data class PartialUpdate(val bytes: Long, val etag: String)
internal enum class ResumeDecision { APPEND, RESTART_BODY, REOPEN }

internal fun strongEtag(value: String?): String? = value?.takeIf {
    it.length in 2..512 && it.first() == '"' && it.last() == '"' &&
        it.substring(1, it.lastIndex).all { char -> char in '\u0021'..'\u007e' && char != '"' }
}

internal fun resumeDecision(partial: PartialUpdate, status: Int, etag: String?, range: String?, size: Long): ResumeDecision = when {
    status == 200 -> ResumeDecision.RESTART_BODY
    status == 206 && strongEtag(etag) == partial.etag && range == "bytes ${partial.bytes}-${size - 1}/$size" -> ResumeDecision.APPEND
    else -> ResumeDecision.REOPEN
}

internal data class ApkIdentity(val packageName: String, val versionName: String?, val versionCode: Long, val signers: Set<String>)

internal fun matchesUpdateApk(manifest: UpdateManifest, installed: ApkIdentity, candidate: ApkIdentity): Boolean =
    installed.packageName == UPDATE_PACKAGE && candidate.packageName == UPDATE_PACKAGE &&
        candidate.versionCode == manifest.versionCode && candidate.versionName == manifest.versionName &&
        candidate.versionCode > installed.versionCode && installed.signers.isNotEmpty() && candidate.signers == installed.signers

internal suspend fun verifyUpdateBytes(file: File, manifest: UpdateManifest) {
    if (file.length() != manifest.sizeBytes) throw UpdateTrustFailure("安装包大小与更新清单不一致")
    val sha256 = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            sha256.update(buffer, 0, count)
        }
    }
    if (sha256Hex(sha256.digest()) != manifest.sha256) throw UpdateTrustFailure("安装包 SHA-256 校验失败")
}

internal class UpdateDownload(
    private val sources: UpdateSources,
    private val transport: UpdateTransport,
    private val clock: () -> Long,
    private val now: () -> Instant,
    private val generation: () -> Long = sources::generation
) {
    private class Reopen : IOException()
    private class BetterRoute(val source: UpdateSource) : IOException()
    private class PartialFile(val file: File, var state: PartialUpdate?) {
        fun reset() {
            state = null
            RandomAccessFile(file, "rw").use { it.setLength(0) }
        }
    }

    suspend fun download(
        manifest: UpdateManifest, file: File, saved: PartialUpdate?, askAcceleration: suspend () -> Boolean,
        save: (PartialUpdate?) -> Unit = {}, progress: (UpdateSource, Long, Boolean) -> Unit = { _, _, _ -> },
        budgetMs: Long = (60_000L + manifest.sizeBytes * 1000 / (64 * 1024)).coerceAtMost(30 * 60_000L)
    ): File {
        if (!now().isBefore(manifest.expiresAt)) throw UpdateExpired()
        return withTimeoutOrNull(budgetMs) {
            val partial = PartialFile(file, saved?.takeIf {
                it.bytes in 1 until manifest.sizeBytes && file.length() == it.bytes && strongEtag(it.etag) != null
            })
            if (partial.state == null) { partial.reset(); save(null) }
            try {
                transfer(manifest, partial, askAcceleration, save, progress)
                file
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (trust: UpdateTrustFailure) {
                partial.reset()
                save(null)
                throw trust
            }
        } ?: throw UpdateTimeout()
    }

    private suspend fun transfer(
        manifest: UpdateManifest, partial: PartialFile, askAcceleration: suspend () -> Boolean,
        save: (PartialUpdate?) -> Unit, progress: (UpdateSource, Long, Boolean) -> Unit
    ) {
        val resource = UpdateResource.Apk(manifest.assetUrl, manifest.assetPath)
        var source = UpdateSource.GITHUB
        var network = generation()
        var switches = 0
        var reopened = false
        var lowSpeedProbeUsed = false
        var consentAsked = false
        val tried = mutableSetOf<UpdateSource>()

        suspend fun accelerationAllowed(): Boolean {
            if (sources.canAccelerate()) return true
            if (consentAsked || !sources.needsConsent()) return false
            consentAsked = true
            return askAcceleration() && sources.canAccelerate()
        }

        fun newNetwork(): Boolean {
            val current = generation()
            if (network == current) return false
            if (source != UpdateSource.GITHUB && ++switches > 2) throw UpdateUnavailable()
            network = current
            source = UpdateSource.GITHUB
            tried.clear()
            reopened = false
            lowSpeedProbeUsed = false
            return true
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            newNetwork()
            tried += source
            progress(source, partial.state?.bytes ?: 0, true)
            try {
                if (!sources.available(UpdatePhase.APK, source, network)) throw UpdateUnavailable()
                receiveWithFallback(manifest, resource, source, network, partial, progress) { speed ->
                    if (switches >= 2 || lowSpeedProbeUsed) return@receiveWithFallback null
                    if (!accelerationAllowed() || generation() != network) return@receiveWithFallback null
                    lowSpeedProbeUsed = true
                    val better = sources.probe(UpdatePhase.APK, network, tried, eligible = { it.bytesPerSecond > speed }) {
                        probeUpdate(transport, it, resource, network, manifest.sizeBytes, clock)
                    }
                    better?.takeIf { generation() == network && sources.canAccelerate() }?.first
                }
                if (generation() != network) throw UpdateNetworkChanged()
                verifyUpdateBytes(partial.file, manifest)
                sources.succeeded(UpdatePhase.APK, source, network)
                return
            } catch (restart: Reopen) {
                if (reopened) throw UpdateUnavailable()
                reopened = true
                partial.reset()
            } catch (better: BetterRoute) {
                if (newNetwork()) continue
                if (!sources.canAccelerate()) continue
                source = better.source
                switches++
                reopened = false
                lowSpeedProbeUsed = false
            } catch (trust: UpdateTrustFailure) {
                throw trust
            } catch (failure: IOException) {
                if (newNetwork()) continue
                if (source != UpdateSource.GITHUB && !sources.canAccelerate()) {
                    // 用户撤回应立即停止加速，保留一次直连机会，即使自动切线已用完。
                    source = UpdateSource.GITHUB
                    switches = (switches + 1).coerceAtMost(2)
                    reopened = false
                    lowSpeedProbeUsed = false
                    continue
                }
                if (failure !is UpdateUnavailable) sources.failed(UpdatePhase.APK, source, network, failure)
                if (switches >= 2 || !accelerationAllowed()) throw failure
                if (newNetwork()) continue
                val next = sources.probe(UpdatePhase.APK, network, tried) {
                    probeUpdate(transport, it, resource, network, manifest.sizeBytes, clock)
                }
                if (newNetwork()) continue
                source = next?.first ?: throw failure
                switches++
                reopened = false
                lowSpeedProbeUsed = false
            } finally {
                save(partial.state)
            }
        }
    }

    private suspend fun receiveWithFallback(
        manifest: UpdateManifest, resource: UpdateResource, source: UpdateSource, network: Long, partial: PartialFile,
        progress: (UpdateSource, Long, Boolean) -> Unit, alternative: suspend (Long) -> UpdateSource?
    ) = coroutineScope {
        val lowSpeed = Channel<Long>(Channel.CONFLATED)
        val better = Channel<UpdateSource>(1)
        val probe = launch {
            // 未获授权的低速窗不消耗探测机会，用户可在下载中修改偏好。
            for (speed in lowSpeed) {
                val route = alternative(speed) ?: continue
                better.send(route)
                break
            }
        }
        val transfer = async {
            receive(manifest, resource, source, network, partial, progress) { speed ->
                lowSpeed.trySend(speed)
            }
        }
        try {
            var finished = false
            while (!finished) {
                select<Unit> {
                    transfer.onAwait { finished = true }
                    better.onReceive { route ->
                        // 测速与实际切线之间可能已撤回授权，此时继续接收当前响应。
                        if (generation() == network && sources.canAccelerate()) {
                            transfer.cancelAndJoin()
                            throw BetterRoute(route)
                        }
                    }
                }
            }
        } finally {
            probe.cancel()
        }
    }

    private suspend fun receive(
        manifest: UpdateManifest, resource: UpdateResource, source: UpdateSource, network: Long, partial: PartialFile,
        progress: (UpdateSource, Long, Boolean) -> Unit, slow: (Long) -> Unit
    ) {
        val saved = partial.state
        transport.read(UpdateRequest(source, resource, network, saved?.bytes ?: 0, saved?.etag)) { response ->
            if (saved != null && response.status == 416) throw Reopen()
            response.requireStatus(200, 206)
            var count = if (saved != null) when (resumeDecision(saved, response.status, response.header("ETag"),
                response.header("Content-Range"), manifest.sizeBytes)) {
                ResumeDecision.APPEND -> saved.bytes
                ResumeDecision.RESTART_BODY -> {
                    partial.reset()
                    progress(source, 0L, true)
                    0L
                }
                ResumeDecision.REOPEN -> throw Reopen()
            } else {
                response.requireStatus(200)
                0L
            }
            val expected = manifest.sizeBytes - count
            response.header("Content-Length")?.let { if (it.toLongOrNull() != expected) {
                if (count > 0) throw Reopen()
                throw IOException("安装包的 Content-Length 与更新清单不符")
            } }
            val tag = strongEtag(response.header("ETag"))
            val buffer = ByteArray(32 * 1024)
            RandomAccessFile(partial.file, "rw").use { output ->
                output.setLength(count)
                output.seek(count)
                val windows = UpdateSpeedWindow(clock(), count)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val chunk = response.read(buffer, minOf(buffer.size.toLong(), manifest.sizeBytes - count + 1).toInt())
                    if (chunk < 0) break
                    currentCoroutineContext().ensureActive()
                    if (chunk <= 0) throw IOException("更新线路未返回有效数据")
                    count += chunk
                    if (count > manifest.sizeBytes) throw UpdateTrustFailure("安装包超过清单标明的大小")
                    output.write(buffer, 0, chunk)
                    partial.state = tag?.let { PartialUpdate(count, it) }
                    progress(source, count, false)
                    if (count < manifest.sizeBytes) {
                        windows.record(clock(), count)?.let { slow(it) }
                    }
                }
            }
            if (count != manifest.sizeBytes) throw EOFException("安装包下载中断，可重试")
            partial.state = null
        }
    }
}
