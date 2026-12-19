package mx.kompara.ocr

import mx.kompara.parsers.model.OfferCard
import mx.kompara.parsers.model.HostRect
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.Locale
import java.util.UUID

/** Exact route confidence for money retention, NOT durable offer-instance identity. */
internal data class OcrOfferIdentity(
    val host: String,
    val pickupKm: Double,
    val pickupMin: Double,
    val tripKm: Double,
    val tripMin: Double,
) {
    /** Main's device-validated offer key: the trip leg is OCR-stable; pickup may change live. */
    val tripKey: String get() = "$host|${String.format(Locale.US, "%.1f", tripKm)}|${tripMin.roundToInt()}"

    companion object {
        fun from(card: OfferCard): OcrOfferIdentity? {
            fun readable(value: Double?) = value?.takeIf { it.isFinite() && it >= 0.0 }
            return OcrOfferIdentity(card.platform,
                readable(card.pickupDistanceKm) ?: return null,
                readable(card.pickupEtaMin) ?: return null,
                readable(card.tripDistanceKm) ?: return null,
                readable(card.tripDurationMin) ?: return null)
        }
    }
}

/** The readable parts of a card's trip leg, normalized as [OcrOfferIdentity.tripKey] compares them. */
internal data class TripReading(val min: Int?, val km: String?) {
    /** Any part read by both that differs: each part contradicts on its own. */
    fun disagreesWith(held: TripReading) = min != null && held.min != null && min != held.min ||
        km != null && held.km != null && km != held.km

    companion object {
        fun of(card: OfferCard): TripReading {
            fun readable(value: Double?) = value?.takeIf { it.isFinite() && it >= 0.0 }
            return TripReading(readable(card.tripDurationMin)?.roundToInt(),
                readable(card.tripDistanceKm)?.let { String.format(Locale.US, "%.1f", it) })
        }
    }
}

/**
 * F2 (Android 16 emulator, 2026-12-17): the offer a reader held when it was stopped, still on screen and clean (no
 * replacement, vote or contradiction pending), handed to the next reader's pipeline. Switching the reader off and on
 * with one card up built a new pipeline, whose first frame minted a new session: the card had two rows in Hoy. The next
 * pipeline's first complete frame continues this session only if it reads the same host, the same trip leg and the
 * same shown fare within [RESUME_MS] of the last parse, with nothing observed in between (no card-free frame, no other
 * host). The money of such a frame is the held card's, so whether it is that very card or the same trip offered again,
 * one row is right; the new pipeline's lifecycle still starts knowing nothing, so it books nothing it would not have
 * booked on a new row. A different reading, a later frame or any boundary mints a new session as before (A-09).
 * The continued session keeps what the stopped reader had confirmed ([payment]) and judges its frames by that reader's
 * recent readings ([outliers]): a restart never makes revising the stored row easier than the same pause without one
 * (Codex final review, Part 2 finding 1).
 */
data class SessionHandoff(val host: String, val sessionId: String, val startedAt: Long, val tripKey: String,
    val payment: FareStabilizer.Held, val outliers: List<FrameOutlierGuard.Sample>, val lastParsedAtMs: Long,
    /** The reader's erase count when it was held: an erase since voids it ([OfferFramePipeline]). */
    val erasures: Long = 0L) {
    internal fun continuedBy(card: OfferCard, trip: String?, nowMs: Long) = card.platform == host && trip == tripKey &&
        card.fare == payment.fare && nowMs - lastParsedAtMs in 0..RESUME_MS

    companion object {
        /** Switching the accessibility service off and on by hand took 23 s on the emulator. */
        const val RESUME_MS = 30_000L
    }
}

