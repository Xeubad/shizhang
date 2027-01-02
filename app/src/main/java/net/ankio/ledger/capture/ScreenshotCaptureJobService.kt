package net.ankio.ledger.capture

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.ScreenshotFilter
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import org.json.JSONObject

/**
 * Shared MediaStore screenshot scanner and offline OCR processor.
 * Used by both JobScheduler (zero-keepalive fallback) and ScreenshotContentObserver
 * (instant acceleration when the OS-managed notification listener is already connected).
 */
internal object ScreenshotCaptureEngine {
    private val scanMutex = Mutex()
    private const val PENDING_RETRY_DELAY_MS = 700L
    private const val MAX_PENDING_RETRIES = 2

    private data class ScreenshotCandidate(val id: Long, val dateAddedSec: Long)
    private data class QueryResult(val candidates: List<ScreenshotCandidate>, val sawPending: Boolean)

    suspend fun scanNow(app: LedgerApp) = scanMutex.withLock {
        if (!app.ledgerReady || !app.channels.screenshotWatchEnabled() || !app.channels.mediaImagesPermitted()) {
            return@withLock
        }
        val lastSeenId = app.channels.screenshotWatchLastId()
        if (lastSeenId < 0L) {
            ScreenshotCaptureScheduler.initializeBaselineIfNeeded(app)
            return@withLock
        }

        var found = QueryResult(emptyList(), sawPending = false)
        for (attempt in 0..MAX_PENDING_RETRIES) {
            val nowMs = System.currentTimeMillis()
            found = queryFreshScreenshots(app, lastSeenId, nowMs)
            if (found.candidates.isNotEmpty() || !found.sawPending) break
            if (attempt < MAX_PENDING_RETRIES) {
                ScreenshotCaptureJobService.lastOutcome = "pending_retry"
                delay(PENDING_RETRY_DELAY_MS)
            }
        }

        if (found.candidates.isEmpty()) {
            if (found.sawPending) {
                ScreenshotCaptureJobService.lastOutcome = "pending_timeout"
            } else if (
                ScreenshotCaptureJobService.lastOutcome.isBlank() ||
                ScreenshotCaptureJobService.lastOutcome == "pending_retry"
            ) {
                ScreenshotCaptureJobService.lastOutcome = "no_new_screenshot"
            }
            return@withLock
        }

        val nowMs = System.currentTimeMillis()
        var maxSeenId = lastSeenId
        try {
            for (candidate in found.candidates) {
                ScreenshotCaptureJobService.scannedCount++
                ScreenshotCaptureJobService.lastScannedAt = nowMs
                var image = decodePrepared(app, candidate.id)
                if (image == null) {
                    delay(PENDING_RETRY_DELAY_MS)
                    image = decodePrepared(app, candidate.id)
                }
                if (image == null) {
                    ScreenshotCaptureJobService.lastOutcome = "decode_failed"
                    continue
                }
                if (candidate.id > maxSeenId) maxSeenId = candidate.id
                val eventKey = "screenshot_watch:${candidate.id}:${candidate.dateAddedSec}"
                val result = CaptureProcessor(app).processScreenshotWatch(
                    image = image,
                    eventKey = eventKey,
                    allowed = { app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted() },
                )
                when (result) {
                    is IngestResult.Saved -> {
                        ScreenshotCaptureJobService.savedCount++
                        ScreenshotCaptureJobService.lastOutcome = "saved"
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
                            context = app,
                            record = result.record,
                            automatic = true,
                            sourceLabel = "截屏识图",
                        )
                        app.changed()
                    }
                    IngestResult.DuplicateSkipped -> {
                        ScreenshotCaptureJobService.lastOutcome = "duplicate"
                    }
                    is IngestResult.Skipped -> {
                        ScreenshotCaptureJobService.lastOutcome = "skipped"
                    }
                    IngestResult.Ignored -> {
                        ScreenshotCaptureJobService.lastOutcome = "ignored_non_bill"
                    }
                }
            }
        } finally {
            if (maxSeenId > lastSeenId) {
                app.channels.setScreenshotWatchLastId(maxSeenId)
            }
        }
    }

    private fun queryFreshScreenshots(app: LedgerApp, lastSeenId: Long, nowMs: Long): QueryResult {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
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
        var sawPending = false
        runCatching {
            app.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sort,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val addedIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val modifiedIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                val relIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val bucketIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val pendingIdx = cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                var checked = 0
                while (cursor.moveToNext() && checked < 8) {
                    checked++
                    val id = cursor.getLong(idIdx)
                    val added = cursor.getLong(addedIdx)
                    val modified = if (modifiedIdx >= 0) cursor.getLong(modifiedIdx) else 0L
                    val rel = if (relIdx >= 0) cursor.getString(relIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx) else null
                    val pending = if (pendingIdx >= 0) cursor.getInt(pendingIdx) != 0 else false
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 1L
                    val looksLikeScreenshot = ScreenshotFilter.isScreenshot(rel, name, bucket)
                    if (!looksLikeScreenshot) continue
                    if (pending || size <= 0L) {
                        sawPending = true
                        continue
                    }
                    if (!ScreenshotFilter.isFreshCandidate(id, lastSeenId, added, nowMs, false, size, modified)) continue
                    results.add(ScreenshotCandidate(id, added))
                    if (results.size >= 3) break
                }
            }
        }
        return QueryResult(results.reversed(), sawPending)
    }

    private fun decodePrepared(app: LedgerApp, mediaId: Long): ByteArray? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        var sample = 1
        while (maxDim / (sample * 2) >= 1440) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = runCatching {
            app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull() ?: return null
        return try {
            app.recognizer.prepareScreenshot(bitmap, maxDimension = 1440)
        } finally {
            bitmap.recycle()
        }
    }
}

