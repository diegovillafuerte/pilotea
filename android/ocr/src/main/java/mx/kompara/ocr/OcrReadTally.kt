package mx.kompara.ocr

import mx.kompara.capture.telemetry.OcrReadOutcome
import mx.kompara.capture.telemetry.OcrReadOutcomeBus
import mx.kompara.parsers.model.OfferCard

/**
 * A-12/B-12: parse-health telemetry's view of the OCR reader, one [OcrReadOutcome] per thing the driver saw. A session
 * is READ at its first publication with payment and FAILED when it ends (replaced or gone) having never had one. Per
 * host, like the pipeline's sessions: leaving a host suspends its offer, and coming back to the same session counts
 * nothing new. The grey notice is UNREAD when it ends with its card unread (gone, retired, not readable any more, or
 * [holdMs] after it first showed); a publication on its host within [holdMs] is the same card read after all, that
 * session's one attempt (S5 review), unless what the notice's first frame read (its fare, the parts of its trip leg)
 * differs from the card published: then they are two offers (Codex reader 2, blocker 4). So is a showing again. Leaving
 * the host suspends a notice too: the end of capture does not end its card.
 *
 * These are health counters, so the rule is the simplest honest one. Its errors, each at most one count: a replacement
 * whose notice frame read nothing it reads differently merges into its READ; a card whose notice frame misread its fare
 * or trip leg, read within [holdMs], counts UNREAD and READ; a notice still held when the lane stops is never counted.
 */
internal class OcrReadTally(
    private val emit: (OcrReadOutcome) -> Unit = OcrReadOutcomeBus::tryEmit,
    private val holdMs: Long = CardPresenceTracker.DEFAULT_PARSE_CEILING_MS,
) {
    private class Open(val sessionId: String, var read: Boolean = false)
    private class Unread(val shownAtMs: Long, val card: OfferCard)
    private val open = mutableMapOf<String, Open>()
    private val unread = mutableMapOf<String, Unread>()

    /** [nowMs] is monotonic, as [noticeShown]'s. */
    fun published(host: String, sessionId: String, card: OfferCard, nowMs: Long) {
        expire(nowMs)
        unread.remove(host)?.let { if (differ(it.card, card)) emit(OcrReadOutcome(host, OcrReadOutcome.Kind.UNREAD)) }
        if (open[host]?.sessionId != sessionId) {
            ended(host)
            open[host] = Open(sessionId)
        }
        val session = open.getValue(host)
        if (card.fare != null && !session.read) {
            session.read = true
            emit(OcrReadOutcome(host, OcrReadOutcome.Kind.READ, card.variant))
        }
    }

    fun ended(host: String) {
        if (open.remove(host)?.read == false) emit(OcrReadOutcome(host, OcrReadOutcome.Kind.FAILED))
    }

    /** [card]: the unpublished card the notice's frame parsed. */
    fun noticeShown(host: String, card: OfferCard, nowMs: Long) {
        expire(nowMs)
        if (unread[host]?.let { differ(it.card, card) } == false) return
        noticeEnded(host)
        unread[host] = Unread(nowMs, card)
    }

    /** The notice on [host] is over with its card unread. */
    fun noticeEnded(host: String) {
        if (unread.remove(host) != null) emit(OcrReadOutcome(host, OcrReadOutcome.Kind.UNREAD))
    }

    /** "Borrar datos del teléfono": what is open was read before it, and is never counted (Codex final review, finding 1b). */
    fun forget() {
        open.clear()
        unread.clear()
    }

    /** A notice held [holdMs] is over: its card was not read in the notice's own lifetime. */
    fun expire(nowMs: Long) {
        unread.filterValues { nowMs - it.shownAtMs >= holdMs }.keys.forEach(::noticeEnded)
    }

    private fun differ(a: OfferCard, b: OfferCard) = a.fare != null && b.fare != null && a.fare != b.fare ||
        TripReading.of(a).disagreesWith(TripReading.of(b))
}