/**
 * Durable, presence-based session. Numbers and OCR geometry are observations, never IDs.
 * A new offer is a different TRIP leg (main's device-validated key; pickup is corroboration only,
 * it may change live) read identically on two consecutive complete, well-formed frames. The trip
 * vote comes from the frame's own visible legs, so our chip mask can never erase it. Two distinct
 * non-route signals (product, action, presentation, stack), each repeated, still replace an
 * identical-leg card. Every replacement mints a FRESH session, even when an earlier card's trip leg
 * returns (A -> B -> A): its OfferSeen then retires the departing card's row, keeping exactly one
 * PENDING ledger row = the card on screen (an A -> B -> A re-order costs one extra row for A).
 * (A first frame is never re-based in place: its ledger row keeps its legs, and evaluation reads
 * that row, so a re-based ID would show the first frame's verdict.) Missing evidence breaks
 * candidate agreement while preserving the last confirmed semantics; evidence that only our own
 * overlay hid is not missing when the frame reads the same trip leg. A non-route vote is void only
 * when the block it rests on lies under our own mask (the action block for the action and its card
 * class, the heading for the product, the card bands for a stack pop); our mask touching a card's
 * padded envelope voids no visible vote. Presence and payment use monotonic time; UUID start
 * timestamps remain epoch milliseconds.
 *
 * Identity confirmation is separate from payment admission: [Decision.seed] is the pending frame's
 * fare only if the outlier guard accepted it, or if the confirming frame reads the identical fare
 * AND legs (two identical readings of the new trip leg are their own consensus; the old offer's
 * window cannot judge the new offer). The pipeline admits the confirming frame's own fare only if
 * the guard accepted it, so a guard-rejected fare never becomes a session's first reveal.
 *
 * The economic inputs (fare AND legs) that reach the published card and the ledger row come from
 * ONE admitted frame, never an accepted fare with rejected legs: a guard-rejected confirming frame
 * keeps its own geometry and evidence but takes the accepted pending frame's legs
 * ([Decision.admitted]), and the held baseline adopts legs only from guard-accepted frames (held
 * route-incomplete frames republish them with the confirmed fare). Both replacement paths (another
 * trip leg, or two non-route keys on identical legs) take them the same way from the voting frame
 * before the confirming one. That first reveal is one frame; every later revision of the economics
 * needs two consecutive agreeing observations ([FareStabilizer]).
 *
 * The Radar pill is not identity, but the card's own action button is: its card class (Aceptar vs
 * the Radar Me interesa / Coincidir) is also a presentation label, so a sustained action change
 * is two keys and an identical-leg Exclusivo -> Radar card of the same product replaces.
 */
internal class OcrOfferSessionTracker {
    enum class Confidence { CONFIDENT, UNCERTAIN }
    /**
     * [identityUnresolved]: this frame may be another card, so it shows no payment (and its geometry is its own).
     * [acceptanceVetoed]: an acceptance now cannot be linked to the held offer; the lifecycle's decision alone. Every
     * unresolved frame vetoes, and so does every frame after a readable trip component contradicted the held trip until
     * the held identity is re-established ([acceptanceVetoLatched]), while its payment waits for a second frame.
     */
    data class Decision(val card: OfferCard?, val confidence: Confidence, val replaced: Boolean = false,
        val identityUnresolved: Boolean = false, val rejection: OcrPublicationRejectionReason? = null,
        /** The corroborating pending frame's clean payment, stamped with the confirmed identity. */
        val seed: OfferCard? = null,
        /** The guard-accepted pending frame whose economics a guard-rejected confirming frame takes. */
        val admitted: OfferCard? = null,
        /** Diagnostics only: consecutive votes per replacement key. */
        val votes: Map<String, Int> = emptyMap(),
        val acceptanceVetoed: Boolean = identityUnresolved,
        /** F2: this frame continued the stopped reader's session, whose confirmed payment this session keeps. */
        val continued: SessionHandoff? = null)
    /** A frame voting for a replacement (another trip leg, or non-route keys on identical legs),
     *  kept with its trip key and guard verdict until the next frame confirms or breaks it. */
    private data class PendingTrip(val key: String, val card: OfferCard, val guardAccepted: Boolean)
    private val presence = CardPresenceTracker()
    private var baseline: OfferCard? = null
    private var previous: OfferCard? = null
    private var votes = emptyMap<String, Pair<Any, Int>>()
    private var pendingTrip: PendingTrip? = null
    private var pendingVote: PendingTrip? = null
    private var id: String? = null
    private var startedAt = 0L
    private var replacementPending = false
    /**
     * The one record that the held card was contradicted. Latched by a self-contradictory frame (0.2.15 round 2), by a
     * trip leg disagreement two frames read ([tripDisagreement]), or by a route-incomplete frame that reads a whole
     * other trip leg, or with no trip leg a fare other than the one shown (A1 (a); Codex reader 2, blocker 2: an
     * incomplete next card's following frame, its fare unread too, brought the declined card's payment and link
     * back). Until a frame re-establishes the held
     * identity — its own readable trip leg equals the held one and, on a modern card, its own arithmetic
     * validates it (CONSISTENT or REPAIRED, certain selection) — or a replacement is confirmed or the
     * session ends, every frame of this session is of unresolved identity: no payment, no acceptance. An
     * UNVERIFIABLE frame never clears it: an unread next card would otherwise borrow the held payment.
     */
    private var contradictionLatched = false
    /**
     * Review A-01 (round 2): the readable parts of a route-incomplete frame's trip leg that disagreed with the held
     * trip. The two-frame rule applies only when one trip part is read: the same disagreement on the next frame
     * latches [contradictionLatched], so one frame that misreads a single part does not (a correct chip must not
     * flicker). A frame that reads both trip parts differently, or with no trip leg another fare than the one
     * shown, latches on its own (Codex reader 2, blocker 2).
     */
    private var tripDisagreement: TripReading? = null
    /**
     * Codex 3, finding 3: the first readable trip component that contradicts the held trip vetoes the held offer's
     * acceptance at once, while [contradictionLatched] (the payment) waits for a second frame so a correct chip does not
     * flicker: a declined card's first damaged capture never books the held offer, whatever the next capture shows.
     * Cleared with [contradictionLatched]: when a frame re-establishes the held identity, a replacement is confirmed or
     * the session ends. The cost: a one-frame misread of a trip part on the held card itself, with no clean frame after
     * it before the driver accepts, links no offer.
     */
    private var acceptanceVetoLatched = false
    /** F2: the stopped reader's offer, which this tracker's first complete frame may continue; dropped at any boundary. */
    var resume: SessionHandoff? = null
    /** F2: the last frame showed no card (or the card was seen gone): the held offer is not clean to hand over. */
    private var cardMissed = false

