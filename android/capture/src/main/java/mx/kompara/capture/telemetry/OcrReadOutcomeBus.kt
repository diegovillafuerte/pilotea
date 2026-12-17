package mx.kompara.capture.telemetry

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The OCR reader's [OcrReadOutcome]s for parse-health telemetry (A-12/B-12). A plain process-wide object like
 * `OcrLifecycleBus`: the OCR lanes have no Hilt graph, and the app's telemetry collector shares their process.
 */
object OcrReadOutcomeBus {
    private val _outcomes = MutableSharedFlow<OcrReadOutcome>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val outcomes: SharedFlow<OcrReadOutcome> = _outcomes.asSharedFlow()

    fun tryEmit(outcome: OcrReadOutcome) {
        _outcomes.tryEmit(outcome)
    }
}
