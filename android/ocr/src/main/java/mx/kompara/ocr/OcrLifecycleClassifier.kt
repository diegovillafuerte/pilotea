package mx.kompara.ocr

import mx.kompara.capture.lifecycle.LifecycleSignal
import mx.kompara.parsers.model.OfferCard

/**
 * Turns the OCR service's per-frame observations into the [LifecycleSignal] stream the B-039
 * [mx.kompara.capture.lifecycle.TripLifecycleTracker] consumes (via [OcrLifecycleBus]) — the OCR
 * analogue of `:capture`'s `OfferEventLifecycleMapper`.
 *
 * OCR runs ~3×/s, so this emits only on a phase change, a new offer session or newly read fields.
 * The tracker's idle/trip handlers and shift heartbeat would otherwise be hammered with a DB write every frame.
 * A transition keeps a shift alive across normal between-offer waits (the 30-min inactivity gap); a recognised
 * online or trip screen read on for longer sends a shift-only heartbeat every 5 minutes (Codex 5).
 *
 * Phases:
 *  - **OFFER** — an offer card is on screen, per the caller's **debounced** [offerPresent] flag
 *    (the overlay's `CardPresenceTracker.isPresent()` — held through transient garbled frames, only
 *    false once the card is really gone). [LifecycleSignal.OfferSeen] is emitted at the start of an
 *    offer session, then only when previously missing inputs become readable. The session
 *    is NOT keyed on the OCR-derived numbers: the same card's distance can flicker frame-to-frame
 *    (TD-028: "1.4 km" ↔ "14 km"), so keying on them would spawn duplicate ledger offers; and it does
 *    not end on a single no-parse frame, so a one-frame OCR dropout can't split one offer into two.
 *  - **TRIP** — no card/signature, [OcrTripMarkers] match → [LifecycleSignal.TripStateEntered].
 *  - **IDLE** — explicit idle/completion text; unrecognized screens remain unknown.
 *
 * ## Platform attribution
 * OCR captures the whole screen and can't see the foreground package itself, so the caller passes
 * the authoritative `hostPackage` (the parsed card's platform, else the accessibility service's
 * fresh foreground host) and only invokes this while a target app is confirmed foreground. Trip/idle
 * are attributed to that host — so a second target app can't mutate the first's ledger, and the
 * shift can start at the first host screen seen (not only at the first offer). Caller must skip
 * Kompara's own UI frames (it does — `KomparaUiGuard`).
 *
 * **Not thread-safe** — the holder mutates plain fields. The OCR service drives it from a single
 * sequential consumer (one frame fully processed before the next), which is also what keeps the
 * emitted signals in frame order.
 *
 * Pure and clock-free aside from the caller-supplied timestamp, so it is unit-testable on the JVM.
 */
class OcrLifecycleClassifier(private val markers: OcrTripMarkers = OcrTripMarkers.DEFAULT) {

    private enum class Phase { NONE, OFFER, ACCEPTED, TRIP, IDLE, UNKNOWN, CANCELLED }

    private var phase = Phase.NONE
    private var offerEmitted = false
    private var emittedCard: OfferCard? = null
    private var sessionOfferKey: String? = null
    private var lastHost: String? = null
    /** A-02: the last published card was of unresolved identity (possibly the next offer's first frame). */
    private var offerIdentityUnresolved = false
    /** A-04 review: what was under the current card (see [LifecycleSignal.TripStateEntered.tripScreenBeforeOffer]). */
    private var tripScreenBeforeOffer: Boolean? = null
    /** When the screen under the current card was last read from a marker ([LifecycleSignal.TripStateEntered.tripScreenReadAt]). */
    private var tripScreenReadAt: Long? = null
    /**
     * A-04 review, round 2: the screen under the reader as last read: a trip screen (true), another screen (false)
     * or none yet (null), and how long it has been watched since without a marker. Only watched time counts: a
     * stretch with no frames (a frozen reader, another app in front, capture lost) adds none. A card keeps what
     * was under it.
     */
    private var screen: Boolean? = null
    private var unreadForMs = 0L
    /** When [screen] was last read from a marker; kept across a suspension with the screen itself. */
    private var screenReadAt: Long? = null
    /** The last frame folded in; null at start and after observation was lost. */
    private var lastFrameAt: Long? = null
    /** Codex 5: when this host's last phase signal or shift heartbeat went out. */
    private var lastSignalAt: Long? = null

