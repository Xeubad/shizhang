package net.ankio.ledger.data

import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionLogChannelsTest {
    @Test fun allowsAllNewCaptureChannels() {
        val required = setOf(
            "system",
            "ocr",
            "image",
            "model",
            "payment_auto",
            "assistant",
            "crash",
            "notification_auto",
            "screenshot_watch",
            "voice_assistant",
            "tile",
        )
        assertTrue(
            "Missing channels: ${required - ExecutionLog.ALLOWED_CHANNELS}",
            ExecutionLog.ALLOWED_CHANNELS.containsAll(required),
        )
    }
}