    fun isPresent() = presence.isPresent()

    /**
     * F2: the held offer for the next reader, with what its stabilizer confirmed and its outlier guard's readings, if
     * nothing about its identity is in doubt.
     */
    fun held(payment: FareStabilizer.Held?, outliers: List<FrameOutlierGuard.Sample>): SessionHandoff? {
        val card = baseline ?: return null
        val session = id ?: return null
        val trip = OcrOfferIdentity.from(card)?.tripKey ?: return null
        if (payment?.sessionId != session || !presence.isPresent() || cardMissed || replacementPending || pendingTrip != null ||
            pendingVote != null || contradictionLatched || acceptanceVetoLatched || tripDisagreement != null) return null
        return SessionHandoff(card.platform, session, startedAt, trip, payment, outliers, presence.lastParsedAtMs)
    }

    /** F2: the stopped reader's offer that [card], as this tracker's first session, continues ([update]'s rules). */
    fun continuing(card: OfferCard, nowMs: Long): SessionHandoff? {
        if (baseline != null) return null
        return resume?.takeIf { firstFrameRejection(card) == null && it.continuedBy(card, tripOf(card), nowMs) }
    }

    private fun extractionCertain(card: OfferCard) = card.instanceEvidence?.routeWellFormed != false &&
        card.instanceEvidence?.selectionCertain != false

    /** From this frame's own visible, well-formed legs, before any mask clause. */
    private fun tripOf(card: OfferCard) = OcrOfferIdentity.from(card)?.takeIf { extractionCertain(card) }?.tripKey

    /** An unread/partial first frame cannot mint a ledger ID or spend first-payment allowance. */
    private fun firstFrameRejection(card: OfferCard): OcrPublicationRejectionReason? {
        // A missing heading is not masked evidence: real DiDi cards print none.
        val mask = card.hostGeometry?.ocrEvidence?.overlayMask
        val maskedEvidence = mask != null && (card.hostGeometry?.offerCard?.overlaps(mask) == true ||
            card.instanceEvidence?.cardBands.orEmpty().any(mask::overlaps))
        return when {
            OcrOfferIdentity.from(card) == null -> OcrPublicationRejectionReason.PARSED_ROUTE_INCOMPLETE
            maskedEvidence -> OcrPublicationRejectionReason.PARSED_CARD_MASKED
            !extractionCertain(card) -> OcrPublicationRejectionReason.PARSED_EXTRACTION_UNCERTAIN
            else -> null
        }
    }
    fun obscuredBy(mask: HostRect?): Boolean {
        if (mask == null) return false
        val known = baseline ?: return false
        return listOfNotNull(known.instanceEvidence?.headingBounds, known.instanceEvidence?.actionBounds,
            known.hostGeometry?.offerCard).plus(known.instanceEvidence?.cardBands.orEmpty()).any(mask::overlaps)
    }

