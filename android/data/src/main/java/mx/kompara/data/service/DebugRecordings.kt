package mx.kompara.data.service

import java.io.File

/**
 * Debug builds record offer cards in the app's external files (A-11): OCR frames with their screen text
 * ([OCR_FRAMES], OfferFramePipeline) and node snapshots ([SNAPSHOTS], FileSnapshotRecorder). Both hold real
 * addresses, so they go with "Borrar datos del teléfono", and a release build erases what a debug install left.
 */
object DebugRecordings {
    const val OCR_FRAMES = "ocr-fixtures"
    const val SNAPSHOTS = "fixtures"

    /** Deletes both directories under [externalFilesDir] (null: no external storage, nothing to erase); true when none is left. */
    fun erase(externalFilesDir: File?): Boolean = externalFilesDir == null || listOf(OCR_FRAMES, SNAPSHOTS).all {
        val directory = File(externalFilesDir, it)
        !directory.exists() || directory.deleteRecursively()
    }
}
