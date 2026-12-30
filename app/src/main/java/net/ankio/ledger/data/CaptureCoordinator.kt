package net.ankio.ledger.data

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.ankio.ledger.core.*
import net.ankio.ledger.ledger

class CaptureCoordinator(context: Context) {
    private val app = context.ledger
    private val mutex = Mutex()

    suspend fun acceptRecognition(capture: Capture, bill: ParsedBill?, screenshot: ByteArray? = null, merchantIcon: ByteArray? = null, eventKey:String?=null, requireReview:Boolean=false, automatic:Boolean=false, allowed: () -> Boolean): IngestResult = mutex.withLock {
        if (!allowed() || bill == null) return@withLock IngestResult.Ignored
        val ticket = MigrationGate.process.ticket() ?: return@withLock IngestResult.Ignored
        synchronized(app.channels) {
            synchronized(app.store) {
                if (!MigrationGate.process.valid(ticket) || !allowed()) IngestResult.Ignored
                else {
                    val defaultCategory = if (automatic && (capture.source == Source.OCR || capture.source == Source.NOTIFICATION))
                        app.channels.defaultCategory(capture.origin) else null
                    app.store.ingest(capture.copy(text = capture.text.take(32_768)), bill, eventKey=eventKey,
                        screenshot=screenshot, merchantIcon=merchantIcon, requireReview=requireReview, defaultCategory=defaultCategory).also {
                        if (it is IngestResult.Saved || it == IngestResult.DuplicateSkipped && merchantIcon!=null) app.changed()
                    }
                }
            }
        }
    }


}
