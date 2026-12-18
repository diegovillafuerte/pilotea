package mx.kompara.ocr

import android.os.SystemClock
import mx.kompara.capture.OfferEvent
import mx.kompara.capture.OfferEventBus
import mx.kompara.capture.lifecycle.OcrLifecycleBus
import mx.kompara.capture.telemetry.OcrReadOutcomeBus
import mx.kompara.data.service.DebugRecordings
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.data.service.ScreenRect
import mx.kompara.parsers.model.ConsistencyGrade
import mx.kompara.parsers.model.HostGeometrySource
import mx.kompara.parsers.model.HostRect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The shared, capture-source-agnostic frame processor for the OCR reader. Given the recognized text
 * blocks of ONE screen frame, it parses the offer card, stabilizes/guards it, publishes the verdict
 * to [OfferEventBus], and drives the B-039 trip ledger via [OcrLifecycleBus] — exactly the logic
 * that used to live inline in [OcrCaptureService].
 *
 * It is deliberately independent of WHERE the frame came from, so the two capture lanes share one
 * code path and can never drift:
 *  - [OcrCaptureService]      — MediaProjection + VirtualDisplay (API <30, and the fallback).
 *  - [SilentScreenshotLane]   — AccessibilityService.takeScreenshot (API 30+, the primary lane, no
 *                               projection consent, no cast indicator — the clean Play a11y lane).
 *
 * PRIVACY (Play data-safety posture): this class receives only in-memory OCR text; it never persists
 * screen content in release builds. The one file write (debug OCR fixtures) is gated on a non-null
 * [fixtureDir], which the lanes supply only in debug builds.
 *
 * Not thread-safe: callers must invoke [process]/[onCaptureEnd] from a single serialized context
 * (both lanes already do — the MediaProjection lane via its generation-tagged mutex, the screenshot
 * lane via its sequential capture loop).
 */