    /**
     * Reset to the initial phase. Called when capture restarts (re-consent) so a stale OFFER phase
     * (with offerEmitted already true) can't swallow the next real offer's [LifecycleSignal.OfferSeen].
     */
    fun reset() {
        phase = Phase.NONE
        offerEmitted = false
        emittedCard = null
        sessionOfferKey = null
        lastHost = null
        offerIdentityUnresolved = false
        tripScreenBeforeOffer = null; tripScreenReadAt = null
        screen = null; unreadForMs = 0L; screenReadAt = null; lastFrameAt = null
        lastSignalAt = null
    }

    /**
     * Suspension retains deduplication and emitted fields for this host's unchanged card, and the screen last
     * read with its time: the time until observation resumes was not watched (A-04 review). The tracker discards
     * that screen once a new shift began after it (Codex 3, finding 1).
     */
    fun onObservationLost(timestampMs: Long): LifecycleSignal? {
        lastFrameAt = null
        return lastHost?.let { LifecycleSignal.ObservationLost(it, timestampMs) }
    }

    /** Losing capture ends observation, never the trip. A later observed state resolves it. */
    fun onCaptureEnd(timestampMs: Long): LifecycleSignal? {
        val pkg = lastHost
        reset()
        return pkg?.let { LifecycleSignal.ObservationLost(it, timestampMs) }
    }

