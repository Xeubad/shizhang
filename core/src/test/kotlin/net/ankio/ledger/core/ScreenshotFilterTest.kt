package net.ankio.ledger.core

import org.junit.Assert.*
import org.junit.Test

class ScreenshotFilterTest {
    @Test fun detectsStandardAndroidAndChineseOemScreenshotPaths() {
        assertTrue(ScreenshotFilter.isScreenshot("DCIM/Screenshots/", "Screenshot_2026-12-30.jpg", "Screenshots"))
        assertTrue(ScreenshotFilter.isScreenshot("Pictures/Screenshots/", "IMG_001.png", "Screenshots"))
        assertTrue(ScreenshotFilter.isScreenshot("DCIM/截屏/", "20261230.png", "截屏"))
        assertTrue(ScreenshotFilter.isScreenshot("Pictures/", "Screenshot_20261230_1600.png", "Pictures"))
    }

    @Test fun rejectsOrdinaryPhotosAndShizhangExports() {
        assertFalse(ScreenshotFilter.isScreenshot("DCIM/Camera/", "IMG_20261230_1600.jpg", "Camera"))
        assertFalse(ScreenshotFilter.isScreenshot("Pictures/WeiXin/", "mmexport12345.jpg", "WeiXin"))
        assertFalse(ScreenshotFilter.isScreenshot("Pictures/ShiZhang/", "Screenshot_export.png", "ShiZhang"))
        assertFalse(ScreenshotFilter.isScreenshot("Documents/拾账账单汇总/", "截图汇总.png", "拾账"))
    }

    @Test fun enforcesCursorFreshnessAndNonPendingState() {
        val nowMs = 1_800_000_000_000L
        val nowSec = nowMs / 1_000L
        assertTrue(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 3, nowMs = nowMs, isPending = false, sizeBytes = 42_000L))
        // HyperOS JobScheduler delay tolerance (within 5 minutes)
        assertTrue(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 120, nowMs = nowMs, isPending = false, sizeBytes = 42_000L))
        // Recently flushed screenshot whose DATE_MODIFIED is fresh even if DATE_ADDED was older
        assertTrue(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 400, nowMs = nowMs, isPending = false, sizeBytes = 42_000L, dateModifiedSec = nowSec - 5))
        assertFalse(ScreenshotFilter.isFreshCandidate(id = 104L, lastSeenId = 104L, dateAddedSec = nowSec - 3, nowMs = nowMs, isPending = false))
        assertFalse(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 3, nowMs = nowMs, isPending = true))
        assertFalse(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 400, nowMs = nowMs, isPending = false))
        assertFalse(ScreenshotFilter.isFreshCandidate(id = 105L, lastSeenId = 104L, dateAddedSec = nowSec - 3, nowMs = nowMs, isPending = false, sizeBytes = 0L))
    }
}
