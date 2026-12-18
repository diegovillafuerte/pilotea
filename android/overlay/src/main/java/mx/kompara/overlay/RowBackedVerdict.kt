package mx.kompara.overlay

import mx.kompara.capture.OfferEvent
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.metrics.OfferRecorder
import mx.kompara.metrics.UnsavedJudgement
import mx.kompara.metrics.recordedMetrics

/**
 * What the chip displays for a published card: the ledger row's frozen evaluation (one judgement
 * for chip and ledger), never the incoming card. [paymentShown] is false when a live OCR frame
 * withheld payment: the durable row keeps its last confirmed payment, but it is not rehydrated
 * into that frame. Replays evaluate through this same function so they assert what production shows.
 */
internal class RowBackedVerdict(val row: OfferEntity, val state: VerdictChipState, val paymentShown: Boolean) {
    companion object {
        suspend fun evaluate(recorder: OfferRecorder, event: OfferEvent.Parsed): RowBackedVerdict {
            // A-05: a write the ledger refused (a full disk, or an erase since the card was read) still paints its
            // judgement; the chip never waits on it.
            val row = try {
                recorder.record(event.card.sessionId ?: "${event.packageName}:${event.timestampMs}",
                    event.card.sessionStartedAt ?: event.timestampMs, OfferMapping.toTripOffer(event.card),
                    event.card.captureSource, event.card.surge, event.timestampMs, event.erasures)
            } catch (unsaved: UnsavedJudgement) {
                unsaved.row
            }
            val evaluation = requireNotNull(row.evaluation)
            // Durable history keeps its last confirmed payment when current OCR confidence is lost.
            // It must not rehydrate that payment into a live frame whose instance confidence withheld it.
            if (event.card.captureSource == "OCR" && event.card.fare == null) {
                return RowBackedVerdict(row, VerdictChipState.unread(PreferredMetric.valueOf(evaluation.unit)), paymentShown = false)
            }
            // Pon Tu Precio (plan 4.4): the amounts that reach the row's frozen limits, in its frozen unit and basis.
            val counters = if (event.card.variant == BID) recorder.counterOffers(row) else null
            return RowBackedVerdict(row, VerdictChipState.from(row.recordedMetrics(), counters), paymentShown = true)
        }

        /** DidiOcrParser's tag for a Pon Tu Precio card. */
        private const val BID = "bid"
    }
}