    /**
     * Fold one OCR frame into the lifecycle.
     *
     * @param joinedText the frame's OCR text, joined.
     * @param card the parsed offer for this frame, or null.
     * @param offerPresent the caller's **debounced** "an offer card is on screen" flag
     *   (`CardPresenceTracker.isPresent()`); true through transient garbled frames so the session
     *   doesn't split, false only once the card has really left.
     * @param hostPackage the foreground target app this frame belongs to — `card.platform` when a
     *   card parsed, otherwise the accessibility service's fresh foreground host. The caller only
     *   invokes this when a target app is confirmed foreground, so trip/idle are attributed to IT
     *   (not the last offer's platform) — a second target app can't mutate the first's ledger.
     * @param timestampMs wall-clock epoch ms, used to stamp the signal (matches `OfferEntity.seenAt`).
     * @param identityUnresolved the pipeline could not tell this card from the next offer (a pending
     *   replacement, a contradiction, a readable trip component of another trip, or a recognised card it never
     *   publishes): the acceptance veto (Codex 3, finding 3), not the payment's decision. A trip screen after it links
     *   no offer until a card re-establishes an identity (A-02).
     * @param online the frame shows confirmed online idle chrome ([OcrTripMarkers.isConfirmedIdleChrome]).
     * @return a signal to publish, or null when nothing changed (steady phase / same offer session), except a
     *   throttled [LifecycleSignal.ShiftHeartbeat] while a recognised online or trip screen keeps being read.
     */
    fun onFrame(
        joinedText: String,
        card: OfferCard?,
        offerPresent: Boolean,
        hostPackage: String,
        timestampMs: Long,
        observedIdle: Boolean = false,
        transition: OcrLifecycleTransition = markers.transition(joinedText),
        identityUnresolved: Boolean = false,
        online: Boolean = markers.isConfirmedIdleChrome(joinedText),
    ): LifecycleSignal? {
        val hostChanged = lastHost != hostPackage
        if (hostChanged) {
            phase = Phase.NONE; offerEmitted = false; sessionOfferKey = null; offerIdentityUnresolved = false
            tripScreenBeforeOffer = null; tripScreenReadAt = null; screen = null; unreadForMs = 0L; screenReadAt = null
            lastFrameAt = null
        }
        lastHost = hostPackage
        // A-04 review: a gap with no frames (a frozen reader, another app, Kompara's own screen) is not watched time,
        // nor is a wall clock stepping back.
        lastFrameAt?.let { timestampMs - it }?.takeIf { it in 0..SCREEN_SPAN_MS }?.let { unreadForMs += it }
        lastFrameAt = timestampMs
        // OFFER phase: an offer card is on screen (debounced), parsed this frame or not.
        if (offerPresent) {
            val entering = phase != Phase.OFFER
            if (entering) {
                offerEmitted = false // a fresh offer session begins
                // A trip screen already up before the card comes back alike whether it is taken or not. The card
                // slides up over the bottom markers, so the captures just before it may read nothing. A screen read and
                // then watched a while without a marker is not one; a screen never read (a reader restarted mid-trip)
                // stays unknown however long it is watched.
                tripScreenBeforeOffer = screen?.let { if (unreadForMs > SCREEN_SPAN_MS) false else it }
                tripScreenReadAt = screenReadAt
            }
            // The card hides the screen under it: what was under it stays known until the card leaves.
            screen = tripScreenBeforeOffer; unreadForMs = 0L
            phase = Phase.OFFER
            // A garbled frame holds the session, nothing to emit yet. A card the pipeline cannot tell from the next
            // offer, one it never publishes among them (Codex 2), leaves the held offer no acceptance candidate.
            if (card == null) { if (identityUnresolved) offerIdentityUnresolved = true; return null }
            // Until a card re-establishes the held identity, the held offer is no acceptance candidate.
            offerIdentityUnresolved = identityUnresolved
            // The pipeline assigns an instance UUID before payment confirmation. A structural
            // replacement emits a new OfferSeen even with identical legs and unread payment;
            // missing or briefly misread fields keep the UUID. Fare changes are confirmed upstream.
            // The legacy fallback is for callers without assigned sessions, not the OCR pipeline.
            val key = card.sessionId ?: "${card.platform}|${card.fare}"
            if (key != sessionOfferKey) {
                offerEmitted = false
                sessionOfferKey = key
            }
            val enriched = if (offerEmitted) emittedCard?.enrichedWith(card) else card
            return if (!offerEmitted || enriched != emittedCard) {
                offerEmitted = true
                emittedCard = enriched
                LifecycleSignal.OfferSeen(card.platform, timestampMs, requireNotNull(enriched))
            } else {
                null // same offer session, distance/duration may have jittered — do NOT re-emit
            }
        }

        // A random map, unread frame or cancel dialog does not prove a trip ended.
        val next = when {
            transition == OcrLifecycleTransition.CANCELLED -> Phase.CANCELLED
            transition == OcrLifecycleTransition.UNDERWAY -> Phase.TRIP
            transition == OcrLifecycleTransition.ACCEPTED -> Phase.ACCEPTED
            observedIdle || transition == OcrLifecycleTransition.IDLE -> Phase.IDLE
            else -> Phase.UNKNOWN
        }
        when (next) {
            Phase.ACCEPTED, Phase.TRIP -> { screen = true; unreadForMs = 0L; screenReadAt = timestampMs }
            Phase.IDLE, Phase.CANCELLED -> { screen = false; unreadForMs = 0L; screenReadAt = timestampMs }
            else -> Unit
        }
        if (next == phase) {
            // Codex 5: a repeated phase emits nothing, so a recognised online or trip screen read on and on beats the
            // shift every SHIFT_HEARTBEAT_MS. Offline, unread and offer screens never do; no frames, no beats.
            val working = next == Phase.TRIP || next == Phase.ACCEPTED || next == Phase.IDLE && online
            if (!working || lastSignalAt?.let { timestampMs - it in 0 until SHIFT_HEARTBEAT_MS } == true) return null
            lastSignalAt = timestampMs
            return LifecycleSignal.ShiftHeartbeat(hostPackage, timestampMs)
        }
        phase = next
        lastSignalAt = timestampMs
        return when (next) {
            Phase.TRIP -> LifecycleSignal.TripStateEntered(hostPackage, timestampMs, inProgress = true,
                offerIdentityUnresolved = offerIdentityUnresolved, tripScreenBeforeOffer = tripScreenBeforeOffer,
                tripScreenReadAt = tripScreenReadAt)
            Phase.ACCEPTED -> LifecycleSignal.TripStateEntered(hostPackage, timestampMs,
                offerIdentityUnresolved = offerIdentityUnresolved, tripScreenBeforeOffer = tripScreenBeforeOffer,
                tripScreenReadAt = tripScreenReadAt)
            Phase.IDLE -> LifecycleSignal.IdleStateEntered(hostPackage, timestampMs)
            Phase.CANCELLED -> LifecycleSignal.TripCancelled(hostPackage, timestampMs)
            else -> LifecycleSignal.ObservationLost(hostPackage, timestampMs)
        }
    }

