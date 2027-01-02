package net.ankio.ledger.capture

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.launch
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.PaymentNotificationParser
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ledger
import org.json.JSONObject

/**
 * Opt-in notification listener for payment receipts (WeChat Pay, Alipay, UnionPay).
 * Works independently of accessibility view trees (including WeChat 8.0.81+ blank trees).
 */
class PaymentNotificationListenerService : NotificationListenerService() {
    private val seenKeys = LinkedHashSet<String>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        current = this
        ledger.executionLog.recordRing("notification_auto", "service", "connected")
        ScreenshotContentObserver.sync(applicationContext)
        ledger.changed()
    }

    override fun onListenerDisconnected() {
        if (current === this) current = null
        ledger.executionLog.recordRing("notification_auto", "service", "disconnected")
        ScreenshotContentObserver.sync(applicationContext)
        ledger.changed()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (current === this) current = null
        ScreenshotContentObserver.sync(applicationContext)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.isOngoing) return
        if (!ledger.ledgerReady || !ledger.channels.notificationAutoEnabled()) return
        val pkg = sbn.packageName ?: return
        if (pkg !in PaymentNotificationParser.SUPPORTED_PACKAGES) return
        receivedCount++
        lastPackage = pkg
        lastAt = System.currentTimeMillis()

        val dedupeKey = "${sbn.key}|${sbn.postTime}"
        synchronized(seenKeys) {
            if (!seenKeys.add(dedupeKey)) return
            while (seenKeys.size > 64) {
                val first = seenKeys.iterator().next()
                seenKeys.remove(first)
            }
        }

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: sbn.notification?.tickerText?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()

        val match = PaymentNotificationParser.parse(
            packageName = pkg,
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            postedAt = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
        if (match == null) {
            lastOutcome = "ignored"
            return
        }

        matchedCount++
        val app = ledger
        app.scope.launch {
            try {
                val result = app.coordinator.acceptRecognition(
                    capture = Capture(Source.NOTIFICATION, pkg, match.rawSummary, sbn.postTime),
                    bill = match.bill,
                    eventKey = match.eventKey,
                    requireReview = false,
                    automatic = true,
                    allowed = { app.channels.notificationAutoEnabled() },
                )
                when (result) {
                    is IngestResult.Saved -> {
                        savedCount++
                        lastOutcome = "saved"
                        val cents = result.record.bill.amountCents
                        val display = when {
                            result.record.state == RecordState.REVIEW -> "通知识别待核对，请打开账单"
                            cents != null -> "已记账 ¥${Money.display(cents)}"
                            else -> "已记账"
                        }
                        if (result.record.state == RecordState.POSTED) {
                            app.captureHealth.successful(result.record.id, pkg)
                        }
                        app.channels.status(display)
                        app.executionLog.recordRing(
                            "notification_auto", "ingest", "saved",
                            JSONObject().put("package", pkg).put("state", result.record.state.name)
                        )
                        CaptureFeedbackNotifier.notifySaved(
                            context = this@PaymentNotificationListenerService,
                            record = result.record,
                            automatic = true,
                            sourceLabel = "通知记账",
                        )
                        app.changed()
                    }
                    IngestResult.DuplicateSkipped -> {
                        lastOutcome = "duplicate"
                        app.executionLog.recordRing(
                            "notification_auto", "ingest", "duplicate",
                            JSONObject().put("package", pkg)
                        )
                    }
                    is IngestResult.Skipped -> {
                        lastOutcome = "skipped"
                        app.executionLog.recordRing(
                            "notification_auto", "ingest", "skipped",
                            JSONObject().put("package", pkg)
                        )
                    }
                    IngestResult.Ignored -> {
                        lastOutcome = "ignored"
                    }
                }
            } catch (error: Exception) {
                lastOutcome = "error:${error.javaClass.simpleName}"
                app.executionLog.recordRing(
                    "notification_auto", "ingest", "failed",
                    JSONObject().put("package", pkg).put("errorType", error.javaClass.simpleName)
                )
            }
        }
    }

    companion object {
        @Volatile var current: PaymentNotificationListenerService? = null
            private set
        @Volatile private var receivedCount = 0L
        @Volatile private var matchedCount = 0L
        @Volatile private var savedCount = 0L
        @Volatile private var lastPackage = ""
        @Volatile private var lastOutcome = ""
        @Volatile private var lastAt = 0L

        fun requestRebindIfPermitted(context: Context): Boolean {
            val app = context.applicationContext as? net.ankio.ledger.LedgerApp ?: return false
            if (!app.channels.notificationAutoEnabled() || !app.channels.notificationListenerPermitted() || current != null) {
                return false
            }
            val component = ComponentName(app, PaymentNotificationListenerService::class.java)
            return runCatching {
                NotificationListenerService.requestRebind(component)
                app.executionLog.recordRing("notification_auto", "service", "rebind_requested")
                true
            }.getOrElse { error ->
                app.executionLog.recordRing(
                    "notification_auto",
                    "service",
                    "rebind_failed",
                    JSONObject().put("errorType", error.javaClass.simpleName),
                )
                false
            }
        }

        fun diagnostics(app: net.ankio.ledger.LedgerApp): JSONObject = JSONObject()
            .put("enabled", app.channels.notificationAutoEnabled())
            .put("permitted", app.channels.notificationListenerPermitted())
            .put("connected", current != null)
            .put("receivedCount", receivedCount)
            .put("matchedCount", matchedCount)
            .put("savedCount", savedCount)
            .put("lastPackage", lastPackage)
            .put("lastOutcome", lastOutcome)
            .put("lastAt", lastAt)
    }
}
