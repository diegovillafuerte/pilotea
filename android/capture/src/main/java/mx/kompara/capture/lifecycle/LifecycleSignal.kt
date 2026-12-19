package mx.kompara.capture.lifecycle

import mx.kompara.parsers.model.OfferCard

/**
 * The reduced, framework-free input to [TripLifecycleTracker]'s state machine (B-039).
 *
 * The raw capture stream is rich and lossy; the tracker only needs four facts, so [LifecycleSignal]
 * collapses every [mx.kompara.capture.OfferEvent] (plus window-state classification) into exactly
 * these. Keeping the tracker driven by this tiny vocabulary is what makes it testable against
 * synthetic, virtual-time sequences with no device — the messy "is this screen a trip?" judgement
 * lives entirely in [OfferEventLifecycleMapper] and its data-driven [TripStateHeuristics].
 *
 * Every signal carries the host [packageName] and the event [timestampMs] (host event clock, ms) so
 * the tracker can stamp entities and run its time-window heuristics without an ambient clock.
 */
sealed interface LifecycleSignal {

    val packageName: String
    val timestampMs: Long
    /** The reader's erase count when it was observed: an erase since voids it (Codex final review, finding 1). */
    val erasures: Long

    /** An offer card is on screen, parsed into [card]. The driver hasn't decided yet. */
    data class OfferSeen(
        override val packageName: String,
        override val timestampMs: Long,
        val card: OfferCard,
        override val erasures: Long = 0L,
    ) : LifecycleSignal

    /**
     * Codex 5: the host is still being read on a recognised online or active-trip screen, a phase whose repeats emit
     * nothing else. Throttled by its producer (about every 5 minutes), it only keeps the open shift from ending at
     * the phase's first read: never a trip, offer or pending resolution, and none while the host is gone or offline.
     */
    data class ShiftHeartbeat(override val packageName: String, override val timestampMs: Long,
        override val erasures: Long = 0L) : LifecycleSignal

    /** No readable lifecycle evidence. Never synonymous with idle or completion. */
    data class ObservationLost(override val packageName: String, override val timestampMs: Long,
        override val erasures: Long = 0L) : LifecycleSignal

    /** A completed cancellation, not a cancel button or confirmation dialog. */
    data class TripCancelled(override val packageName: String, override val timestampMs: Long,
        override val erasures: Long = 0L) : LifecycleSignal

    /**
     * The host is showing a **trip-like** screen (navigation/active-trip), per the heuristic markers.
     * Used to confirm an acceptance and to keep an open trip alive. [offerIdentityUnresolved]: the last
     * card before it was of unresolved identity (A-02), so the acceptance cannot be linked to an offer.
     * [tripScreenBeforeOffer]: what was under the last card, as last read. A trip screen read in the few watched
     * seconds before it, through the unread captures of its slide-in (true); another screen, or one watched longer
     * without a trip marker (false); nothing read since the reader started (null). Time without frames is not
     * watched. A trip screen that was already up comes back the same way whether the card was taken, declined or
     * left to time out. [tripScreenReadAt]: when that screen was last read from a marker (null: not known); evidence
     * read before the current shift began says nothing of a card in it (Codex 3, finding 1).
     */
    data class TripStateEntered(
        override val packageName: String,
        override val timestampMs: Long,
        val inProgress: Boolean = false,
        val offerIdentityUnresolved: Boolean = false,
        val tripScreenBeforeOffer: Boolean? = null,
        val tripScreenReadAt: Long? = null,
        override val erasures: Long = 0L,
    ) : LifecycleSignal

    /**
     * The host is showing an **idle / offer-capable** screen (home, waiting-for-request) — no offer
     * card and not a trip. Closes an in-progress trip and is the resting state between offers.
     */
    data class IdleStateEntered(
        override val packageName: String,
        override val timestampMs: Long,
        override val erasures: Long = 0L,
    ) : LifecycleSignal

    /** This signal as observed under the reader's erase count [erasures]. */
    fun observedUnder(erasures: Long): LifecycleSignal = when (this) {
        is OfferSeen -> copy(erasures = erasures)
        is ShiftHeartbeat -> copy(erasures = erasures)
        is ObservationLost -> copy(erasures = erasures)
        is TripCancelled -> copy(erasures = erasures)
        is TripStateEntered -> copy(erasures = erasures)
        is IdleStateEntered -> copy(erasures = erasures)
    }
}