    private companion object {
        /**
         * A-04 review: how long a read screen stays the one under the reader while watched without another read, and
         * the longest wait between frames still counted as watching. The silent lane captures every ~0.85 s (p99
         * 0.92 s on the S25, 22,482 frames, 2026-11-10/11); a card's slide-in left 0–2 unread captures before 46 of
         * 66 June card entries that came within 20 s of a marker.
         */
        const val SCREEN_SPAN_MS = 5_000L

        /**
         * Codex 5: how often a recognised online or trip screen read on and on touches the shift. A sixth of the
         * shift's 30-minute inactivity gap: a few writes an hour, and a shift ends at most 5 minutes before its last read.
         */
        const val SHIFT_HEARTBEAT_MS = 5 * 60_000L
    }
}

/**
 * Emit newly readable fields and confirmed OCR revisions of the same TRIP leg (the identity key,
 * as the ledger row). Only a payment-bearing card revises, and the pipeline publishes it from
 * [FareStabilizer]: its fare and pickup leg are the first reveal or a revision two consecutive
 * agreeing frames confirmed, so a single frame never revises the ledger. A payment-less card only
 * fills missing fields; a different trip leg never enriches; missing inputs never erase.
 */
private fun OfferCard.enrichedWith(next: OfferCard): OfferCard {
    val identity = OcrOfferIdentity.from(this)
    val nextIdentity = OcrOfferIdentity.from(next)
    if (sessionId != null && sessionId == next.sessionId && captureSource == "OCR" && next.captureSource == "OCR" &&
        identity != null && nextIdentity != null &&
        identity.tripKm == nextIdentity.tripKm && identity.tripMin == nextIdentity.tripMin &&
        next.paymentBasis == "DRIVER_PAYMENT" && next.fare?.let { it.isFinite() && it > 0.0 } == true) {
        return copy(fare = next.fare, paymentBasis = next.paymentBasis,
            raw = (raw - "fare") + next.raw.filterKeys { it == "fare" },
            pickupDistanceKm = next.pickupDistanceKm, pickupEtaMin = next.pickupEtaMin)
    }
    val pairs = listOf(fare to next.fare, pickupDistanceKm to next.pickupDistanceKm,
        tripDistanceKm to next.tripDistanceKm, pickupEtaMin to next.pickupEtaMin, tripDurationMin to next.tripDurationMin)
    if (platform != next.platform || pairs.any { (old, fresh) -> old != null && fresh != null && old != fresh }) return this
    return copy(fare = fare ?: next.fare, pickupDistanceKm = pickupDistanceKm ?: next.pickupDistanceKm,
        tripDistanceKm = tripDistanceKm ?: next.tripDistanceKm, pickupEtaMin = pickupEtaMin ?: next.pickupEtaMin,
        tripDurationMin = tripDurationMin ?: next.tripDurationMin,
        paymentBasis = if (paymentBasis == "UNCONFIRMED" && next.paymentBasis == "DRIVER_PAYMENT") "DRIVER_PAYMENT" else paymentBasis)
}
