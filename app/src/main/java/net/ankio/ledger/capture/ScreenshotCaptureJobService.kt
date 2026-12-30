package net.ankio.ledger.capture

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.ScreenshotFilter
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import org.json.JSONObject

/**
 * Zero-keepalive system screenshot auto-bookkeeping job.
 * Woken on-demand by Android JobScheduler when MediaStore records a new screenshot, runs
 * local PP-OCRv6 Tiny once (releasing model memory immediately), and exits with 0 idle RAM/CPU.
 */
class ScreenshotCaptureJobService : JobService() {
    private var runningJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = ledger
        if (!app.ledgerReady || !app.channels.screenshotWatchEnabled() || !app.channels.mediaImagesPermitted()) {
            ScreenshotCaptureScheduler.cancel(this)
            return false
        }
        runningJob?.cancel()
        runningJob = app.scope.launch {
            try {
                processLatestScreenshots(app)
            } catch (error: Exception) {
                lastOutcome = "error:${error.javaClass.simpleName}"
                app.executionLog.recordRing(
                    "screenshot_watch",
                    "job",
                    "failed",
                    JSONObject().put("errorType", error.javaClass.simpleName),
                )
            } finally {
                // Re-arm the content trigger for future screenshots if still enabled.
                if (app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted()) {
                    ScreenshotCaptureScheduler.schedule(applicationContext)
                }
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJob?.cancel()
        runningJob = null
        val app = ledger
        if (app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted()) {
            ScreenshotCaptureScheduler.schedule(applicationContext)
        }
        return false
    }

    private suspend fun processLatestScreenshots(app: LedgerApp) {
        val nowMs = System.currentTimeMillis()
        val lastSeenId = app.channels.screenshotWatchLastId()
        val candidates = queryFreshScreenshots(lastSeenId, nowMs)
        if (candidates.isEmpty()) return

        var maxSeenId = lastSeenId
        for (candidate in candidates) {
            if (candidate.id > maxSeenId) maxSeenId = candidate.id
            scannedCount++
            lastScannedAt = nowMs
            val image = decodePrepared(app, candidate.id) ?: continue
            val eventKey = "screenshot_watch:${candidate.id}:${candidate.dateAddedSec}"
            val result = CaptureProcessor(app).processScreenshotWatch(
                image = image,
                eventKey = eventKey,
                allowed = { app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted() },
            )
            when (result) {
                is IngestResult.Saved -> {
                    savedCount++
                    lastOutcome = "saved"
                    if (result.record.state == RecordState.POSTED) {
                        app.captureHealth.successful(result.record.id, "screenshot_watch")
                    }
                    app.executionLog.recordRing(
                        "screenshot_watch",
                        "ingest",
                        "saved",
                        JSONObject().put("state", result.record.state.name)
                            .put("supplemented", result.supplemented),
                    )
                    CaptureFeedbackNotifier.notifySaved(
                        context = this,
                        record = result.record,
                        automatic = true,
                        sourceLabel = "截屏识图",
                    )
                    app.changed()
                }
                IngestResult.DuplicateSkipped -> {
                    lastOutcome = "duplicate"
                }
                is IngestResult.Skipped -> {
                    lastOutcome = "skipped"
                }
                IngestResult.Ignored -> {
                    lastOutcome = "ignored_non_bill"
                }
            }
        }
        if (maxSeenId > lastSeenId) {
            app.channels.setScreenshotWatchLastId(maxSeenId)
        }
    }

    private data class ScreenshotCandidate(val id: Long, val dateAddedSec: Long)

    private fun queryFreshScreenshots(lastSeenId: Long, nowMs: Long): List<ScreenshotCandidate> {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.IS_PENDING,
            MediaStore.Images.Media.SIZE,
        )
        val selection = "${MediaStore.Images.Media._ID} > ?"
        val args = arrayOf(lastSeenId.toString())
        val sort = "${MediaStore.Images.Media._ID} DESC"
        val results = mutableListOf<ScreenshotCandidate>()
        runCatching {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sort,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val addedIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val relIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val bucketIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val pendingIdx = cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                var checked = 0
                while (cursor.moveToNext() && checked < 6) {
                    checked++
                    val id = cursor.getLong(idIdx)
                    val added = cursor.getLong(addedIdx)
                    val rel = if (relIdx >= 0) cursor.getString(relIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx) else null
                    val pending = if (pendingIdx >= 0) cursor.getInt(pendingIdx) != 0 else false
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 1L
                    if (!ScreenshotFilter.isFreshCandidate(id, lastSeenId, added, nowMs, pending, size)) continue
                    if (!ScreenshotFilter.isScreenshot(rel, name, bucket)) continue
                    results.add(ScreenshotCandidate(id, added))
                    if (results.size >= 3) break
                }
            }
        }
        return results.reversed()
    }

    private fun decodePrepared(app: LedgerApp, mediaId: Long): ByteArray? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        var sample = 1
        while (maxDim / (sample * 2) >= 1440) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull() ?: return null
        return try {
            app.recognizer.prepareScreenshot(bitmap, maxDimension = 1440)
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        @Volatile private var scannedCount = 0L
        @Volatile private var savedCount = 0L
        @Volatile private var lastOutcome = ""
        @Volatile private var lastScannedAt = 0L

        fun diagnostics(app: LedgerApp): JSONObject = JSONObject()
            .put("enabled", app.channels.screenshotWatchEnabled())
            .put("permitted", app.channels.mediaImagesPermitted())
            .put("scheduled", ScreenshotCaptureScheduler.isScheduled(app))
            .put("scannedCount", scannedCount)
            .put("savedCount", savedCount)
            .put("lastOutcome", lastOutcome)
            .put("lastScannedAt", lastScannedAt)
    }
}

object ScreenshotCaptureScheduler {
    private const val JOB_ID = 4725

    fun sync(context: Context) {
        val app = context.applicationContext as? LedgerApp ?: return
        if (app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted()) {
            initializeBaselineIfNeeded(app)
            schedule(app)
        } else {
            cancel(app)
        }
    }

    fun initializeBaselineIfNeeded(app: LedgerApp) {
        if (app.channels.screenshotWatchLastId() >= 0L) return
        val maxId = queryMaxMediaId(app)
        app.channels.setScreenshotWatchLastId(maxId)
    }

    fun schedule(context: Context): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        val trigger = JobInfo.TriggerContentUri(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS,
        )
        val info = JobInfo.Builder(
            JOB_ID,
            ComponentName(context, ScreenshotCaptureJobService::class.java),
        )
            .addTriggerContentUri(trigger)
            .setTriggerContentUpdateDelay(450L)
            .setTriggerContentMaxDelay(1_500L)
            .build()
        return scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
    }

    fun cancel(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }

    fun isScheduled(context: Context): Boolean =
        context.getSystemService(JobScheduler::class.java)?.getPendingJob(JOB_ID) != null

    private fun queryMaxMediaId(context: Context): Long {
        return runCatching {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val sort = "${MediaStore.Images.Media._ID} DESC"
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sort,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }
}

/**
 * Lightweight boot receiver that only re-arms the zero-keepalive MediaStore JobScheduler trigger
 * after device reboot (because Android forbids setPersisted(true) on TriggerContentUri jobs).
 */
class BootCaptureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        ScreenshotCaptureScheduler.sync(context)
    }
}