    /**
     * A frame with no parsed card. A signature (garble, mask) holds; three signature-free frames
     * spanning 1.8 s, the 15 s no-parse ceiling or positive absence retire the session.
     */
    fun miss(cardLike: Boolean, nowMs: Long, observedGone: Boolean = false): Boolean {
        // The card was seen gone: a later one is not the held one, and the held one is not handed over.
        if (!cardLike || observedGone) { resume = null; cardMissed = true }
        votes = emptyMap()
        pendingTrip = null
        pendingVote = null
        tripDisagreement = null
        if (!presence.isPresent()) return false
        val gone = observedGone || presence.onMiss(cardLike, nowMs)
        if (gone) reset()
        return gone
    }

    fun suspendObservation() { votes = emptyMap(); pendingTrip = null; pendingVote = null; tripDisagreement = null }

    /** A parsed frame without a complete route is card-like, not a parse: the 15 s ceiling still runs. */
    fun parseCeilingExpired(nowMs: Long): Boolean {
        if (!presence.isPresent() || !presence.onMiss(cardLike = true, nowMs = nowMs)) return false
        reset()
        return true
    }

    fun stackChanged(card: OfferCard): Boolean = (previous?.instanceEvidence?.visibleCards ?: 1) >
        (card.instanceEvidence?.visibleCards ?: 1)