class OfferFramePipeline(
    private val readiness: mx.kompara.data.service.ReaderReadinessRepository? = null,
    /** TEMP DIAG fixture recording; release builds never write screen content. */
    private val recordFixtures: Boolean = BuildConfig.DEBUG,
    /** F2: the offer the stopped reader held ([heldOffer]); only this pipeline's first host session may continue it. */
    private var resume: SessionHandoff? = null,
) {

    private val didiParser = DidiOcrParser()
    private val uberParser = UberOcrParser()
    /** Visibility belongs to capture; identity, payment and lifecycle belong to each host. */
    private class HostSession {
        val fare = FareStabilizer()
        // The silent lane captures every ~0.85 s; a 1.5 s window held one prior and never judged.
        val outliers = FrameOutlierGuard(windowMs = OUTLIER_WINDOW_MS)
        val offers = OcrOfferSessionTracker()
        val lifecycle = OcrLifecycleClassifier()
        var lastCardObservedAtMs = Long.MIN_VALUE
        var lastCardBounds: HostRect? = null
        /** The held card's legs: our own chip over them could erase the signature. */
        var lastLegs: List<HostRect> = emptyList()
        var lastCardDisplay: HostRect? = null
        var semanticCardWindowId: Int? = null
        /** The offer session of the last card this host published. */
        var shownSession: String? = null
        /**
         * Codex final review, finding 2: the session whose chip the end of capture took down ([onCaptureEnd]), with nothing
         * published since. The overlay no longer holds its last good (an accessibility rebind removes the window itself),
         * so its next frame publishes, guard or not, as a continued one does.
         */
        var hiddenSession: String? = null
    }
    private val hosts = mutableMapOf<String, HostSession>()
    private var currentHost: String? = null
    /** WP-AD: the current host's grey unread notice; every host change passes through [onCaptureEnd]. */
    private val notice = UnreadCardNotice()
    /**
     * A-12/B-12: each offer's read outcome for parse-health telemetry, once per offer, counters only, under the erase count
     * its offers belong to ([erasures]).
     */
    private val readTally = OcrReadTally(emit = { OcrReadOutcomeBus.tryEmit(it.copy(erasures = erasures)) })
    private val active get() = hosts.getValue(requireNotNull(currentHost))
    private val fareStabilizer get() = active.fare
    private val frameOutlierGuard get() = active.outliers
    private val sessions get() = active.offers
    private val lifecycleClassifier get() = active.lifecycle
    private var lastOfferKey: String? = null
    private var lastOfferPackage: String? = null
    /**
     * F2 (Codex final review, Part 2 finding 2): the offer held when capture last ended, for a reader that stops before
     * capture resumes. Switching the reader off in Android Settings ends capture first (Settings comes forward), which
     * left the hand-over empty. Dropped by the next ride app frame read, whatever it shows: the live session then decides.
     */
    private var suspended: SessionHandoff? = null
    /**
     * Codex final review, leftover A: the reader's erase count ([mx.kompara.data.service.ReaderReadinessRepository.erasures])
     * this pipeline's sessions and hand-overs belong to; a pipeline built to continue a hand-over, the one it was held under.
     */
    private var erasures = resume?.erasures ?: readiness?.erasures() ?: 0L
    private val diagnostics = OcrDiagnostics()
    private var lastCapturedAtMs: Long? = null
    /** TEMP DIAG: last recorded signature-free, session-free lookalike frame (monotonic). */
    private var lastLookalikeRecordAtMs: Long? = null

    /** TEMP DIAG: lane-side cost of one frame. Durations and counts only. */
    data class FrameTiming(val screenshotMs: Long, val ocrMs: Long, val rateLimitRetries: Int)

    /** Start before requesting a frame, so even a burst with no successful screenshots is reported. */
    fun onCaptureStart() { diagnostics.beginBurst() }

    /** Fixed reason codes and counts only; callers must never pass exception messages or OCR text. */
    fun captureBlocked(reason: String, consecutive: Int? = null) {
        diagnostics.blocked(reason, consecutive?.let { "consecutive=$it" } ?: "")
    }

    /**
     * Process one recognized frame. [chipRect] is the overlay chip's on-screen rect at capture time
     * (masked out so our own verdict text isn't re-parsed as the offer fare). [fixtureDir] is the base
     * dir for debug OCR fixtures, or null in release (no screen content is ever written then).
     */
    fun process(rawBlocks: List<OcrBlock>, chipRect: ScreenRect?, fixtureDir: File?,
        capturedAtMs: Long = System.currentTimeMillis(),
        hostObservation: mx.kompara.parsers.model.HostLayoutObservation? = null,
        token: Long = readiness?.captureToken() ?: 0L,
        displayBounds: mx.kompara.parsers.model.HostRect? = null,
        density: Float = 1f,
        accessibility: mx.kompara.capture.HostWindowEvidence? = null,
        appearance: HostAppearanceSamples? = null,
        foregroundPackage: String? = ScreenReaderState.freshForegroundHost(
            SystemClock.elapsedRealtime(), HOST_FOREGROUND_FRESHNESS_MS),
        windowOwnership: mx.kompara.capture.HostWindowOwnership? = null,
        timing: FrameTiming? = null) {
        diagnostics.frame(rawBlocks.size, chipRect != null)
        val gapMs = lastCapturedAtMs?.let { capturedAtMs - it }
        lastCapturedAtMs = capturedAtMs
        if (readiness?.canRead(token = token) == false) {
            diagnostics.blocked("pipeline readiness/canRead false or stale capture token")
            // The frame's host is not resolved yet; a notice can only be the current host's (every host change ends it).
            endNotice("READINESS", hideFor = currentHost, atMs = capturedAtMs)
            return
        }
        // Codex final review, leftover A: "Borrar datos del teléfono" ends every offer read before it, live or held for a
        // restart or a suspension. A card still up is a new offer, never the erased row written back with its old id,
        // first-seen time or values.
        readiness?.erasures()?.takeIf { it != erasures }?.let {
            if (currentHost != null) onCaptureEnd(capturedAtMs)
            hosts.clear()
            // Codex final review, finding 1b: an offer or notice still open in the tally was read before the erase; its
            // end is never counted under the new count.
            readTally.forget()
            suspended = null
            resume = null
            erasures = it
        }
        // Monotonic clock for presence/outlier math (a wall-clock jump must not hide a live card or pin
        // a stale one); wall clock only for event timestamps and fixture filenames.
        val now = SystemClock.elapsedRealtime()
        readTally.expire(now)
        // OS foreground identity is the only parser selector. A capture from another app cannot
        // turn masked Uber text into a DiDi offer. The lanes snapshot and recheck this host.
        val hostPackage = foregroundPackage?.takeIf {
            it == UberOcrParser.UBER_PACKAGE || it == DidiOcrParser.DIDI_PACKAGE
        } ?: run {
            onCaptureUncertain(capturedAtMs)
            return
        }
        if (currentHost != null && currentHost != hostPackage) onCaptureEnd(capturedAtMs)
        currentHost = hostPackage
        suspended = null
        hosts.getOrPut(hostPackage) { HostSession().also { it.offers.resume = resume?.takeIf { held -> held.host == hostPackage } } }
        resume = null
        val sessionAtStart = sessions.isPresent()
        // Every consumer, including absence/trip classification and debug fixtures, sees only
        // pixels owned by the selected OS window. Unknown ownership is loss of observation.
        val ownedBlocks = ownedOcrBlocks(rawBlocks, windowOwnership, hostPackage, capturedAtMs,
            displayBounds) ?: run {
            onCaptureUncertain(capturedAtMs)
            return
        }
        val blocks = ChipMask.maskOwnChip(ownedBlocks, chipRect)
        val joined = blocks.joinToString(" | ") { it.text }
        val ownUi = KomparaUiGuard.isOwnUi(joined)
        val ownedAccessibility = accessibility?.ownedBy(requireNotNull(windowOwnership))
        // IDLE_HOST is also synthesized for the stopped-reader tab when nodes expose no card.
        // Only an independently observed full layout can override the screenshot itself.
        val offerObservation = hostObservation?.takeUnless {
            it.geometry.isIdleHost && it.geometry.source != HostGeometrySource.HOST_LAYOUT
        }
        val observedAbsent = offerObservation?.geometry?.let {
            it.capturedAtMs == capturedAtMs && it.isIdleHost && it.packageName == hostPackage &&
                (displayBounds == null || it.displayBounds == displayBounds)
        } == true
        // Our own chip window is excluded from ownership, so a decline pill crossing its edge is not in
        // ownedBlocks: its words are read from the blocks beneath our own overlay, as decline rects only.
        val parsed = if (ownUi || observedAbsent) null else selectOfferCard(uberParser, didiParser,
            blocks, capturedAtMs, offerObservation, displayBounds = displayBounds, density = density,
            accessibility = ownedAccessibility, appearance = appearance, chipRect = chipRect,
            foregroundPackage = hostPackage,
            unmaskedBlocks = beneathOwnOverlay(rawBlocks, requireNotNull(windowOwnership), chipRect))?.let {
                it.copy(hostGeometry = it.hostGeometry?.withinOwnership(requireNotNull(windowOwnership)))
            }
        parsed?.let {
            if (it.hostGeometry == null) diagnostics.blocked("geometry missing",
                "display=$displayBounds capturedAtMs=$capturedAtMs ageMs=${System.currentTimeMillis() - capturedAtMs}")
        }
        val signature = !ownUi && !observedAbsent && when (hostPackage) {
            UberOcrParser.UBER_PACKAGE -> uberParser.hasCardSignature(blocks, hostConfirmed = true)
            else -> didiParser.hasCardSignature(blocks)
        }
        // 0.2.15, the card's own arithmetic: a contradictory frame never enters the outlier window,
        // casts no vote and publishes the held card without payment. An identity-validated frame of a
        // certain selection is economically admissible whatever an older offer's window says; that
        // never overrides session identity, selection ambiguity or contradiction.
        val validation = parsed?.validation
        val contradictory = validation?.grade == ConsistencyGrade.CONTRADICTORY
        val identityAdmitted = validation?.identityValidated == true && validation.selectionCertain
        // F2: a frame that continues the stopped reader's offer is judged by that offer's recent readings too, as it would
        // be after the same pause without a restart (Codex final review, Part 2 finding 1).
        parsed?.takeUnless { contradictory }?.let { sessions.continuing(it, now) }?.let { frameOutlierGuard.restore(it.outliers) }
        // The outlier guard judges this frame against the CURRENT instance's window before the
        // frame can vote for a new one (its KDoc; main's order). A rejected frame may only vote.
        val guardVerdict = parsed?.takeUnless { contradictory }?.let { frameOutlierGuard.accept(it, now) }
        val guardBypassed = identityAdmitted && guardVerdict == false
        val guardOk = parsed == null || !contradictory && (guardVerdict != false || identityAdmitted)
        val decision = parsed?.takeIf { readiness?.canRead(it.platform, token) != false }?.let {
            if (contradictory) sessions.contradicted(it)
            else sessions.update(it, capturedAtMs, now, guardAccepted = guardOk, shownFare = fareStabilizer.confirmedFare())
        }
        // F2: the continued session keeps the stopped reader's confirmed fare and pickup; its first frame is no reveal.
        decision?.continued?.let { fareStabilizer.resume(it.payment) }
        val newInstance = decision?.replaced == true
        if (newInstance) {
            fareStabilizer.reset()
            frameOutlierGuard.reset()
            // The new instance is judged against its own admitted numbers: a confirming frame the
            // guard rejected keeps them out (its pending frame's accepted economics stand instead).
            frameOutlierGuard.accept(decision.admitted ?: parsed, now)
            active.lastCardBounds = null
            active.semanticCardWindowId = null
            // The admitted seed (the pending frame's guard-accepted fare, or the fare this frame
            // agrees with) paints the new instance at once. A fare-less admitted pending frame
            // still seeds its legs: its pickup is the first reveal, so a later fare reveals on its
            // first admitted reading while the pickup is revised only by two agreeing frames (A1
            // round 5; a single guard-blind frame never re-reveals it).
            (decision.seed ?: decision.admitted)?.let { fareStabilizer.onParsed(it, now, confident = true) }
        }
        val nodeBlocks = ownedAccessibility?.textBounds.orEmpty().map {
            OcrBlock(it.text, OcrBounds(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom))
        }
        val nodeCard = when (hostPackage) {
            UberOcrParser.UBER_PACKAGE -> uberParser.parse(nodeBlocks, hostConfirmed = true)
            else -> didiParser.parse(nodeBlocks)
        }
        if (signature) {
            active.lastCardObservedAtMs = maxOf(active.lastCardObservedAtMs, capturedAtMs)
            parsed?.hostGeometry?.let {
                active.lastCardBounds = it.offerCard
                active.lastCardDisplay = it.displayBounds
                it.ocrEvidence?.routeAnchors?.takeIf { legs -> legs.isNotEmpty() }?.let { legs -> active.lastLegs = legs }
            }
            // A fresh poll alone proves nothing: Uber's semanticless card coexists with idle
            // chrome. Remember semantics only when the node offer matches this pixel offer.
            val pixelIdentity = parsed?.let { OcrOfferIdentity.from(it) }
            val matchingNodeOffer = parsed != null && pixelIdentity != null && nodeCard != null &&
                pixelIdentity == OcrOfferIdentity.from(nodeCard) && parsed.fare == nodeCard.fare &&
                parsed.contentBounds?.let { content ->
                    ownedAccessibility?.observedCardBounds?.contains(
                        HostRect(content.left, content.top, content.right, content.bottom)) != false
                } == true
            active.semanticCardWindowId = ownedAccessibility?.windowId?.takeIf { matchingNodeOffer }
        }
        val markers = OcrTripMarkers.DEFAULT
        fun cardRegionText(evidence: List<OcrBlock>) = evidence.filter { block ->
            active.lastCardDisplay == displayBounds && active.lastCardBounds?.contains(
                HostRect(block.bounds.left, block.bounds.top, block.bounds.right, block.bounds.bottom)) == true
        }.joinToString(" | ") { it.text }
        // A live signature vetoes ALL transition evidence from this frame. Outside the former
        // card, only device-confirmed B-084 transitions count (including the accepted header).
        // Pass the scoped decision downstream, never whole-window text that can reintroduce guesses.
        val pixelTransition = if (signature || ownUi) OcrLifecycleTransition.UNKNOWN else {
            markers.scopedTransition(joined, cardRegionText(blocks), allowWindowIdle = !sessions.isPresent())
        }
        val lifecycleNodes = ownedAccessibility?.takeIf {
            active.semanticCardWindowId != null && it.windowId == active.semanticCardWindowId &&
                it.capturedAtMs > active.lastCardObservedAtMs && it.observedCardBounds == null && nodeCard == null
        }
        val transition = if (!ownUi && !signature && pixelTransition == OcrLifecycleTransition.UNKNOWN &&
            lifecycleNodes != null) {
            // Matching semantic-card disappearance is independent absence evidence, but cannot
            // widen uncalibrated navigation markers. Keep exclusions from BOTH owned sources.
            markers.scopedTransition("$joined | ${nodeBlocks.joinToString(" | ") { it.text }}",
                cardRegionText(nodeBlocks), allowWindowIdle = true)
        } else pixelTransition
        val clearAbsence = observedAbsent || (!ownUi && !signature && transition != OcrLifecycleTransition.UNKNOWN)
        // A frame with unreadable legs that contradicts the held offer (another trip leg, or another fare than the one
        // shown) is of unresolved identity, and so is every frame after it until the held card is re-established, a
        // replacement is confirmed or the card is gone, whatever the guard says: the session tracker latches it (A1 (a);
        // Codex reader 2, blocker 2). The same readable trip leg with a disagreeing fare keeps the confirmed fare (A1 (c)).
        // A route-incomplete parse is not a successful parse: main's 15 s ceiling still bounds it.
        val expired = decision != null && OcrOfferIdentity.from(parsed) == null && sessions.parseCeilingExpired(now)
        // A guard-rejected frame of the held offer only votes and is held (main's hold-last-good).
        // It publishes, WITHOUT payment and with its own geometry (A1 (a)), when it confirms a new
        // instance or reads another trip leg / contradicts the held offer; never the bare heartbeat.
        // A self-contradictory frame always publishes its suppressed card: holding would keep the
        // previous paid chip on screen. A frame that continues a stopped reader's offer publishes too, guard or not: the
        // stopped reader's chip is gone, and its confirmed economics come back with this frame's geometry, never this
        // frame's payment (Codex final review, leftover B). So does the next frame of a session whose chip the end of
        // capture took down in this pipeline (finding 2).
        val reshown = decision?.card?.sessionId?.let { it == active.hiddenSession } == true
        val card = decision?.card?.takeIf {
            !expired && (guardOk || newInstance || decision.identityUnresolved || contradictory || decision.continued != null ||
                reshown)
        }
        var disappeared = false
        // Placement never puts the chip over the legs; if our mask does cover them, a missing
        // signature may be self-inflicted and cannot count as absence (the parse ceiling bounds it).
        val selfMasked = chipRect != null && active.lastLegs.any {
            it.overlaps(HostRect(chipRect.left, chipRect.top, chipRect.right, chipRect.bottom).expanded(ChipMask.DEFAULT_MARGIN_PX))
        }
        if (decision == null) {
            // No card this frame. A signature holds; only corroborated absence retires the offer.
            fareStabilizer.breakCandidateAgreement()
            disappeared = sessions.miss(cardLike = signature || selfMasked, nowMs = now, observedGone = clearAbsence)
        } else if (card == null) {
            fareStabilizer.breakCandidateAgreement()
            disappeared = expired
        }
        if (disappeared) {
            readTally.ended(hostPackage)
            fareStabilizer.reset()
            frameOutlierGuard.reset()
            // Keep only the accepted offer's region for later in-region trip evidence. The offer
            // identity/payment are retired; guesses still cannot act elsewhere in the window.
            if (transition != OcrLifecycleTransition.ACCEPTED && transition != OcrLifecycleTransition.UNDERWAY) {
                active.lastCardBounds = null
            }
            active.lastLegs = emptyList()
            active.semanticCardWindowId = null
        }
        if (!signature && (observedAbsent || transition == OcrLifecycleTransition.IDLE ||
                transition == OcrLifecycleTransition.CANCELLED)) {
            // Completion/cancellation also expires a retained accepted-card region, even though
            // acceptance already retired the offer session and miss() can no longer disappear it.
            active.lastCardBounds = null
            active.lastCardDisplay = null
        }
        diagnostics.reading(OcrReadingEvidence(blocks.size, ownUi, signature, parsed != null, parsed?.fare != null))
        if (signature && (parsed == null || parsed.fare == null)) {
            diagnostics.blocked("incomplete reading", "parsed=${parsed != null} paymentRead=${parsed?.fare != null}")
        }
        // One instance ID reaches both consumers; only confirmed payment is allowed onto either bus.
        // Confirmation uses monotonic time; session/event/ledger timestamps remain epoch time.
        // Identity confirmation is not payment admission: a guard-rejected fare adds no payment
        // evidence, not even as a new instance's first reveal (A1 (b); the seed is admitted above).
        val shownCard = card?.let { fareStabilizer.onParsed(it, now,
            confident = decision.confidence == OcrOfferSessionTracker.Confidence.CONFIDENT,
            identityUnresolved = decision.identityUnresolved, paymentAdmissible = guardOk,
            suppressPayment = contradictory) }
        if (parsed != null && shownCard == null) {
            diagnostics.unpublishedOffer(when {
                decision == null -> OcrPublicationRejectionReason.PARSED_READINESS_BLOCKED
                decision.card == null -> decision.rejection ?: OcrPublicationRejectionReason.PARSED_SESSION_UNCONFIRMED
                expired -> OcrPublicationRejectionReason.PARSE_CEILING_EXPIRED
                else -> OcrPublicationRejectionReason.PARSED_OCR_OUTLIER
            })
        }
        if (shownCard != null) {
            if (shownCard.fare != null) readiness?.readOffer(shownCard.platform,
                shownCard.sessionId ?: "${shownCard.platform}:$capturedAtMs", capturedAtMs, token)
            shownCard.sessionId?.let { readTally.published(hostPackage, it, shownCard, now) }
            active.shownSession = shownCard.sessionId
            active.hiddenSession = null
            // Re-assert on EVERY successful parse, not only on a new offer: a Parsed on the bus
            // cancels any in-flight hide, so a stray NoCard from any other source can blank the
            // chip for at most one OCR frame (~300 ms). Downstream distinctUntilChanged collapses
            // identical verdicts, so steady re-assertion causes no re-render churn.
            OfferEventBus.tryEmit(
                OfferEvent.Parsed(shownCard.platform, capturedAtMs, shownCard,
                    identityUnresolved = decision?.identityUnresolved == true, erasures = erasures),
            )
            diagnostics.publishedOffer()
            lastOfferPackage = shownCard.platform
            val key = "${shownCard.platform}_${shownCard.fare}_${shownCard.pickupDistanceKm}_${shownCard.tripDistanceKm}"
            if (key != lastOfferKey) {
                lastOfferKey = key
            }
        } else if (lastOfferKey != null) {
            if (!disappeared && decision == null && !signature) {
                // The card may have gone: hide at once (v3's fast dismissal) but keep the
                // session, verdict and window until absence is corroborated.
                OfferEventBus.tryEmit(OfferEvent.NoCard(hostPackage, capturedAtMs, OfferEvent.Reason.SIGNATURE_ABSENT))
            } else if (!disappeared) {
                // A held host frame: the overlay's heartbeat (it defers the soft hide), never a hide.
                OfferEventBus.tryEmit(OfferEvent.LayoutUncertain(hostPackage, capturedAtMs, processedFrame = true))
            }
            if (disappeared) {
                diagnostics.blocked(if (ownUi) "hidden: Kompara foreground" else "hidden: offer no longer detected")
                // Hide the chip for whichever platform's card we last showed (NOT always DiDi).
                val gonePackage = lastOfferPackage ?: DidiOcrParser.DIDI_PACKAGE
                lastOfferKey = null
                lastOfferPackage = null
                // Card truly gone → forget the session so the next offer paints fresh and is judged
                // only against itself.
                sessions.reset()
                fareStabilizer.reset()
                frameOutlierGuard.reset()
                OfferEventBus.tryEmit(
                    OfferEvent.NoCard(
                        gonePackage,
                        capturedAtMs,
                        OfferEvent.Reason.CONFIRMED_ABSENCE,
                    ),
                )
            }
        }
        // WP-AD: a card on screen that no frame publishes, with no session, gets the grey unread notice when
        // [UnreadCardNotice] says so. A notice, never an offer: its card carries placement only, it mints no
        // session, payment or row; the lifecycle classifier sees this frame only as a card on screen (Codex 2).
        if (shownCard != null || parsed != null && decision == null) {
            // A publication takes the window over in place under its own key. A host the reader may no longer read
            // gets the hide too (round 4): a stale token can leave the overlay's own readiness gate unchanged.
            if (shownCard != null) endNotice("PUBLISHED") else endNotice("READINESS", hideFor = hostPackage, atMs = capturedAtMs)
        } else {
            // A session that reached its parse ceiling with the card still there has had its 15 s. A notice still on
            // screen then (its session never published) is retired with an event that removes it (round 5).
            if (disappeared && signature) {
                val onScreen = notice.state == UnreadCardNotice.State.SHOWN
                val shownMs = notice.shownForMs(now)
                notice.retire()
                readTally.noticeEnded(hostPackage)
                if (onScreen) {
                    diagnostics.blocked("UNREAD_NOTICE_ENDED", "cause=SESSION_CEILING shownMs=$shownMs")
                    OfferEventBus.tryEmit(OfferEvent.NoCard(hostPackage, capturedAtMs, OfferEvent.Reason.CONFIRMED_ABSENCE))
                }
            }
            val unread = signature && parsed?.hostGeometry != null && decision != null && !sessions.isPresent()
            // Round 3b: with no session the only mask is the notice's own; a masked rejection means it is in the way.
            val masked = decision?.rejection == OcrPublicationRejectionReason.PARSED_CARD_MASKED && !sessions.isPresent()
            val frame = when {
                masked -> UnreadCardNotice.Frame.MASKED
                unread -> UnreadCardNotice.Frame.UNREAD
                signature -> UnreadCardNotice.Frame.SIGNATURE
                clearAbsence -> UnreadCardNotice.Frame.ABSENT_CLEAR
                selfMasked -> UnreadCardNotice.Frame.ABSENT_UNDER_CHIP
                else -> UnreadCardNotice.Frame.ABSENT
            }
            val wasShown = notice.state == UnreadCardNotice.State.SHOWN
            val shownMs = notice.shownForMs(now)
            when (notice.onFrame(frame, now)) {
                UnreadCardNotice.Action.SHOW -> {
                    if (!wasShown) {
                        diagnostics.blocked("UNREAD_NOTICE_SHOWN", "frames=${notice.shownAfterFrames} spanMs=${notice.shownAfterMs}")
                        readTally.noticeShown(hostPackage, requireNotNull(parsed), now)
                        // C-08: Ganancias' first day says a card went unread; never a read, a failure or a ledger row.
                        readiness?.unreadOffer(hostPackage, capturedAtMs, token)
                    }
                    OfferEventBus.tryEmit(OfferEvent.Unreadable(hostPackage, capturedAtMs, placementOnly(requireNotNull(parsed))))
                }
                UnreadCardNotice.Action.HEARTBEAT ->
                    OfferEventBus.tryEmit(OfferEvent.LayoutUncertain(hostPackage, capturedAtMs, processedFrame = true))
                UnreadCardNotice.Action.SOFT_HIDE ->
                    OfferEventBus.tryEmit(OfferEvent.NoCard(hostPackage, capturedAtMs, OfferEvent.Reason.SIGNATURE_ABSENT))
                UnreadCardNotice.Action.HIDE -> {
                    val cause = when {
                        notice.state == UnreadCardNotice.State.RETIRED -> "CAP"
                        frame == UnreadCardNotice.Frame.MASKED -> "MASKED"
                        frame == UnreadCardNotice.Frame.ABSENT_CLEAR -> "CLEAR_ABSENCE"
                        else -> "ABSENCE"
                    }
                    diagnostics.blocked("UNREAD_NOTICE_ENDED", "cause=$cause shownMs=$shownMs")
                    // Our own notice in the reader's way is no end of its card: the next frame may read it.
                    if (cause != "MASKED") readTally.noticeEnded(hostPackage)
                    OfferEventBus.tryEmit(OfferEvent.NoCard(hostPackage, capturedAtMs, OfferEvent.Reason.CONFIRMED_ABSENCE))
                }
                UnreadCardNotice.Action.NONE -> Unit
            }
            // Clear absence ends the card even when a masked frame had already taken the notice down.
            if (frame == UnreadCardNotice.Frame.ABSENT_CLEAR) readTally.noticeEnded(hostPackage)
        }

        // B-039 OCR ledger: drive the trip lifecycle (offer → accept → trip → close) from the same
        // frames. Transition-deduped inside the classifier, so this is a no-op on most frames. Never
        // for our own UI (the classifier would mis-read Kompara's screens as idle and close a trip).
        // Attribute + gate the ledger by the foreground host: the capture sees the WHOLE screen, so a
        // non-host app (WhatsApp, the shade) must NOT feed the trip ledger. The OS host snapshot
        // selected the parser above and also owns every lifecycle event in this frame.
        if (signature && (shownCard == null || shownCard.fare == null)) {
            readiness?.failedOffer(hostPackage, token)
        }
        if (!ownUi && readiness?.canRead(hostPackage, token) != false) {
            // sessions.isPresent() is the DEBOUNCED "card on screen" state (held through garble),
            // so the offer session doesn't split on a single OCR dropout — same policy as the chip.
            // Both consumers receive the same stabilized card and immutable session identity.
            // Codex 2: a recognised card no frame publishes (no session: its route incomplete or withheld) is still a
            // card on screen. It freezes the screen under it and leaves the earlier offer no acceptance candidate.
            // Codex 3, finding 3: the lifecycle takes the acceptance veto, not the payment's identity decision.
            val unpublished = signature && shownCard == null && !sessions.isPresent()
            lifecycleClassifier.onFrame("", shownCard, signature || sessions.isPresent(), hostPackage, capturedAtMs,
                observedIdle = observedAbsent, transition = transition,
                identityUnresolved = unpublished || decision?.acceptanceVetoed == true,
                online = markers.isConfirmedIdleChrome(joined))
                ?.let { OcrLifecycleBus.tryEmit(it.observedUnder(erasures)) }
        }

        diagnostics.diag(frameDiagnostic(capturedAtMs, gapMs, timing, blocks.size, ownUi, signature, parsed,
            decision, shownCard, chipRect) + " " + validationDiagnostic(parsed, guardBypassed, contradictory && shownCard != null) +
            " notice=${notice.state.code}")
        // TEMP DIAG: record offer frames for fixture building — debug builds only (never our own
        // UI). Release builds must store NO screen content, per the Play data-safety posture. The
        // files hold real addresses: pull them to .session-captures, never into the repository.
        // Signature frames and frames of a present session are always recorded; a lookalike with
        // neither (the idle Uber home: "$" earnings, "+$N" surge, "N-N min" wait pills) at most
        // once per [LOOKALIKE_RECORD_INTERVAL_MS].
        val sessionFrame = signature || sessionAtStart || sessions.isPresent()
        val lookalike = !sessionFrame && recordFixtures && fixtureDir != null &&
            lastLookalikeRecordAtMs?.let { now - it >= LOOKALIKE_RECORD_INTERVAL_MS } != false &&
            looksLikeOffer(rawBlocks.joinToString(" | ") { it.text })
        if (recordFixtures && fixtureDir != null && !ownUi && (sessionFrame || lookalike)) {
            if (lookalike) lastLookalikeRecordAtMs = now
            runCatching {
                val dir = File(fixtureDir, DebugRecordings.OCR_FRAMES).apply { mkdirs() }
                val file = File(dir, "ocr_$capturedAtMs.json")
                file.writeText(fixtureJson(capturedAtMs, hostPackage, chipRect,
                    requireNotNull(windowOwnership), rawBlocks, ownedBlocks, parsed, signature, decision, shownCard))
                // A-11: a shift can run for hours after its lane started; every frame keeps the cap, with one
                // delete and no listing while the capture lock is held (TD-V4-34).
                FixtureFiles.recorded(file, MAX_FIXTURE_FILES)
            }
        }
    }

    /** TEMP DIAG: numbers, booleans and rects only — never the fare, addresses or screen text. */
    private fun frameDiagnostic(capturedAtMs: Long, gapMs: Long?, timing: FrameTiming?, blocks: Int, ownUi: Boolean,
        signature: Boolean, parsed: mx.kompara.parsers.model.OfferCard?,
        decision: OcrOfferSessionTracker.Decision?, shown: mx.kompara.parsers.model.OfferCard?,
        chipRect: ScreenRect?): String =
        "frame at=$capturedAtMs gapMs=$gapMs shotMs=${timing?.screenshotMs} ocrMs=${timing?.ocrMs} " +
            "retries=${timing?.rateLimitRetries} blocks=$blocks ownUi=$ownUi signature=$signature " +
            "parsed=${parsed != null} paymentRead=${parsed?.fare != null} fareBounds=${parsed?.fareBounds?.rect()} " +
            "legs=${parsed?.pickupEtaMin}/${parsed?.pickupDistanceKm}+${parsed?.tripDurationMin}/${parsed?.tripDistanceKm} " +
            "routeHash=${parsed?.let(OcrOfferIdentity::from)?.tripKey?.hashCode()} " +
            "sid=${decision?.card?.sessionId?.takeLast(4)} confidence=${decision?.confidence} " +
            "unresolved=${decision?.identityUnresolved} replaced=${decision?.replaced} " +
            "votes=${decision?.votes} rejection=${decision?.rejection} shownPayment=${shown?.fare != null} " +
            "chip=${chipRect?.let { "${it.left},${it.top},${it.right},${it.bottom}" }}"

    /**
     * TEMP DIAG (0.2.15): the card-arithmetic validation as codes, bits and booleans only. Residuals
     * are minutes, tenths of a km and a bounded dimensionless money ppm; NA when not evaluated. Never
     * an amount, a token or text. Provenance: 2 bits per slot (fare, rate, total min/km, pickup min/km,
     * trip min/km; 0 absent, 1 read, 2 repaired, 3 recovered); repairs: 1 confusable, 2 decimal, 4 unit.
     */
    private fun validationDiagnostic(parsed: mx.kompara.parsers.model.OfferCard?, guardBypassed: Boolean,
        suppressed: Boolean): String {
        val v = parsed?.validation
        fun residual(check: mx.kompara.parsers.model.IdentityCheck?) = check?.takeIf { it.evaluated }?.residual ?: "NA"
        val provenance = v?.slots?.foldIndexed(0) { i, bits, field ->
            bits or (when (field.provenance) {
                null -> 0
                mx.kompara.parsers.model.FieldProvenance.READ -> 1
                mx.kompara.parsers.model.FieldProvenance.REPAIRED -> 2
                mx.kompara.parsers.model.FieldProvenance.RECOVERED -> 3
            } shl (2 * i))
        }
        return "validationVersion=$VALIDATION_VERSION grade=${v?.grade?.ordinal ?: -1} " +
            "selectionCertain=${v?.selectionCertain} selectedBands=${parsed?.instanceEvidence?.cardBands?.size} " +
            "fareCandidates=${v?.fareCandidates} completeRoute=${parsed?.let { OcrOfferIdentity.from(it) != null }} " +
            "provenanceBits=$provenance repairBits=${v?.slots?.fold(0) { bits, f -> bits or f.repairs }} " +
            "minuteEval=${v?.minutes?.evaluated} minuteResidual=${residual(v?.minutes)} " +
            "distanceEval=${v?.distance?.evaluated} distanceResidualTenths=${residual(v?.distance)} " +
            "moneyEval=${v?.money?.evaluated} moneyResidualPpm=${residual(v?.money)} " +
            "moneyWithinBound=${v?.money?.let { it.evaluated && it.holds }} guardBypassedByIdentity=$guardBypassed " +
            "paymentSuppressedByContradiction=$suppressed recoveryOperands=${v?.slots?.fold(0) { bits, f -> bits or f.operands }}"
    }

    private fun mx.kompara.parsers.model.OfferContentBounds.rect() = "$left,$top,$right,$bottom"

    private fun fixtureJson(capturedAtMs: Long, host: String, chipRect: ScreenRect?,
        ownership: mx.kompara.capture.HostWindowOwnership, raw: List<OcrBlock>, owned: List<OcrBlock>,
        parsed: mx.kompara.parsers.model.OfferCard?, signature: Boolean,
        decision: OcrOfferSessionTracker.Decision?, shown: mx.kompara.parsers.model.OfferCard?): String {
        fun rect(l: Int, t: Int, r: Int, b: Int) = JSONObject().put("left", l).put("top", t).put("right", r).put("bottom", b)
        fun HostRect.json() = rect(left, top, right, bottom)
        fun OcrBlock.json(withText: Boolean) = rect(bounds.left, bounds.top, bounds.right, bounds.bottom).apply {
            // Other windows (notifications, the edge panel) can carry private text: bounds only.
            if (withText) put("text", text) else put("package", "non-host").put("redacted", true)
        }
        val ownedSet = owned.toSet()
        return JSONObject()
            .put("capturedAtMs", capturedAtMs).put("host", host)
            .put("chipRect", chipRect?.let { rect(it.left, it.top, it.right, it.bottom) } ?: JSONObject.NULL)
            .put("ownership", JSONObject().put("windowBounds", ownership.windowBounds.json())
                .put("excludedBounds", JSONArray(ownership.excludedBounds.map { it.json() }))
                .put("placementExcludedBounds", JSONArray(ownership.placementExcludedBounds.map { it.json() })))
            .put("raw", JSONArray(raw.map { it.json(it in ownedSet) }))
            .put("owned", JSONArray(owned.map { it.json(true) }))
            .put("parsed", parsed?.let { p -> JSONObject().put("fare", p.fare ?: JSONObject.NULL)
                .put("fareBounds", p.fareBounds?.let { rect(it.left, it.top, it.right, it.bottom) } ?: JSONObject.NULL)
                .put("pickup", JSONArray(listOf(p.pickupEtaMin, p.pickupDistanceKm).map { it ?: JSONObject.NULL }))
                .put("trip", JSONArray(listOf(p.tripDurationMin, p.tripDistanceKm).map { it ?: JSONObject.NULL }))
                .put("contentBounds", p.contentBounds?.let { rect(it.left, it.top, it.right, it.bottom) } ?: JSONObject.NULL)
                .put("variant", p.variant ?: JSONObject.NULL).put("action", p.instanceEvidence?.action ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
            .put("signature", signature)
            .put("decision", decision?.let { d -> JSONObject().put("confidence", d.confidence.name)
                .put("identityUnresolved", d.identityUnresolved).put("replaced", d.replaced)
                .put("rejection", d.rejection?.name ?: JSONObject.NULL) } ?: JSONObject.NULL)
            .put("shownFare", shown?.fare ?: JSONObject.NULL)
            .toString(1)
    }

    /**
     * Unknown OS visibility pauses evidence agreement without ending the durable offer or hiding
     * its chip. No frame was processed, so the event postpones none of the overlay's watchdog
     * deadlines (soft hide 3 s after the last processed frame, detach 15 s after the last parse).
     */
    fun onCaptureUncertain(nowWallMs: Long) {
        currentHost?.let {
            fareStabilizer.breakCandidateAgreement()
            sessions.suspendObservation()
            OfferEventBus.tryEmit(OfferEvent.LayoutUncertain(it, nowWallMs))
        }
    }

    /** F2: the offer on screen when this reader stops, or when capture last ended, for the next reader to continue. */
    fun heldOffer(): SessionHandoff? = currentHost?.let { host ->
        hosts[host]?.let { it.offers.held(it.fare.held(), it.outliers.window())?.copy(erasures = erasures) }
    } ?: suspended

    /**
     * End visibility, not the offer. Departure/lock/capture interruption hides immediately and
     * breaks consecutive agreement. A return to either host within the parse ceiling resumes its own
     * durable session; observed absence, corroborated replacement or the ceiling (A-09) retires it.
     */
    fun onCaptureEnd(nowWallMs: Long) {
        suspended = heldOffer()
        currentHost?.let { host ->
            OfferEventBus.tryEmit(OfferEvent.NoCard(host, nowWallMs, OfferEvent.Reason.NOT_VISIBLE))
            active.hiddenSession = active.shownSession
            fareStabilizer.breakCandidateAgreement()
            sessions.suspendObservation()
            lifecycleClassifier.onObservationLost(nowWallMs)?.let { OcrLifecycleBus.tryEmit(it.observedUnder(erasures)) }
        }
        endNotice("CAPTURE_END") // the NOT_VISIBLE above already hides it
        lastOfferKey = null
        lastOfferPackage = null
        currentHost = null
        diagnostics.endBurst()
    }

    /**
     * WP-AD: a boundary ends the unread notice and its run. Every end of a notice that was on screen leaves the overlay
     * an event that removes it (round 4): a publication's `Parsed` or the end of capture's `NOT_VISIBLE` already does;
     * otherwise [hideFor] gets `NoCard(CONFIRMED_ABSENCE)`. If the overlay's gate drops it, its readiness flow hides.
     * Codes and counts only.
     */
    private fun endNotice(cause: String, hideFor: String? = null, atMs: Long = 0L) {
        // A publication has already taken its held telemetry outcome over (S5 review), and the end of capture suspends the
        // notice's card as it does a session (Codex reader 2, blocker 4): only a reader that may not read ends it unread.
        if (cause == "READINESS") hideFor?.let(readTally::noticeEnded)
        val shownMs = notice.shownForMs(SystemClock.elapsedRealtime())
        if (!notice.reset()) return
        diagnostics.blocked("UNREAD_NOTICE_ENDED", "cause=$cause shownMs=$shownMs")
        hideFor?.let { OfferEventBus.tryEmit(OfferEvent.NoCard(it, atMs, OfferEvent.Reason.CONFIRMED_ABSENCE)) }
    }

    /** WP-AD: what placement needs of an unpublished card, nothing else: no fare, legs, session, validation or raw text. */
    private fun placementOnly(card: mx.kompara.parsers.model.OfferCard) = mx.kompara.parsers.model.OfferCard(
        platform = card.platform, contentBounds = card.contentBounds, fareBounds = card.fareBounds,
        captureSource = card.captureSource, hostGeometry = card.hostGeometry, instanceEvidence = card.instanceEvidence)

    private fun looksLikeOffer(text: String): Boolean =
        (text.contains("$") || text.contains("MXN", true)) &&
            (text.contains("km", true) || text.contains("min", true))

    companion object {
        /** TEMP DIAG: newest fixture files kept, when a capture lane starts and as frames are recorded (debug builds only). */
        const val MAX_FIXTURE_FILES = 1_500
        private const val LOOKALIKE_RECORD_INTERVAL_MS = 5_000L

        /** TEMP DIAG: prune [fixtureDir]/ocr-fixtures to the newest [keep] frames when a lane starts; never throws. */
        fun pruneFixtures(fixtureDir: File, keep: Int = MAX_FIXTURE_FILES) {
            runCatching { FixtureFiles.prune(File(fixtureDir, DebugRecordings.OCR_FRAMES), keep) }
        }

        // How recently the accessibility service must have seen a target app foreground for an OCR
        // frame (without a parsed card) to be attributed to the trip ledger. NEEDS ON-DEVICE CALIBRATION.
        private const val HOST_FOREGROUND_FRESHNESS_MS = 1_500L
        /** Three silent-lane frames (0.85 s cadence), so the guard holds the two priors it needs. */
        private const val OUTLIER_WINDOW_MS = 3_000L
        /** TEMP DIAG: the card-arithmetic rules logged by [validationDiagnostic]. */
        private const val VALIDATION_VERSION = 1
    }
}