/**
 * Lightweight zero-keepalive MediaStore ContentObserver.
 * Attached only when screenshot watch is enabled and the OS-managed notification listener
 * is already alive, giving <1s response on HyperOS without adding a foreground service.
 */
object ScreenshotContentObserver {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var observer: ContentObserver? = null
    private var pendingDelayJob: Job? = null
    private var activeScanJob: Job? = null
    private var rescanRequested = false
    @Volatile var attached: Boolean = false
        private set

    fun sync(context: Context) {
        val app = context.applicationContext as? LedgerApp ?: return
        val shouldAttach = app.channels.screenshotWatchEnabled() &&
            app.channels.mediaImagesPermitted() &&
            PaymentNotificationListenerService.current != null
        if (shouldAttach) register(app) else unregister(app)
    }

    private fun scheduleScan(app: LedgerApp) {
        synchronized(lock) {
            if (observer == null) return
            if (activeScanJob?.isActive == true) {
                rescanRequested = true
                return
            }
            pendingDelayJob?.cancel()
            pendingDelayJob = app.scope.launch {
                try {
                    delay(350L)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                }
                val startLoop = synchronized(lock) {
                    if (observer == null) return@launch
                    pendingDelayJob = null
                    if (activeScanJob?.isActive == true) {
                        rescanRequested = true
                        false
                    } else {
                        rescanRequested = false
                        activeScanJob = app.scope.launch {
                            runScanLoop(app)
                        }
                        true
                    }
                }
                if (!startLoop) return@launch
            }
        }
    }