    /**
     * [guardAccepted] false: an outlier frame may vote toward consensus; its fare seeds nothing alone. [shownFare]: the
     * held card's payment as shown, which a route-incomplete frame's own fare may contradict.
     */
    fun update(card: OfferCard, atMs: Long, nowMs: Long = atMs, guardAccepted: Boolean = true,
        shownFare: Double? = null): Decision {
        cardMissed = false
        val old = baseline
        val route = OcrOfferIdentity.from(card)
        val extractionCertain = extractionCertain(card)
        val trip = tripOf(card)
        if (old == null) {
            val rejection = firstFrameRejection(card)
            if (rejection != null) return Decision(null, Confidence.UNCERTAIN, rejection = rejection)
            val continued = continuing(card, nowMs)
            start(card, atMs, nowMs, continued)
            resume = null
            return Decision(stamped(card), Confidence.CONFIDENT, continued = continued)
        }
        // Platform transitions are OS/capture boundaries, handled before parsing in the pipeline.
        if (old.platform != card.platform) {
            reset()
            return update(card, atMs, nowMs, guardAccepted)
        }
        // A-09: past the parse ceiling since its last complete parse the held card is gone, however long
        // nobody looked (another app, a capture gap, a frozen process): this frame is a first frame, never a
        // return. Frames that do come in meet the ceiling through miss() and the pipeline's ceiling check.
        if (route != null && presence.expired(nowMs)) {
            reset()
            return update(card, atMs, nowMs, guardAccepted)
        }
        if (route != null) presence.onParsed(nowMs)
        val oldTrip = OcrOfferIdentity.from(old)?.tripKey
        if (trip != null && oldTrip != null && trip != oldTrip) {
            votes = emptyMap()
            pendingVote = null
            previous = card
            val prior = pendingTrip?.takeIf { it.key == trip }
            if (prior != null) return confirmReplacement(prior, card, guardAccepted, atMs, nowMs)
            pendingTrip = PendingTrip(trip, card, guardAccepted)
            replacementPending = true
            // Another card is on screen: show its own legs, never the held offer's payment.
            return Decision(stamped(card.withoutPayment()), Confidence.UNCERTAIN, identityUnresolved = true,
                votes = mapOf("trip" to 1))
        }
        pendingTrip = null
        // A route-incomplete frame (a withheld distance, an unread pickup) still reads parts of its trip leg.
        val reading = TripReading.of(card).takeIf { trip == null && extractionCertain && it.disagreesWith(TripReading.of(old)) }
        if (reading != null) acceptanceVetoLatched = true
        if (reading != null && reading == tripDisagreement) contradictionLatched = true
        tripDisagreement = reading
        val readKm = card.tripDistanceKm
        val readMin = card.tripDurationMin
        if (route == null && readKm != null && readMin != null) {
            if (OcrOfferIdentity(card.platform, 0.0, 0.0, readKm, readMin).tripKey != oldTrip) contradictionLatched = true
        } else if (route == null && card.fare != null && shownFare != null && card.fare != shownFare) {
            contradictionLatched = true
        }
        val changes = linkedMapOf<String, Any>()
        fun changed(key: String, a: String?, b: String?) {
            if (a != null && b != null && a != b) changes[key] = b
        }
        val a = old.instanceEvidence
        val b = card.instanceEvidence
        changed("action", a?.action, b?.action)
        changed("product", a?.product, b?.product)
        val priorLabels = labels(old)
        val newLabels = labels(card)
        // Surge/multi-stop are additive properties; their absence never contradicts a label.
        if (priorLabels.isNotEmpty() && newLabels.isNotEmpty() && priorLabels.intersect(newLabels).isEmpty()) {
            changes["presentation"] = newLabels
        }
        val oldBands = a?.cardBands.orEmpty()
        val selected = b?.cardBands?.firstOrNull()
        val secondary = oldBands.drop(1).indexOfFirst { sameBand(it, selected) }
        val mask = card.hostGeometry?.ocrEvidence?.overlayMask
        // Only evidence our chip can actually hide counts as masked; a card that never had a
        // heading (DiDi) is not masked by its absence.
        val maskedCriticalEvidence = mask != null && (obscuredBy(mask) ||
            card.hostGeometry?.offerCard?.overlaps(mask) == true ||
            b?.cardBands.orEmpty().any(mask::overlaps))
        // The frame reads the held trip leg itself: what OUR overlay hides (masked evidence, and
        // tokens whose baseline bounds lie under our mask) is not uncertainty. Labels carry no
        // bounds and the baseline merges them, so label loss counts as ours when our mask covers
        // the baseline card evidence.
        val ownMask = mask?.takeIf { trip != null && trip == oldTrip }
        fun hiddenByUs(bounds: HostRect?) = ownMask != null && bounds?.overlaps(ownMask) == true
        // A vote is void only when the block it rests on lies under our own mask (round 4, A1):
        // the action and its card class rest on the action block, the product on the heading, a
        // stack pop on the card bands (a button our chip hides lowers the count). Our mask touching
        // a card's padded envelope is never grounds to void a vote whose evidence is visible.
        fun underMask(bounds: HostRect?) = mask != null && bounds?.overlaps(mask) == true
        if (underMask(b?.actionBounds)) { changes -= "action"; changes -= "presentation" }
        if (underMask(b?.headingBounds)) changes -= "product"
        val stackMasked = (oldBands + listOfNotNull(a?.actionBounds) + b?.cardBands.orEmpty()).any(::underMask)
        if (!stackMasked && (a?.visibleCards ?: 1) > (b?.visibleCards ?: 1) && secondary >= 0) {
            changes["stack-count"] = b!!.visibleCards!!
            changes["known-secondary"] = secondary
        }
        if (!extractionCertain) changes.clear()
        if (changes.isNotEmpty()) replacementPending = true
        votes = changes.mapValues { (key, value) ->
            val prior = votes[key]
            value to if (prior?.first == value) prior.second + 1 else 1
        }
        val priorVote = pendingVote?.takeIf { it.key == trip }
        pendingVote = trip?.takeIf { changes.isNotEmpty() }?.let { PendingTrip(it, card, guardAccepted) }
        if (votes.values.count { it.second >= 2 } >= 2) {
            // Corroborated identical-leg replacement can reveal a missing fare, but needs a route.
            if (route == null) {
                retire()
                return Decision(null, Confidence.UNCERTAIN, true,
                    rejection = OcrPublicationRejectionReason.PARSED_ROUTE_INCOMPLETE)
            }
            // Like a trip-leg replacement (B6): economics from the accepted voting frame before.
            return confirmReplacement(priorVote, card, guardAccepted, atMs, nowMs)
        }
        val movement = moved(previous?.instanceEvidence?.headingBounds, b?.headingBounds) ||
            moved(previous?.instanceEvidence?.actionBounds, b?.actionBounds)
        val missingTokens = a?.action != null && b?.action == null && !hiddenByUs(a.actionBounds) ||
            a?.product != null && b?.product == null && !hiddenByUs(a.headingBounds)
        val missingLabels = (priorLabels.isNotEmpty() && newLabels.isEmpty() || (a?.labels.orEmpty() - b?.labels.orEmpty()).isNotEmpty()) &&
            !(ownMask != null && obscuredBy(ownMask))
        previous = card // Follow animation continuously; never compare displacement to a frozen origin.
        val uncertainButMovement = route == null || changes.isNotEmpty() || missingTokens ||
            maskedCriticalEvidence && ownMask == null || !extractionCertain
        val uncertainButLabels = uncertainButMovement || movement
        val uncertain = uncertainButLabels || missingLabels
        // Codex 4, finding A: a swipe to another card and back. The other card's trip part vetoed the held offer's
        // acceptance on its own (no contradiction, no replacement vote). A frame that reads the held fare shown, both
        // legs and tokens, with its blocks where the held card's are, re-establishes the held link when its only doubt
        // is its movement against the other card's frame. It stays uncertain for revisions.
        if (acceptanceVetoLatched && !contradictionLatched && !replacementPending && movement &&
            !uncertainButMovement && !missingLabels && trip == oldTrip && card.fare != null && card.fare == shownFare &&
            sameEconomics(old, card) && a?.action == b?.action && a?.product == b?.product &&
            !moved(a?.headingBounds, b?.headingBounds) && !moved(a?.actionBounds, b?.actionBounds) &&
            card.validation?.let { it.identityValidated && it.selectionCertain } != false) {
            acceptanceVetoLatched = false
        }
        // Codex 3, finding 4: a frame that reads the held trip leg and the payment shown, and whose own arithmetic proves
        // it, re-establishes the held identity when its only doubt is an optional label it lost (an "Exclusivo" OCR
        // dropped from the heading) and it shows no label the held card never had. It stays uncertain for revisions.
        if (!uncertainButLabels && missingLabels && trip == oldTrip && card.fare != null && card.fare == shownFare &&
            (b?.labels.orEmpty() - a?.labels.orEmpty()).isEmpty() &&
            card.validation?.let { it.identityValidated && it.selectionCertain } == true) {
            contradictionLatched = false
            acceptanceVetoLatched = false
            replacementPending = false
        }
        if (uncertain) {
            // Same trip leg: publish this frame's legs. Unreadable/malformed legs keep the held ones.
            val shown = if (trip != null) card else old.copy(hostGeometry = card.hostGeometry,
                contentBounds = card.contentBounds, fareBounds = card.fareBounds)
            val unresolved = replacementPending || contradictionLatched
            return Decision(stamped(shown.withoutPayment()), Confidence.UNCERTAIN, identityUnresolved = unresolved,
                votes = votes.mapValues { it.value.second }, acceptanceVetoed = unresolved || acceptanceVetoLatched)
        }
        if (contradictionLatched && card.validation?.let { it.identityValidated && it.selectionCertain } == false) {
            // The held trip leg read again, but not proven by the card's own arithmetic: still unresolved.
            return Decision(stamped(card.withoutPayment()), Confidence.UNCERTAIN, identityUnresolved = true,
                votes = votes.mapValues { it.value.second })
        }
        contradictionLatched = false
        acceptanceVetoLatched = false
        replacementPending = false
        // A guard-rejected frame of the same offer is held: it refreshes evidence, never the legs.
        baseline = (if (guardAccepted) card else card.withLegsOf(old))
            .copy(instanceEvidence = b?.copy(labels = a?.labels.orEmpty() + b.labels))
        return Decision(stamped(card), Confidence.CONFIDENT)
    }

