package net.ankio.ledger.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

internal enum class UpdatePreference { UNDECIDED, DIRECT_ONLY, ACCELERATE }
internal enum class UpdatePhase { MANIFEST, APK }

internal enum class UpdateSource(val host: String) {
    GITHUB("github.com"), MIRROR_3W("gh.3w.pm"), MIRROR_ORG("gh-proxy.org"),
    MIRROR_COM("gh-proxy.com"), MIRROR_ISTEED("cors.isteed.cc"), MIRROR_FAST("ghfast.top")
}

internal sealed interface UpdateResource {
    data object Manifest : UpdateResource
    data class Apk(val url: String, val assetPath: String) : UpdateResource
}

internal class UpdateRoutePolicy(private val channel: UpdateChannel) {
    private fun original(resource: UpdateResource): String = when (resource) {
        UpdateResource.Manifest -> channel.manifestUrl
        is UpdateResource.Apk -> resource.url.also { url ->
            require(isUpdateAssetPath(resource.assetPath))
            val tag = channel.assetTag(url)
            require(tag.startsWith("v") && UPDATE_VERSION.matches(tag.removePrefix("v"))) { "invalid update tag: $tag" }
            channel.assetFilename(url, tag)
        }
    }

    fun start(source: UpdateSource, resource: UpdateResource): URI {
        val official = original(resource)
        return URI(if (source == UpdateSource.GITHUB) official else "https://${source.host}/$official")
    }

    fun redirect(source: UpdateSource, resource: UpdateResource, from: URI, location: String): URI {
        try {
            val to = from.resolve(URI(location))
            require(to.scheme == "https" && to.userInfo == null && to.fragment == null && to.port == -1)
            require(to.rawAuthority == to.host && to.host != null)
            require(source == UpdateSource.GITHUB)
            val initial = start(source, resource)
            when (resource) {
                UpdateResource.Manifest -> {
                    val refUri = URI(channel.manifestRefUrl)
                    if (from == initial && to == refUri) return to
                    require(from == initial || from == refUri)
                    require(to.host == "raw.githubusercontent.com" && to.rawQuery == null &&
                        to.rawPath in setOf(channel.rawManifestPath, channel.rawManifestRefPath))
                }
                is UpdateResource.Apk -> {
                    val canonical = URI(channel.canonicalAssetUrl(resource.url))
                    if (from == initial && canonical != initial && to == canonical) return to
                    require(from == initial || from == canonical)
                    require(to.host in APK_HOSTS && to.rawPath == resource.assetPath)
                }
            }
            return to
        } catch (failure: Exception) {
            throw UpdateTrustFailure("更新线路重定向到未授权地址", failure)
        }
    }

