package mx.kompara.ocr

import mx.kompara.capture.telemetry.OcrReadOutcome
import mx.kompara.capture.telemetry.OcrReadOutcomeBus

/**
 * A-12/B-12: parse-health telemetry's view of the OCR reader, one [OcrReadOutcome] per thing the driver saw. A session
 * is READ at its first publication with payment and FAILED when it ends (replaced or gone) having never had one. Per
 * host, like the pipeline's sessions: leaving a host suspends its offer, and coming back to the same session counts
 * nothing new. The grey notice is UNREAD when it ends with its card unread (gone, retired, not readable any more); a
 * publication within [holdMs] of its first showing is the same card read after all, that session's one attempt (S5
 * review). So is a showing again within [holdMs], after our own notice was in the reader's way.
 */
internal class OcrReadTally(
    private val emit: (OcrReadOutcome) -> Unit = OcrReadOutcomeBus::tryEmit,
    private val holdMs: Long = CardPresenceTracker.DEFAULT_PARSE_CEILING_MS,
) {
    private class Open(val sessionId: String, var read: Boolean = false)
    private class Unread(val host: String, val shownAtMs: Long)
    private val open = mutableMapOf<String, Open>()
    private var unread: Unread? = null

    /** [nowMs] is monotonic, as [noticeShown]'s. */
    fun published(host: String, sessionId: String, paid: Boolean, variant: String?, nowMs: Long) {
        if (held(host, nowMs)) unread = null else noticeEnded()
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

    fun noticeShown(host: String, nowMs: Long) {
        if (held(host, nowMs)) return
        noticeEnded()
        unread = Unread(host, nowMs)
    }

    /** The notice is over with its card unread. */
    fun noticeEnded() {
        unread?.let { emit(OcrReadOutcome(it.host, OcrReadOutcome.Kind.UNREAD)) }
        unread = null
    }

    private fun held(host: String, nowMs: Long) = unread?.let { it.host == host && nowMs - it.shownAtMs < holdMs } == true
}