    /**
     * A frame whose own card arithmetic contradicts itself (0.2.15): it casts no vote of any kind,
     * breaks pending replacement agreement, refreshes no presence, holds the session's card — never
     * its payment — with this frame's geometry, and latches identity uncertainty ([contradictionLatched]):
     * it may be the next card's first frame. Without a session there is nothing to hold.
     */
    fun contradicted(card: OfferCard): Decision {
        votes = emptyMap()
        pendingTrip = null
        pendingVote = null
        tripDisagreement = null
        val old = baseline ?: return Decision(null, Confidence.UNCERTAIN,
            rejection = OcrPublicationRejectionReason.PARSED_CONTRADICTORY)
        previous = card
        contradictionLatched = true
        return Decision(stamped(old.copy(hostGeometry = card.hostGeometry, contentBounds = card.contentBounds,
            fareBounds = card.fareBounds).withoutPayment()), Confidence.UNCERTAIN, identityUnresolved = true)
    }

    /** Convenience for pure replay callers; production consumes the confidence explicitly. */
    fun parsed(card: OfferCard, atMs: Long, nowMs: Long = atMs): OfferCard =
        update(card, atMs, nowMs).card ?: card.copy(fare = null, paymentBasis = "UNCONFIRMED")

    /** "trip_radar" is not identity: it comes only from the floating Radar pill, host chrome that
     *  also shows on the idle screen and that our own dock may cover (HostGeometryDeriver agrees).
     *  The card's own action button is card-intrinsic: its class (Aceptar vs Radar) is a label. */
    private fun labels(card: OfferCard): Set<String> =
        (card.instanceEvidence?.labels.orEmpty() + listOfNotNull(card.variant))
            .intersect(setOf("exclusive", "reservation")) + setOfNotNull(card.instanceEvidence?.action?.let {
                if (it in RADAR_ACTIONS) "radar_card" else "accept_card" })

