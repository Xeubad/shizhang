package net.ankio.ledger.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import net.ankio.ledger.R
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.isTrustedMerchant
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ledger
import net.ankio.ledger.ui.MainActivity

/**
 * Accessibility-independent recognition feedback dispatcher.
 * - If Accessibility is connected, delegates to ScreenCaptureService's overlay banner.
 * - Otherwise uses native live update (HyperOS Focus Island / Android 16 Promoted) plus a
 *   quiet clickable result notification that opens the saved bill directly.
 */
object CaptureFeedbackNotifier {
    private const val RESULT_CHANNEL = "auto_capture_result"
    private const val BASE_NOTIFICATION_ID = 4720

    fun notifySaved(
        context: Context,
        record: LedgerRecord,
        automatic: Boolean,
        sourceLabel: String? = null,
    ) {
        val cents = record.bill.amountCents
        val display = when {
            record.state == RecordState.REVIEW -> "识别待核对，点此确认"
            cents != null -> "已记账 ¥${Money.display(cents)}"
            else -> "已记账"
        }
        val accessibility = ScreenCaptureService.current
        if (accessibility != null) {
            accessibility.showQueuedFeedback(
                message = display,
                loading = false,
                recordId = record.id.takeIf { record.state == RecordState.POSTED },
                automatic = automatic,
            )
            return
        }
        postSystemResult(context.applicationContext, record, display, sourceLabel)
    }

    fun notifyMessage(context: Context, title: String, detail: String? = null) {
        val accessibility = ScreenCaptureService.current
        if (accessibility != null) {
            accessibility.showQueuedFeedback(
                message = title,
                loading = false,
                recordId = null,
                automatic = false,
            )
            return
        }
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val live = RecognitionLiveUpdate(appContext)
        if (live.show(title, loading = false)) return
        ensureChannel(manager)
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            appContext,
            BASE_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, RESULT_CHANNEL)
            .setSmallIcon(R.drawable.ic_shizhang_notification)
            .setColor(appContext.getColor(R.color.shizhang_caramel))
            .setContentTitle(title)
            .setContentText(detail ?: "点此打开拾账查看")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setTimeoutAfter(8_000L)
            .build()
        manager.notify(BASE_NOTIFICATION_ID, notification)
    }

    private fun postSystemResult(
        appContext: Context,
        record: LedgerRecord,
        headline: String,
        sourceLabel: String?,
    ) {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return

        val store = appContext.ledger.store
        val bill = record.bill
        val merchant = bill.merchant.takeIf(::isTrustedMerchant) ?: "未识别商户"
        val category = store.categoryLabel(bill.direction, bill.category)
        val sign = if (bill.direction == Direction.INCOME) "+" else "−"
        val amountText = bill.amountCents?.let { "$sign¥${Money.display(it)}" }.orEmpty()
        val title = if (record.state == RecordState.REVIEW) {
            if (amountText.isNotEmpty()) "待核对 $amountText" else headline
        } else {
            if (amountText.isNotEmpty()) "已记账 $amountText" else headline
        }
        val summary = listOfNotNull(
            merchant,
            category.takeIf { it.isNotBlank() },
            sourceLabel?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")

        // Show native live update (HyperOS Focus Island / Android 16 Promoted) when supported.
        if (record.state == RecordState.POSTED) {
            runCatching {
                RecognitionLiveUpdate(appContext).showResult(
                    title = title,
                    summary = summary,
                    critical = if (record.state == RecordState.POSTED) "已记账" else "待核对",
                )
            }
        }

        // Also post a quiet clickable notification so the user can open the bill directly
        // to adjust account, category, or reimbursement without Accessibility overlay.
        ensureChannel(manager)
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            action = MainActivity.OPEN_RECORD
            putExtra("recordId", record.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val requestCode = BASE_NOTIFICATION_ID + ((record.id and 0xFFL).toInt()) + 1
        val pending = PendingIntent.getActivity(
            appContext,
            requestCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, RESULT_CHANNEL)
            .setSmallIcon(R.drawable.ic_shizhang_notification)
            .setColor(appContext.getColor(R.color.shizhang_caramel))
            .setContentTitle(title)
            .setContentText("$summary · 点此修改账户或报销")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify(requestCode, notification)
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(RESULT_CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                RESULT_CHANNEL,
                "自动记账结果",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "通知或截屏自动记账完成后展示结果，点击可直接编辑账单"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }
}
