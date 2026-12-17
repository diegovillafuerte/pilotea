package mx.kompara.ocr

import mx.kompara.capture.telemetry.OcrReadOutcome
import mx.kompara.capture.telemetry.OcrReadOutcomeBus

/**
 * A-12/B-12: parse-health telemetry's view of the OCR reader, one [OcrReadOutcome] per thing the driver saw. A session
 * is READ at its first publication with payment and FAILED when it ends (replaced or gone) having never had one; each
 * grey notice is UNREAD when it first shows. Per host, like the pipeline's sessions: leaving a host suspends its offer,
 * and coming back to the same session counts nothing new.
 */
internal class OcrReadTally(private val emit: (OcrReadOutcome) -> Unit = OcrReadOutcomeBus::tryEmit) {
    private class Open(val sessionId: String, var read: Boolean = false)
    private val open = mutableMapOf<String, Open>()

    fun published(host: String, sessionId: String, paid: Boolean, variant: String?) {
        if (open[host]?.sessionId != sessionId) {
            ended(host)
            open[host] = Open(sessionId)
        }
        val session = open.getValue(host)
        if (paid && !session.read) {
            session.read = true
            emit(OcrReadOutcome(host, OcrReadOutcome.Kind.READ, variant))
        }
    }

    fun ended(host: String) {
        if (open.remove(host)?.read == false) emit(OcrReadOutcome(host, OcrReadOutcome.Kind.FAILED))
    }

    fun noticeShown(host: String) = emit(OcrReadOutcome(host, OcrReadOutcome.Kind.UNREAD))
}