    private suspend fun runScanLoop(app: LedgerApp) {
        try {
            while (true) {
                ScreenshotCaptureEngine.scanNow(app)
                val again = synchronized(lock) {
                    val next = rescanRequested && observer != null
                    rescanRequested = false
                    if (!next) activeScanJob = null
                    next
                }
                if (!again) break
                delay(200L)
            }
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                activeScanJob = null
                rescanRequested = false
            }
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                activeScanJob = null
                rescanRequested = false
            }
            ScreenshotCaptureJobService.lastOutcome = "error:${error.javaClass.simpleName}"
            app.executionLog.recordRing(
                "screenshot_watch",
                "observer",
                "failed",
                JSONObject().put("errorType", error.javaClass.simpleName),
            )
        }
    }

    private fun register(app: LedgerApp) {
        synchronized(lock) {
            if (observer != null) return
            val obs = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    if (!app.ledgerReady || !app.channels.screenshotWatchEnabled() || !app.channels.mediaImagesPermitted()) {
                        unregister(app)
                        return
                    }
                    scheduleScan(app)
                }
            }
            runCatching {
                app.contentResolver.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true,
                    obs,
                )
                observer = obs
                attached = true
            }.onFailure { error ->
                observer = null
                attached = false
                app.executionLog.recordRing(
                    "screenshot_watch",
                    "observer",
                    "register_failed",
                    JSONObject().put("errorType", error.javaClass.simpleName),
                )
            }
        }
    }

    fun unregister(context: Context) {
        val current = synchronized(lock) {
            pendingDelayJob?.cancel()
            pendingDelayJob = null
            activeScanJob?.cancel()
            activeScanJob = null
            rescanRequested = false
            val existing = observer ?: return
            observer = null
            attached = false
            existing
        }
        runCatching {
            context.applicationContext.contentResolver.unregisterContentObserver(current)
        }
    }
}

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
                ScreenshotCaptureEngine.scanNow(app)
            } catch (cancelled: CancellationException) {
                throw cancelled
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

    companion object {
        @Volatile internal var scannedCount = 0L
        @Volatile internal var savedCount = 0L
        @Volatile internal var lastOutcome = ""
        @Volatile internal var lastScannedAt = 0L

        fun diagnostics(app: LedgerApp): JSONObject = JSONObject()
            .put("enabled", app.channels.screenshotWatchEnabled())
            .put("permitted", app.channels.mediaImagesPermitted())
            .put("partialOnly", app.channels.mediaImagesPartialOnly())
            .put("observerAttached", ScreenshotContentObserver.attached)
            .put("scheduled", ScreenshotCaptureScheduler.isScheduled(app))
            .put("scannedCount", scannedCount)
            .put("savedCount", savedCount)
            .put("lastOutcome", lastOutcome)
            .put("lastScannedAt", lastScannedAt)
    }
}

object ScreenshotCaptureScheduler {
    private const val JOB_ID = 4725

    fun sync(context: Context, resetBaseline: Boolean = false): Boolean {
        val app = context.applicationContext as? LedgerApp ?: return false
        return if (app.channels.screenshotWatchEnabled() && app.channels.mediaImagesPermitted()) {
            if (resetBaseline || app.channels.screenshotWatchLastId() < 0L) {
                app.channels.setScreenshotWatchLastId(queryMaxMediaId(app))
            }
            val scheduled = if (!resetBaseline && isScheduled(app)) true else schedule(app)
            ScreenshotContentObserver.sync(app)
            ScreenshotContentObserver.attached || scheduled
        } else {
            cancel(app)
            ScreenshotContentObserver.unregister(app)
            false
        }
    }

    fun initializeBaselineIfNeeded(app: LedgerApp) {
        if (app.channels.screenshotWatchLastId() >= 0L) return
        val maxId = queryMaxMediaId(app)
        app.channels.setScreenshotWatchLastId(maxId)
    }

    fun schedule(context: Context): Boolean {
        val app = context.applicationContext as? LedgerApp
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
        val result = runCatching { scheduler.schedule(info) }
        val scheduled = result.getOrNull() == JobScheduler.RESULT_SUCCESS
        if (!scheduled) {
            ScreenshotCaptureJobService.lastOutcome = "schedule_failed"
            app?.executionLog?.recordRing(
                "screenshot_watch",
                "scheduler",
                "failed",
                JSONObject().put(
                    "errorType",
                    result.exceptionOrNull()?.javaClass?.simpleName ?: "result_${result.getOrNull()}",
                ),
            )
        }
        return scheduled
    }

    fun cancel(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }

    fun isScheduled(context: Context): Boolean =
        context.getSystemService(JobScheduler::class.java)?.getPendingJob(JOB_ID) != null

    private fun queryMaxMediaId(context: Context): Long {
        return runCatching {
            val projection = arrayOf(MediaStore.Images.Media._ID)
            val queryArgs = Bundle().apply {
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media._ID))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                queryArgs,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }
}

/**
 * Lightweight boot receiver that only re-arms the zero-keepalive MediaStore JobScheduler trigger
 * and requests notification listener rebind after reboot (Android forbids setPersisted on TriggerContentUri jobs).
 */
class BootCaptureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        ScreenshotCaptureScheduler.sync(context)
        PaymentNotificationListenerService.requestRebindIfPermitted(context)
    }
}