    private fun sameEconomics(a: OfferCard, b: OfferCard) = a.fare == b.fare &&
        a.pickupDistanceKm == b.pickupDistanceKm && a.pickupEtaMin == b.pickupEtaMin &&
        a.tripDistanceKm == b.tripDistanceKm && a.tripDurationMin == b.tripDurationMin

    private fun OfferCard.withLegsOf(other: OfferCard) = copy(pickupDistanceKm = other.pickupDistanceKm,
        pickupEtaMin = other.pickupEtaMin, tripDistanceKm = other.tripDistanceKm, tripDurationMin = other.tripDurationMin)

    private fun moved(a: HostRect?, b: HostRect?) = a != null && b != null &&
        (abs(a.top - b.top) > 24 || abs(a.left - b.left) > 24)

    private fun sameBand(a: HostRect, b: HostRect?) = b != null &&
        abs(a.top - b.top) <= 24 && abs(a.bottom - b.bottom) <= 24 && abs(a.left - b.left) <= 24

    private fun OfferCard.withoutPayment() = copy(fare = null, raw = raw - "fare", paymentBasis = "UNCONFIRMED")

    private fun stamped(card: OfferCard) = card.copy(sessionId = id, sessionStartedAt = startedAt)
    private fun start(card: OfferCard, atMs: Long, nowMs: Long, continued: SessionHandoff? = null) {
        id = continued?.sessionId ?: UUID.randomUUID().toString()
        startedAt = continued?.startedAt ?: atMs
        baseline = card
        previous = card
        presence.onParsed(nowMs)
    }

    /** Identity is confirmed by [prior] and [card]; payment admission is separate (class KDoc). */
    private fun confirmReplacement(prior: PendingTrip?, card: OfferCard, guardAccepted: Boolean, atMs: Long,
        nowMs: Long): Decision {
        val seed = prior?.card?.takeIf { it.fare != null && (prior.guardAccepted || sameEconomics(it, card)) }
        val admitted = prior?.card?.takeIf { !guardAccepted && prior.guardAccepted }
        return replace(admitted?.let { card.withLegsOf(it) } ?: card, atMs, nowMs, seed, admitted)
    }

    /** Always a fresh session: resuming a retired ID could not reopen its ledger row (A2). */
    private fun replace(card: OfferCard, atMs: Long, nowMs: Long, seed: OfferCard?, admitted: OfferCard? = null): Decision {
        retire()
        start(card, atMs, nowMs)
        return Decision(stamped(card), Confidence.CONFIDENT, true, seed = seed?.let(::stamped),
            admitted = admitted?.let(::stamped))
    }

    /** End the current instance by replacement; presence continues. */
    private fun retire() {
        baseline = null
        previous = null
        votes = emptyMap()
        pendingTrip = null
        pendingVote = null
        id = null
        startedAt = 0L
        replacementPending = false
        contradictionLatched = false
        acceptanceVetoLatched = false
        tripDisagreement = null
    }

    /** Disappearance or a host boundary: nothing survives. */
    fun reset() {
        retire()
        presence.reset()
    }

    private companion object {
        /** The Radar card class's action labels (OfferActionLabel); Aceptar is the other class. */
        val RADAR_ACTIONS = setOf("ME INTERESA", "COINCIDIR")
    }
}
