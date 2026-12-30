package net.ankio.ledger.capture

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import net.ankio.ledger.ui.MainActivity
import net.ankio.ledger.ui.QuickCaptureActivity

/**
 * Quick Settings tile for one-tap screenshot bill recognition.
 * - When Accessibility is connected: collapses the shade via QuickCaptureActivity and captures one
 *   explicit user-authorized frame (works on WeChat 8.0.81+ where the view tree is blank).
 * - Otherwise: opens MainActivity directly into the screenshot picker.
 */
class QuickCaptureTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val canDirectCapture = ScreenCaptureService.current != null
        val intent = if (canDirectCapture) {
            Intent(this, QuickCaptureActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                action = MainActivity.OPEN_IMAGE_PICKER
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(
                this,
                if (canDirectCapture) 4711 else 4712,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            launchLegacy(intent)
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun launchLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val connected = ScreenCaptureService.current != null
        tile.label = "拾账识图"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (connected) "识别当前页" else "选图识别"
        }
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
