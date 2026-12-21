package net.ankio.ledger.ui

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewUpdateTest {
    private fun offer(code: Long, channel: String) = UpdateCheck.Available(
        VerifiedUpdate(UpdateManifest(1, code, "version", "tag", "", "", "", 1, "", Instant.MAX, "", channel), "", byteArrayOf()),
        UpdateSource.GITHUB)

    @Test fun onlyChecksPreviewWhenEnabledAndPreservesStableFallback() = runBlocking {
        val stable = offer(10, UPDATE_CHANNEL)
        val preview = offer(11, PREVIEW_CHANNEL)
        assertEquals(stable, selectUpdate(stable, false) { error("preview was requested while disabled") })
        assertEquals(preview, selectUpdate(stable, true) { preview })
        assertEquals(stable, selectUpdate(stable, true) { offer(10, PREVIEW_CHANNEL) })
        assertEquals(stable, selectUpdate(stable, true) { UpdateCheck.NoChannel })
        assertEquals(stable, selectUpdate(stable, true) { throw IOException("offline") })
    }
}
