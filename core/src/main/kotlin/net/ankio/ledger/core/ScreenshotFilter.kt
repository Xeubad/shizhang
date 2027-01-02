package net.ankio.ledger.core

/**
 * Pure filtering rules for MediaStore screenshot auto-capture.
 * Keeps ordinary photos, app exports, pending writes, and historical gallery imports out of OCR.
 */
object ScreenshotFilter {
    // Allow 5 minutes for HyperOS/OEM JobScheduler deferrals; older photos stay blocked by id > lastSeenId.
    private const val MAX_AGE_SECONDS = 300L
    private const val MAX_FUTURE_SKEW_SECONDS = 10L

    private val excludedPathMarkers = listOf("shizhang", "拾账", "账单汇总", "huayoupu")
    private val screenshotFolderMarkers = listOf("screenshots", "screenshot", "截屏", "截图")
    private val screenshotNamePrefixes = listOf("screenshot", "screen_shot", "截屏", "截图")

    fun isScreenshot(
        relativePath: String?,
        displayName: String?,
        bucketDisplayName: String? = null,
    ): Boolean {
        val path = relativePath.orEmpty().trim().lowercase()
        val name = displayName.orEmpty().trim().lowercase()
        val bucket = bucketDisplayName.orEmpty().trim().lowercase()
        if (excludedPathMarkers.any { it in path || it in name || it in bucket }) return false
        if (screenshotFolderMarkers.any { it in path || it in bucket }) return true
        return screenshotNamePrefixes.any { name.startsWith(it) }
    }

    fun isFreshCandidate(
        id: Long,
        lastSeenId: Long,
        dateAddedSec: Long,
        nowMs: Long,
        isPending: Boolean,
        sizeBytes: Long = 1L,
        dateModifiedSec: Long = 0L,
    ): Boolean {
        if (isPending || id <= lastSeenId || sizeBytes <= 0L) return false
        val nowSec = nowMs / 1_000L
        val effectiveSec = maxOf(dateAddedSec, dateModifiedSec)
        val ageSec = nowSec - effectiveSec
        return ageSec in -MAX_FUTURE_SKEW_SECONDS..MAX_AGE_SECONDS
    }
}
