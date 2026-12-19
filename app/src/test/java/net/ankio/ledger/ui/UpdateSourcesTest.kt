package net.ankio.ledger.ui

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.time.Instant

class UpdateSourcesTest {
    private val channel = UpdateChannel("Xeubad/huayoupu-ledger")
    private val asset = UpdateResource.Apk("${channel.assetPrefix}v2.1.0/Shizhang.apk",
        "/github-production-release-asset-2e65be/1/01234567-89ab-cdef-0123-456789abcdef")
    private val now = Instant.parse("2026-12-15T00:00:00Z")

    @Test fun eachPurposeAllowsOnlyItsCanonicalResourceAndRedirects() {
        val policy = UpdateRoutePolicy(channel)
        val start = policy.start(UpdateSource.GITHUB, UpdateResource.Manifest)
        val raw = "https://raw.githubusercontent.com${channel.rawManifestRefPath}"
        assertEquals(URI(raw), policy.redirect(UpdateSource.GITHUB, UpdateResource.Manifest, start, raw))
        for (url in listOf(raw.replace("https:", "http:"), "$raw?x=1", raw.replace("shizhang-stable", "main"),
            raw.replace("raw.githubusercontent.com", "raw.githubusercontent.com.evil.test"),
            "https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/1/foo")) {
            assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, UpdateResource.Manifest, start, url) }
        }
        val download = policy.start(UpdateSource.GITHUB, asset)
        assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, asset, download, raw) }
        assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, asset, download, asset.url.replace("v2.1.0", "v2.0.0")) }
        val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/1/01234567-89ab-cdef-0123-456789abcdef?token=fixture"
        assertEquals(URI(cdn), policy.redirect(UpdateSource.GITHUB, asset, download, cdn))
        val objectsCdn = cdn.replace("release-assets.githubusercontent.com", "objects.githubusercontent.com")
        assertEquals(URI(objectsCdn), policy.redirect(UpdateSource.GITHUB, asset, download, objectsCdn))
        val currentCdn = cdn.replace("release-asset-2e65be/", "release-asset/")
        assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, asset, download, currentCdn) }
        assertThrows(UpdateTrustFailure::class.java) {
            policy.redirect(UpdateSource.GITHUB, asset, download, cdn.replace("01234567-89ab-cdef-0123-456789abcdef", "another-object"))
        }
        assertThrows(UpdateTrustFailure::class.java) {
            policy.redirect(UpdateSource.GITHUB, asset, download, currentCdn.replace("release-asset/", "unrelated-object/"))
        }
        assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, asset, URI(cdn), asset.url) }
        val mirror = policy.start(UpdateSource.MIRROR_3W, asset)
        assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.MIRROR_3W, asset, mirror, cdn) }
    }

    @Test fun fourSegmentVersionTagIsAllowed() {
        val policy = UpdateRoutePolicy(channel)
        val fourSegAsset = UpdateResource.Apk("${channel.assetPrefix}v2.4.6.1/Shizhang.apk", asset.assetPath)
        assertEquals(URI(fourSegAsset.url), policy.start(UpdateSource.GITHUB, fourSegAsset))
        assertEquals(
            URI("https://${UpdateSource.MIRROR_3W.host}/${fourSegAsset.url}"),
            policy.start(UpdateSource.MIRROR_3W, fourSegAsset)
        )
    }

    @Test fun renamedRepositoryAllowsCanonicalManifestAndLegacySignedAssetRedirect() {
        val renamed = UpdateChannel("Xeubad/shizhang", setOf("Xeubad/huayoupu-ledger"))
        val policy = UpdateRoutePolicy(renamed)
        val manifestStart = policy.start(UpdateSource.GITHUB, UpdateResource.Manifest)
        val manifestRef = URI(renamed.manifestRefUrl)
        val manifestRaw = "https://raw.githubusercontent.com${renamed.rawManifestRefPath}"
        assertEquals(manifestRef, policy.redirect(UpdateSource.GITHUB, UpdateResource.Manifest, manifestStart, manifestRef.toASCIIString()))
        assertEquals(URI(manifestRaw), policy.redirect(UpdateSource.GITHUB, UpdateResource.Manifest, manifestRef, manifestRaw))
        assertThrows(UpdateTrustFailure::class.java) {
            policy.redirect(UpdateSource.GITHUB, UpdateResource.Manifest, manifestStart,
                "https://raw.githubusercontent.com/Xeubad/huayoupu-ledger/refs/heads/shizhang-stable/update.json")
        }

        val legacyAsset = UpdateResource.Apk(
            "https://github.com/Xeubad/huayoupu-ledger/releases/download/v2.1.0/Shizhang-v2.1.0-arm64-v8a.apk",
            "/github-production-release-asset/1478947824/920c0519-42ec-43a7-8344-786337316a21"
        )
        val legacyStart = policy.start(UpdateSource.GITHUB, legacyAsset)
        val canonicalAsset = URI("https://github.com/Xeubad/shizhang/releases/download/v2.1.0/Shizhang-v2.1.0-arm64-v8a.apk")
        val cdn = "https://release-assets.githubusercontent.com${legacyAsset.assetPath}?token=ok"
        assertEquals(canonicalAsset, policy.redirect(UpdateSource.GITHUB, legacyAsset, legacyStart, canonicalAsset.toASCIIString()))
        assertEquals(URI(cdn), policy.redirect(UpdateSource.GITHUB, legacyAsset, canonicalAsset, cdn))
        assertThrows(UpdateTrustFailure::class.java) {
            policy.redirect(UpdateSource.GITHUB, legacyAsset, legacyStart,
                "https://github.com/OtherUser/shizhang/releases/download/v2.1.0/Shizhang-v2.1.0-arm64-v8a.apk")
        }
    }

    @Test fun preferenceAndPhaseFailureGateAllAcceleratorTraffic() = runBlocking {
        var preference = UpdatePreference.UNDECIDED
        val sources = UpdateSources({ preference }, { 1 }, { now })
        val calls = mutableListOf<UpdateSource>()
        val noProbes: suspend (UpdateSource) -> RouteSample = { calls.add(it); RouteSample(10, 5000) }
        assertFalse(sources.canAccelerate())
        assertNull(sources.probe(UpdatePhase.MANIFEST, 0, emptySet(), fetch = noProbes))
        assertTrue(calls.isEmpty())
        preference = UpdatePreference.DIRECT_ONLY
        assertNull(sources.probe(UpdatePhase.MANIFEST, 0, emptySet(), fetch = noProbes))
        assertTrue(calls.isEmpty())
        preference = UpdatePreference.ACCELERATE
        assertNotNull(sources.probe(UpdatePhase.MANIFEST, 0, emptySet(), fetch = noProbes))
        assertTrue(calls.size in 1..2)
        assertFalse(UpdateSource.GITHUB in calls)
    }

    @Test fun retryAfterAndNetworkReset() {
        var clock = 0L
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { clock }, { now })
        val phase = UpdatePhase.MANIFEST
        val github = UpdateSource.GITHUB
        sources.resetNetwork("network A")
        val a = sources.generation()
        sources.failed(phase, github, a, UpdateHttpFailure(429, "120"))
        assertFalse(sources.available(phase, github, a))
        assertTrue(sources.available(phase, UpdateSource.MIRROR_3W, a))
        assertTrue(sources.available(UpdatePhase.APK, github, a))
        sources.resetNetwork("network B")
        val b = sources.generation()
        assertTrue(sources.available(phase, github, b))
        sources.failed(phase, github, a, UpdateHttpFailure(429, "600"))
        assertTrue(sources.available(phase, github, b))
        clock = 119_999
        sources.resetNetwork("network A")
        val returned = sources.generation()
        assertFalse(sources.available(phase, github, returned))
        clock++
        assertTrue(sources.available(phase, github, returned))
        sources.failed(phase, github, returned, UpdateHttpFailure(429, "broken"))
        clock += 599_999
        assertFalse(sources.available(phase, github, returned))
        clock++
        assertTrue(sources.available(phase, github, returned))
        assertEquals(60_000L, retryAfterMillis("Tue, 15 Dec 2026 00:01:00 GMT", now))
        assertEquals(0L, retryAfterMillis("Mon, 14 Dec 2026 00:01:00 GMT", now))
    }

    @Test fun githubAssetRedirectAllowsOpaqueIdOnlyInsideTheReleaseAssetPath() {
        val policy = UpdateRoutePolicy(channel)
        val asset = asset.copy(assetPath = "/github-production-release-asset/12345/opaque_Object-2026.12")
        val start = policy.start(UpdateSource.GITHUB, asset)
        val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/12345/opaque_Object-2026.12?token=fixture"
        assertEquals(URI(cdn), policy.redirect(UpdateSource.GITHUB, asset, start, cdn))
        for (url in listOf(cdn.replace("opaque_Object-2026.12", ".."), cdn.replace("opaque_Object-2026.12", "%2e%2e"),
            cdn.replace("opaque_Object-2026.12", "a%2Fb"), cdn.replace("opaque_Object-2026.12", "a/b"),
            cdn.replace("release-assets.githubusercontent.com", "release-assets.githubusercontent.com:443"))) {
            assertThrows(UpdateTrustFailure::class.java) { policy.redirect(UpdateSource.GITHUB, asset, start, url) }
        }
    }

    @Test fun slowThresholdRequiresTwoConsecutiveStrictlyLowWindows() {
        val slow = UpdateSpeedWindow(0)
        assertNull(slow.record(4999, 32_000))
        assertNull(slow.record(5000, 32_000))
        assertNull(slow.record(10000, 32_000 + 64 * 1024 * 5))
        assertNull(slow.record(15000, 32_000 + 64 * 1024 * 5 + 1))
        assertEquals(0L, slow.record(20000, 32_000 + 64 * 1024 * 5 + 2))
    }

    @Test fun lowSpeedProbeSelectsAFasterRouteEvenIfTheSlowerOneHasBetterLatency() = runBlocking {
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { 1 }, { now })
        val faster = sources.probe(UpdatePhase.APK, 0, emptySet(), eligible = { it.bytesPerSecond > 48_000 }) {
            if (it == UpdateSource.MIRROR_3W) RouteSample(2, 48_000) else RouteSample(2_000, 60_000)
        }
        assertEquals(UpdateSource.MIRROR_ORG, faster?.first)
        assertNull(sources.probe(UpdatePhase.APK, 0, emptySet(), eligible = { it.bytesPerSecond > 48_000 }) { RouteSample(1, 48_000) })
    }

    @Test fun firstSuccessfulProbeCancelsStalledAlternative() = runBlocking {
        val sources = UpdateSources({ UpdatePreference.ACCELERATE }, { 1 }, { now })
        val slowStarted = CompletableDeferred<Unit>()
        val slowStopped = CompletableDeferred<Unit>()
        val best = sources.probe(UpdatePhase.APK, 0, emptySet()) {
            if (it == UpdateSource.MIRROR_3W) {
                slowStarted.await()
                RouteSample(10, 100_000)
            } else {
                slowStarted.complete(Unit)
                try { awaitCancellation() } finally { slowStopped.complete(Unit) }
            }
        }
        assertEquals(UpdateSource.MIRROR_3W, best?.first)
        assertTrue(slowStopped.isCompleted)
    }
}