    private companion object {
        val APK_HOSTS = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}

internal class UpdateHttpFailure(val status: Int, val retryAfter: String?) : IOException("更新线路返回 HTTP $status")
internal data class RouteSample(val firstByteMs: Long, val bytesPerSecond: Long)

internal fun retryAfterMillis(value: String?, now: Instant): Long {
    val header = value?.trim().orEmpty()
    if (header.matches(Regex("[0-9]+"))) {
        return (header.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(Long.MAX_VALUE / 1000) * 1000
    }
    return runCatching {
        Duration.between(now, ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
            .toMillis().coerceAtLeast(0)
    }.getOrNull() ?: 600_000L
}

internal class UpdateSources(
    private val preference: () -> UpdatePreference,
    private val clock: () -> Long,
    private val now: () -> Instant
) {
    private data class Health(var failures: Int = 0, var sample: RouteSample? = null)
    private data class Route(val phase: UpdatePhase, val source: UpdateSource)
    private data class Cooldown(val network: Any?, val route: Route)
    private data class ProbeResult(val source: UpdateSource, val sample: RouteSample?)
    private val health = mutableMapOf<Route, Health>()
    private val cooldowns = mutableMapOf<Cooldown, Long>()
    private var networkId: Any? = null
    private var networkEpoch = 0L

    fun canAccelerate() = preference() == UpdatePreference.ACCELERATE
    fun needsConsent() = preference() == UpdatePreference.UNDECIDED
    @Synchronized fun generation() = networkEpoch

    @Synchronized fun available(phase: UpdatePhase, source: UpdateSource, epoch: Long): Boolean {
        if (epoch != networkEpoch) return false
        return clock() >= (cooldowns[Cooldown(networkId, Route(phase, source))] ?: 0)
    }

    @Synchronized fun resetNetwork(id: Any?) {
        if (networkId == id) return
        networkId = id
        networkEpoch++
        health.clear()
        val time = clock()
        cooldowns.values.removeAll { it <= time }
    }

    @Synchronized fun failed(phase: UpdatePhase, source: UpdateSource, epoch: Long, failure: IOException) {
        if (epoch != networkEpoch) return
        val route = Route(phase, source)
        val entry = health.getOrPut(route, ::Health)
        entry.failures = (entry.failures + 1).coerceAtMost(10)
        if (failure is UpdateHttpFailure && failure.status == 429) {
            val time = clock()
            val key = Cooldown(networkId, route)
            val until = time + retryAfterMillis(failure.retryAfter, now()).coerceAtMost(Long.MAX_VALUE - time)
            cooldowns[key] = maxOf(cooldowns[key] ?: 0, until)
        }
    }

    @Synchronized private fun measured(phase: UpdatePhase, source: UpdateSource, epoch: Long, sample: RouteSample) {
        if (epoch == networkEpoch) health.getOrPut(Route(phase, source), ::Health).sample = sample
    }

    @Synchronized fun succeeded(phase: UpdatePhase, source: UpdateSource, epoch: Long) {
        if (epoch != networkEpoch) return
        val entry = health.getOrPut(Route(phase, source), ::Health)
        entry.failures = (entry.failures - 1).coerceAtLeast(0)
    }

    private fun score(phase: UpdatePhase, source: UpdateSource, sample: RouteSample?): Double = synchronized(this) {
        val entry = health[Route(phase, source)]
        val measured = sample ?: entry?.sample
        (measured?.firstByteMs ?: 1500) + 64_000_000.0 / (measured?.bytesPerSecond ?: 64_000).coerceAtLeast(1) +
            (entry?.failures ?: 0) * 1_250
    }

    suspend fun probe(
        phase: UpdatePhase, epoch: Long,
        exclude: Set<UpdateSource>,
        eligible: (RouteSample) -> Boolean = { true },
        fetch: suspend (UpdateSource) -> RouteSample
    ): Pair<UpdateSource, RouteSample>? = coroutineScope {
        if (!canAccelerate()) return@coroutineScope null
        val candidates = synchronized(this@UpdateSources) {
            UpdateSource.entries.filter { it != UpdateSource.GITHUB && it !in exclude && available(phase, it, epoch) }
                .sortedBy { score(phase, it, null) }.take(2)
        }
        if (candidates.isEmpty()) return@coroutineScope null
        val arrivals = Channel<ProbeResult>(candidates.size)
        val workers = candidates.map { source ->
            launch {
                if (!canAccelerate() || !available(phase, source, epoch)) {
                    arrivals.send(ProbeResult(source, null))
                    return@launch
                }
                val sample = try {
                    fetch(source).also { measured(phase, source, epoch, it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: UpdateNetworkChanged) {
                    null
                } catch (_: UpdateTrustFailure) {
                    // 重定向域或资源不符，只淘汰此探测；探测不解析或接受清单。
                    null
                } catch (failure: IOException) {
                    failed(phase, source, epoch, failure)
                    null
                }
                arrivals.send(ProbeResult(source, sample))
            }
        }
        try {
            var winner: Pair<UpdateSource, RouteSample>? = null
            for (attempt in workers.indices) {
                val next = if (winner == null) arrivals.receive() else
                    withTimeoutOrNull(300) { arrivals.receive() } ?: break
                val sample = next.sample?.takeIf(eligible) ?: continue
                if (winner == null || score(phase, next.source, sample) < score(phase, winner.first, winner.second)) {
                    winner = next.source to sample
                }
            }
            winner.takeIf { canAccelerate() && generation() == epoch }
        } finally {
            workers.forEach { it.cancel() }
        }
    }
}

internal class UpdateSpeedWindow(private var startedAt: Long, private var startedBytes: Long = 0) {
    private var lowWindows = 0

    fun record(now: Long, total: Long): Long? {
        val elapsed = now - startedAt
        if (elapsed < 5_000) return null
        val speed = (total - startedBytes) * 1000.0 / elapsed
        lowWindows = if (speed < 64 * 1024) lowWindows + 1 else 0
        startedAt = now
        startedBytes = total
        return if (lowWindows >= 2) speed.roundToLong() else null
    }
}
