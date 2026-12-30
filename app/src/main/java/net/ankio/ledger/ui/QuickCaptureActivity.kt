package net.ankio.ledger.ui

import android.app.Activity
import android.os.Bundle
import net.ankio.ledger.capture.ScreenCaptureService

/**
 * Transparent trampoline launched by QuickCaptureTileService so Android collapses
 * the Quick Settings shade cleanly before ScreenCaptureService acquires the frame.
 */
class QuickCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = ScreenCaptureService.current
        if (service != null) {
            service.captureFromTile()
        } else {
            startActivity(
                android.content.Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.OPEN_IMAGE_PICKER
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
