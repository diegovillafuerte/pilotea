package mx.kompara.ocr

import mx.kompara.capture.lifecycle.LifecycleSignal
import mx.kompara.parsers.model.OfferCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The OCR → lifecycle-signal mapping (B-039 OCR ledger path). OCR runs ~3×/s, so the contract is:
 * emit only on a phase change or a new offer; hold the current phase through garbled frames.
 */
class OcrLifecycleClassifierTest {

    private val classifier = OcrLifecycleClassifier()

    private val uberCard = OfferCard(
        platform = "com.ubercab.driver",
        fare = 96.17,
        pickupDistanceKm = 0.8,
        pickupEtaMin = 5.0,
        tripDistanceKm = 11.3,
        tripDurationMin = 32.0,
    )

    /** Uber's accepted screen (B-084): the header over its itinerary; the header alone is also the home sheet's. */
    private val acceptedScreen = "Agenda de viajes | Inicio UberX"

    // offerPresent mirrors CardPresenceTracker.isPresent() — debounced "card on screen". Defaults to
    // card-parsed; pass it explicitly to simulate a held garble frame (true) or a real exit (false).
    // host is the authoritative foreground target app (the service only calls when one is foreground).
    private fun frame(
        text: String = "",
        card: OfferCard? = null,
        offerPresent: Boolean = card != null,
        host: String = "com.ubercab.driver",
        t: Long = 0L,
    ) = classifier.onFrame(text, card, offerPresent, host, t)

    @Test fun `confirmed OCR fare revision updates one identified route without dropping missing frames`() {
        val known = uberCard.copy(captureSource = "OCR", sessionId = "route-session", paymentBasis = "DRIVER_PAYMENT")
        assertTrue(frame(card = known, t = 1) is LifecycleSignal.OfferSeen)
        assertNull(frame(card = known.copy(fare = null), t = 2))
        val update = frame(card = known.copy(fare = 147.46), t = 3) as LifecycleSignal.OfferSeen
        assertEquals(147.46, update.card.fare!!, 0.001)
        assertEquals(known.sessionId, update.card.sessionId)
        assertNull(frame(card = update.card, t = 4))
        assertNull(frame(card = update.card.copy(fare = null), t = 5))
    }

    @Test fun `a fare revision cannot bypass unknown or changed route evidence`() {
        val known = uberCard.copy(captureSource = "OCR", sessionId = "route-session", paymentBasis = "DRIVER_PAYMENT")
        frame(card = known, t = 1)
        assertNull(frame(card = known.copy(fare = 147.46, pickupEtaMin = null), t = 2))
        // Round 3 (Codex R2 #2): the trip leg is the identity key; a changed trip leg never revises.
        assertNull(frame(card = known.copy(fare = 147.46, tripDurationMin = 33.0), t = 3))
        assertNull(frame(card = known.copy(fare = 147.46, tripDistanceKm = 11.4), t = 3))
        assertNull(frame(card = known.copy(fare = 147.46, paymentBasis = "UNCONFIRMED"), t = 4))
    }

    @Test fun `a confirmed same-trip revision carries the moved pickup leg`() {
        // Round 3 (Codex R2 #2): the pickup leg may change live between the misread first reveal and
        // the stabilizer's revision; it must not keep the revision out of the ledger. Round 4 (A2):
        // frames reach the classifier as the pipeline publishes them (FareStabilizer's confirmed
        // economics), so the revision needs two consecutive agreeing observations.
        val stabilizer = FareStabilizer()
        fun observe(card: OfferCard, t: Long) = frame(card = stabilizer.onParsed(card, t * 850), t = t)
        val known = uberCard.copy(captureSource = "OCR", sessionId = "route-session", paymentBasis = "DRIVER_PAYMENT")
        assertTrue(observe(known, 1) is LifecycleSignal.OfferSeen)
        val revised = known.copy(fare = 147.46, pickupEtaMin = 6.0, pickupDistanceKm = 0.9)
        assertNull("One observation never revises the ledger", observe(revised, 2))
        val update = observe(revised, 3) as LifecycleSignal.OfferSeen
        assertEquals(147.46, update.card.fare!!, 0.001)
        assertEquals(6.0, update.card.pickupEtaMin!!, 0.0)
        assertEquals(0.9, update.card.pickupDistanceKm!!, 0.0)
        assertNull("A payment-less frame never rewrites the pickup", frame(card = update.card.copy(fare = null,
            paymentBasis = "UNCONFIRMED", pickupDistanceKm = 9.0), t = 3))
    }

    @Test
    fun `first partial frame enriches the same session once when fields become readable`() {
        val complete = uberCard.copy(sessionId = "same", paymentBasis = "DRIVER_PAYMENT")
        val partial = complete.copy(fare = null, tripDurationMin = null, paymentBasis = "UNCONFIRMED")
        assertTrue(frame(card = partial, t = 1) is LifecycleSignal.OfferSeen)
        val amount = partial.copy(fare = complete.fare, paymentBasis = complete.paymentBasis)
        assertTrue(frame(card = amount, t = 2) is LifecycleSignal.OfferSeen)
        assertNull(frame(card = partial, t = 3))
        val restored = frame(card = complete, t = 4) as LifecycleSignal.OfferSeen
        assertEquals(complete.fare, restored.card.fare)
        assertEquals(complete.tripDurationMin, restored.card.tripDurationMin)
        assertNull(frame(card = complete.copy(tripDistanceKm = 113.0), t = 5))
        assertNull(frame(card = complete, t = 6))
    }

    @Test
    fun `a new offer emits OfferSeen, re-asserting the same offer is silent`() {
        val first = frame(card = uberCard, t = 1)
        assertTrue(first is LifecycleSignal.OfferSeen)
        assertEquals("com.ubercab.driver", (first as LifecycleSignal.OfferSeen).card.platform)
        // Same offer parsed again on the next frame → no duplicate.
        assertNull(frame(card = uberCard, t = 2))
        // A garbled frame mid-offer (no parse, signature still present) → still no transition.
        assertNull(frame(text = "MXN96.17 garbled", card = null, offerPresent = true, t = 3))
    }

    @Test
    fun `offer to trip to idle emits one signal per transition, attributed to the offer platform`() {
        frame(card = uberCard, t = 10) // OfferSeen, sets platform context
        // Card gone, navigation screen → accept.
        val trip = frame(text = "Iniciar viaje | Llegar a Colonia Ejemplo", t = 11)
        assertTrue(trip is LifecycleSignal.TripStateEntered)
        assertEquals("com.ubercab.driver", (trip as LifecycleSignal.TripStateEntered).packageName)
        // Still navigating → no repeat.
        assertNull(frame(text = "En camino al destino", t = 12))
        // Back to the home/searching screen → trip closes.
        val idle = frame(text = "Buscando viajes | Estás conectado", t = 13)
        assertTrue(idle is LifecycleSignal.IdleStateEntered)
        assertEquals("com.ubercab.driver", (idle as LifecycleSignal.IdleStateEntered).packageName)
        // Still idle → no repeat.
        assertNull(frame(text = "Buscando viajes", t = 14))
    }

    @Test
    fun `trip and idle are attributed to the foreground host, even before an offer`() {
        // The reader is on, driver is on the Uber home before any offer — the host comes from the
        // accessibility service, so the shift can start here (not only at the first offer).
        val idle = frame(text = "Buscando viajes", host = "com.ubercab.driver", t = 1)
        assertTrue(idle is LifecycleSignal.IdleStateEntered)
        assertEquals("com.ubercab.driver", (idle as LifecycleSignal.IdleStateEntered).packageName)
    }

    @Test
    fun `non-offer frames attribute to the CURRENT host, not the last offer's platform`() {
        // Regression for cross-target ledger mutation: an Uber offer, then the driver foregrounds
        // DiDi and sees its idle screen — the idle must be attributed to DiDi, not Uber.
        frame(card = uberCard, host = "com.ubercab.driver", t = 1) // OfferSeen(uber)
        val didiIdle = frame(text = "Buscando viajes", host = "com.didiglobal.driver", t = 2)
        assertTrue(didiIdle is LifecycleSignal.IdleStateEntered)
        assertEquals("com.didiglobal.driver", (didiIdle as LifecycleSignal.IdleStateEntered).packageName)
    }

    @Test
    fun `a different offer after the prior one leaves emits a fresh OfferSeen`() {
        frame(card = uberCard, t = 1) // OfferSeen
        frame(text = "Buscando viajes", card = null, offerPresent = false, t = 2) // session ends (idle)
        val cheaper = uberCard.copy(fare = 40.0, tripDistanceKm = 2.4)
        assertTrue(frame(card = cheaper, t = 3) is LifecycleSignal.OfferSeen) // new session
    }

    @Test
    fun `OCR jitter on the same card does not re-emit a duplicate offer (TD-028)`() {
        // Same card, but OCR flickers the trip distance 11.3 -> 113 -> 1.4 across frames. The session
        // (continuous card presence) must yield exactly ONE OfferSeen, not three duplicate ledger
        // offers. Regression guard for the dedup-by-numeric-key bug the review caught.
        assertTrue(frame(card = uberCard, t = 1) is LifecycleSignal.OfferSeen)
        assertNull(frame(card = uberCard.copy(tripDistanceKm = 113.0), t = 2))
        assertNull(frame(card = uberCard.copy(tripDistanceKm = 1.4), t = 3))
        // A garbled frame (no parse, signature present) mid-session also doesn't re-emit.
        assertNull(frame(text = "MXN96.17 garble", card = null, offerPresent = true, t = 4))
    }

    @Test
    fun `back-to-back offers from different platforms each emit OfferSeen with no idle between`() {
        val uber = frame(card = uberCard, host = "com.ubercab.driver", t = 1)
        assertTrue(uber is LifecycleSignal.OfferSeen)
        // A DiDi offer replaces the Uber one with NO intervening non-offer frame (presence stays
        // "present"). The platform changed, so it must be a fresh ledger offer — not swallowed.
        val didiCard = OfferCard(
            platform = "com.didiglobal.driver",
            fare = 70.0,
            pickupDistanceKm = 1.0,
            pickupEtaMin = 4.0,
            tripDistanceKm = 5.0,
            tripDurationMin = 12.0,
        )
        val didi = frame(card = didiCard, host = "com.didiglobal.driver", t = 2)
        assertTrue(didi is LifecycleSignal.OfferSeen)
        assertEquals("com.didiglobal.driver", (didi as LifecycleSignal.OfferSeen).card.platform)
    }

    @Test
    fun `a different fare on the same platform back-to-back emits a fresh OfferSeen`() {
        assertTrue(frame(card = uberCard, t = 1) is LifecycleSignal.OfferSeen)
        // Distinct fare with no gap → genuinely a new offer (fare is stable, unlike jittery distance).
        assertTrue(frame(card = uberCard.copy(fare = 211.40), t = 2) is LifecycleSignal.OfferSeen)
    }

    @Test
    fun `an idle frame between two sightings of the same offer is a real transition`() {
        frame(card = uberCard, t = 1) // OfferSeen
        // Genuinely not an offer and no signature → idle transition (the offer truly left).
        val idle = frame(text = "Buscando viajes", card = null, offerPresent = false, t = 2)
        assertTrue(idle is LifecycleSignal.IdleStateEntered)
        // The same offer re-appearing later is a new OfferSeen (phase left OFFER).
        assertTrue(frame(card = uberCard, t = 3) is LifecycleSignal.OfferSeen)
    }

    @Test
    fun `capture loss records no completion and resets clean`() {
        frame(card = uberCard, t = 1) // OfferSeen — platform context = uber
        frame(text = "Iniciar viaje | En camino", t = 2) // TripStateEntered — open trip
        // Projection lost mid-trip (screen lock): close out the ledger session.
        val closing = classifier.onCaptureEnd(99)
        assertTrue(closing is LifecycleSignal.ObservationLost)
        assertEquals("com.ubercab.driver", (closing as LifecycleSignal.ObservationLost).packageName)
        // Reset happened: a fresh offer after the restart emits OfferSeen again (no wedge).
        assertTrue(frame(card = uberCard, t = 3) is LifecycleSignal.OfferSeen)
    }

    // A-02: the last card before the trip screen was of unresolved identity (the next offer's first frame,
    // still under the held session): the acceptance carries that doubt. A card that re-establishes the
    // held identity clears it.
    @Test fun `a trip screen after a card of unresolved identity carries the doubt until identity returns`() {
        val held = uberCard.copy(sessionId = "a", paymentBasis = "DRIVER_PAYMENT")
        val next = held.copy(fare = null, paymentBasis = "UNCONFIRMED", tripDistanceKm = 6.3, tripDurationMin = 49.0)
        assertTrue(classifier.onFrame("", held, true, "com.ubercab.driver", 1) is LifecycleSignal.OfferSeen)
        assertNull(classifier.onFrame("", next, true, "com.ubercab.driver", 2, identityUnresolved = true))
        val doubtful = frame(text = acceptedScreen, t = 3) as LifecycleSignal.TripStateEntered
        assertTrue(doubtful.offerIdentityUnresolved)

        val fresh = OcrLifecycleClassifier()
        fresh.onFrame("", held, true, "com.ubercab.driver", 1)
        fresh.onFrame("", next, true, "com.ubercab.driver", 2, identityUnresolved = true)
        fresh.onFrame("", held, true, "com.ubercab.driver", 3)
        val clear = fresh.onFrame(acceptedScreen, null, false, "com.ubercab.driver", 4) as LifecycleSignal.TripStateEntered
        assertEquals(false, clear.offerIdentityUnresolved)
    }

    // A-04 review: a trip screen after a card says what showed before the card. A trip screen already up then
    // comes back the same way whether the card was taken, declined or let go. An idle screen is not one; before
    // any screen (a new reader, another host) nothing is known. One unread capture between the trip screen and
    // the card is the card sliding up over the trip markers, not another screen. (This used to assert false
    // for it: the round-2 review's phantom booking.)
    @Test fun `a trip screen after a card says whether a trip screen showed before it`() {
        val host = "com.ubercab.driver"
        fun after(vararg before: String, cards: List<OfferCard> = listOf(uberCard)): Boolean? {
            val c = OcrLifecycleClassifier()
            before.forEachIndexed { i, text -> c.onFrame(text, null, false, host, i.toLong()) }
            cards.forEachIndexed { i, card -> c.onFrame("", card, true, host, 10L + i) }
            return (c.onFrame(acceptedScreen, null, false, host, 20) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer
        }
        assertEquals(true, after(acceptedScreen))
        assertEquals(true, after("Viaje en curso | Finalizar viaje"))
        assertEquals(true, after(acceptedScreen, cards = listOf(uberCard, uberCard.copy(fare = 50.0))))
        assertEquals(true, after(acceptedScreen, "mapa ilegible"))
        assertEquals(false, after("Buscando viajes"))
        assertNull(after())

        // Several cards over the trip screen, each back to it.
        frame(text = acceptedScreen, t = 1)
        frame(card = uberCard, t = 2)
        assertEquals(true, (frame(text = acceptedScreen, t = 3) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer)
        frame(card = uberCard.copy(fare = 50.0), t = 4)
        assertEquals(true, (frame(text = acceptedScreen, t = 5) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer)
        // The pipeline's capture end (it calls onObservationLost, never onCaptureEnd) keeps the screen last read:
        // the time away is not watched. Another host knows nothing of the screen before its first card.
        classifier.onObservationLost(6)
        frame(card = uberCard, t = 7)
        assertEquals(true, (frame(text = acceptedScreen, t = 8) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer)
        val didi = "com.didiglobal.driver"
        frame(card = uberCard.copy(platform = didi), host = didi, t = 9)
        assertNull((frame(text = "Viaje aceptado", host = didi, t = 10) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer)
    }

    // Codex 3, finding 1: the screen under a card travels with the time it was last read, across a suspension, so the
    // tracker can tell a screen read before the current shift began.
    @Test fun `the screen under a card carries the time it was last read`() {
        val host = "com.ubercab.driver"
        val c = OcrLifecycleClassifier()
        c.onFrame(acceptedScreen, null, false, host, 1_000)
        c.onFrame(acceptedScreen, null, false, host, 1_850)
        c.onObservationLost(2_000)
        c.onFrame("", uberCard, true, host, 2_000_000)
        val trip = c.onFrame(acceptedScreen, null, false, host, 2_000_850) as LifecycleSignal.TripStateEntered
        assertEquals(true, trip.tripScreenBeforeOffer)
        assertEquals(1_850L, trip.tripScreenReadAt)
    }

    // A-04 review, round 2: what was under a card, at the silent lane's ~0.85 s captures. A trip screen read in the
    // last 5 watched seconds is still there (the card's slide-in hides the bottom markers for a capture or two).
    // A screen watched longer without a trip marker is not one (A's end went unseen: DiDi's waiting screen). Time
    // without frames (a frozen reader, capture lost while another app is in front) is not watched, so it changes
    // nothing. A card keeps what was under it, so back-to-back cards say the same.
    @Test fun `the screen before a card is the one read in the last few watched seconds`() {
        val host = "com.ubercab.driver"
        val lost = "LOST"
        fun before(vararg events: Pair<Long, Any>): Boolean? {
            val c = OcrLifecycleClassifier()
            events.forEach { (t, e) ->
                when (e) {
                    lost -> c.onObservationLost(t)
                    is OfferCard -> c.onFrame("", e, true, host, t)
                    else -> c.onFrame(e as String, null, false, host, t)
                }
            }
            val end = events.last().first + 850
            return (c.onFrame(acceptedScreen, null, false, host, end) as LifecycleSignal.TripStateEntered).tripScreenBeforeOffer
        }
        fun unread(from: Long, until: Long) = (from..until step 850).map { it to "mapa ilegible" }.toTypedArray()
        val next = uberCard.copy(fare = 50.0)
        fun card(card: OfferCard, from: Long, until: Long) = (from..until step 850).map { it to card }.toTypedArray()

        assertEquals(true, before(0L to acceptedScreen, *unread(850, 1_700), 2_550L to uberCard))
        assertEquals(false, before(0L to acceptedScreen, *unread(850, 6_800), 7_650L to uberCard))
        assertEquals(false, before(0L to "Buscando viajes", 850L to "mapa ilegible", 1_700L to uberCard))
        assertNull(before(0L to "mapa ilegible", 850L to "mapa ilegible", 1_700L to uberCard))
        // The reader froze, or the pipeline ended capture: the card is the first frame back.
        assertEquals(true, before(0L to acceptedScreen, 850L to "mapa ilegible", 60_000L to uberCard))
        assertEquals(true, before(0L to acceptedScreen, 850L to "mapa ilegible", 1_000L to lost, 120_000L to uberCard))
        assertEquals(true, before(0L to acceptedScreen, 850L to lost, 120_000L to "mapa ilegible", 120_850L to uberCard))
        assertEquals(false, before(0L to acceptedScreen, *unread(850, 6_800), 7_000L to lost, 120_000L to uberCard))
        // Back on a screen no marker reads, watched a while after the gap (A-04).
        assertEquals(false, before(0L to acceptedScreen, *unread(60_000, 66_800), 67_650L to uberCard))
        // Back-to-back cards keep what was under the first.
        assertEquals(true, before(0L to acceptedScreen, *card(uberCard, 850, 15_300), 16_150L to "mapa ilegible",
            17_000L to next))
        assertNull(before(*card(uberCard, 0, 14_450), 15_300L to "mapa ilegible", 16_150L to next))
        assertEquals(false, before(0L to "Buscando viajes", *card(uberCard, 850, 15_300), 16_150L to "mapa ilegible",
            17_000L to next))
    }

    // After a reader restart mid-trip (a new pipeline) nothing has been read, and the open trip's own screen may be
    // under the next card. However long an unread screen is watched, what was under the card stays unknown: "no trip
    // screen" let a declined card supersede the open trip and be booked.
    @Test fun `a screen never read since the reader started stays unknown however long it is watched`() {
        val host = "com.ubercab.driver"
        (0L..5_950L step 850).forEach { classifier.onFrame("mapa ilegible", null, false, host, it) }
        classifier.onFrame("", uberCard, true, host, 6_800)
        val trip = classifier.onFrame(acceptedScreen, null, false, host, 7_650) as LifecycleSignal.TripStateEntered
        assertNull(trip.tripScreenBeforeOffer)
    }

    // Codex finding 2: a recognised card the pipeline never publishes (no session) reaches the classifier as a card on
    // screen of unresolved identity. It freezes the screen under it at its first frame, and a trip screen after it
    // links no offer until a resolved card publishes. It emits nothing, so it makes no offer row.
    @Test fun `a card no frame publishes freezes the screen under it and links no offer`() {
        val host = "com.ubercab.driver"
        classifier.onFrame(acceptedScreen, null, false, host, 0)
        classifier.onFrame("mapa ilegible", null, false, host, 850)
        (1_700L..5_100L step 850).forEach { assertNull(classifier.onFrame("", null, true, host, it, identityUnresolved = true)) }
        val doubtful = classifier.onFrame(acceptedScreen, null, false, host, 5_950) as LifecycleSignal.TripStateEntered
        assertEquals(true, doubtful.tripScreenBeforeOffer)
        assertTrue(doubtful.offerIdentityUnresolved)
        assertTrue(classifier.onFrame("", uberCard, true, host, 6_800) is LifecycleSignal.OfferSeen)
        val resolved = classifier.onFrame(acceptedScreen, null, false, host, 7_650) as LifecycleSignal.TripStateEntered
        assertEquals(false, resolved.offerIdentityUnresolved)
    }

    // Codex finding 5: a repeated phase emits nothing, so a recognised online or trip screen read on and on sends a
    // shift heartbeat every 5 minutes (35 minutes at the lane's 0.85 s: 6 beats). Offline, unread or offer screens
    // never do, and a stretch with no frames sends none.
    @Test fun `a recognised online or trip screen read on and on beats the shift every 5 minutes`() {
        val host = "com.ubercab.driver"
        val minute = 60_000L
        fun signals(text: String, card: OfferCard? = null, until: Long = 35 * minute) = OcrLifecycleClassifier().let { c ->
            (0L..until step 850).mapNotNull { c.onFrame(text, card, card != null, host, it) }.drop(1)
        }
        for (text in listOf("Buscando viajes", "Viaje en curso | Finalizar viaje", acceptedScreen)) {
            val beats = signals(text)
            assertEquals(text, 6, beats.size)
            assertTrue(text, beats.all { it is LifecycleSignal.ShiftHeartbeat && it.packageName == host })
            assertTrue(text, beats.zipWithNext().all { (a, b) -> b.timestampMs - a.timestampMs in 5 * minute until 5 * minute + 850 })
        }
        for (text in listOf("Estás desconectado", "mapa ilegible")) assertEquals(text, emptyList<LifecycleSignal>(), signals(text))
        assertEquals(emptyList<LifecycleSignal>(), signals("", card = uberCard))
        // 20 minutes without frames send nothing; the first read back sends one beat, not a burst.
        val gap = OcrLifecycleClassifier()
        gap.onFrame("Buscando viajes", null, false, host, 0)
        assertTrue(gap.onFrame("Buscando viajes", null, false, host, 20 * minute) is LifecycleSignal.ShiftHeartbeat)
        assertNull(gap.onFrame("Buscando viajes", null, false, host, 20 * minute + 850))
    }

    // A wall clock that steps back is no watched time, never negative: it cannot stretch a trip screen read past 5 s.
    @Test fun `a wall clock stepping back adds no watched time`() {
        val host = "com.ubercab.driver"
        classifier.onFrame(acceptedScreen, null, false, host, 600_000)
        (0L..5_950L step 850).forEach { classifier.onFrame("mapa ilegible", null, false, host, it) }
        classifier.onFrame("", uberCard, true, host, 6_800)
        val trip = classifier.onFrame(acceptedScreen, null, false, host, 7_650) as LifecycleSignal.TripStateEntered
        assertEquals(false, trip.tripScreenBeforeOffer)
    }

    @Test fun `observed underway phase is distinct from accepted estimate`() {
        val accepted = frame(text = acceptedScreen, t = 1) as LifecycleSignal.TripStateEntered
        assertEquals(false, accepted.inProgress)
        val underway = frame(text = "Viaje en curso | Finalizar viaje", t = 2) as LifecycleSignal.TripStateEntered
        assertTrue(underway.inProgress)
        assertNull(frame(text = "Viaje en curso", t = 3))
    }

    @Test
    fun `onCaptureEnd before any offer emits nothing`() {
        assertNull(classifier.onCaptureEnd(1)) // no platform context → nothing to close
    }

    @Test
    fun `trip markers recognise the navigation screen and default to idle otherwise`() {
        val markers = OcrTripMarkers.DEFAULT
        assertTrue(markers.isTripLike("Finalizar viaje | 4.9 km"))
        assertTrue(markers.isTripLike("Iniciar viaje"))
        assertEquals(false, markers.isTripLike("Buscando viajes | Estás conectado"))
        assertEquals(false, markers.isTripLike("MXN96.17 | Aceptar | Viaje: 32 min (11.3 km)"))
    }

    @Test
    fun `the real DiDi offer-accepted to-pickup screen is recognised as a trip (B-084)`() {
        // The active to-pickup screen captured on-device 2026-06-15 (PII redacted): the old marker
        // set matched ZERO of these phrases, so accepted DiDi rides never opened a trip.
        val toPickup = "Viaje aceptado | Llegué por el pasajero | A ¡Vamos! | [PICKUP] | ★ 4.9 12 viajes | " +
            "6 min 1.9 km | Llega antes de la(s) 14:45 | La grabación iniciará al empezar el viaje | $7.02/km"
        assertTrue(OcrTripMarkers.DEFAULT.isTripLike(toPickup))
    }

    @Test
    fun `the cancel-reason dialog does NOT open a trip, even though it mentions trip words (B-084)`() {
        // The cancel-reason dialog (run 1, 2026-06-15) falsely matched "Punto de encuentro" + "viaje
        // en curso" and manufactured a bare zero-value trip. The exclusion guard must veto it.
        val cancelDialog = "¿Por qué cancelaste el viaje? | Por favor dinos por qué | " +
            "Punto de encuentro muy lejano | Tenía otro viaje en curso"
        assertEquals(false, OcrTripMarkers.DEFAULT.isTripLike(cancelDialog))
    }

    @Test
    fun `the real Uber offer-accepted to-pickup screen is recognised as a trip (B-084)`() {
        // The Uber accepted/to-pickup screen captured on-device 2026-06-18 (PII redacted). The DiDi
        // anchors never matched it, so accepted Uber rides opened an orphan bare trip (offerId null)
        // instead of linking the pending offer. "Agenda de viajes" now anchors it.
        val toPickup = "Agenda de viajes | Inicio UberX | [PASSENGER] | Destino UberX | [PASSENGER] | " +
            "Hoja de ruta"
        assertTrue(OcrTripMarkers.DEFAULT.isTripLike(toPickup))
    }

    // "Agenda de viajes" also heads Uber's idle home sheet: its 17 saved S25 frames (8 June clusters) show home chrome
    // and list no trip, and one of them, mid-scroll, shows none of DESCONECTARSE / Más tarde hoy / Ver tendencias de
    // ganancias. The header is the accepted screen only over its itinerary (one OCR block "Inicio Uber…" or "Destino
    // Uber…": the word "Inicio" is also a separate map/tab label) and never with home chrome.
    @Test fun `the Uber home sheet header is not an accepted screen`() {
        val markers = OcrTripMarkers.DEFAULT
        val sheets = listOf(
            "Agenda de viajes | Ver próximas promociones | Ver tiempo de conducción | Hoja de ruta | DESCONECTARSE",
            "Agenda de viajes | Ver próximas promociones | Ver tiempo de conducción | Hoja de ruta",
            "Agenda de viajes | Más tarde hoy | Ver tendencias de ganancias | Inicio UberX | Destino UberX",
            "Agenda de viajes | Inicio | UberX | Hoja de ruta",
        )
        for (sheet in sheets) {
            assertEquals(sheet, false, markers.isTripLike(sheet))
            assertEquals(sheet, OcrLifecycleTransition.UNKNOWN, markers.scopedTransition(sheet, sheet))
        }
        val accepted = "Agenda de viajes | Inicio UberX | [PASSENGER] | Destino UberX | [PASSENGER] | Hoja de ruta"
        assertEquals(OcrLifecycleTransition.ACCEPTED, markers.scopedTransition(accepted, ""))
    }

    @Test
    fun `the Uber cancel dialog does NOT open a trip, even though it hits trip markers (B-084)`() {
        // Captured on-device 2026-06-18. Both Uber cancel frames hit an existing trip marker — the
        // reason list via "iniciar el viaje" ("Iniciar viaje") and the confirm dialog via "CANCELAR
        // VIAJE" ("Cancelar viaje") — and manufactured a bare zero-value trip (trip 83). The veto
        // ("Acepté el viaje por error" / "Quieres cancelar este") must override both.
        val cancelReasonList = "¿Algo salió mal? Elige un problema a continuación: | " +
            "Acepté el viaje por error | Hay un problema con la ruta de inicio de viaje | " +
            "No vale la pena iniciar el viaje | Punto de partida inseguro | Problema con el vehículo"
        val cancelConfirm = "Acepté el viaje por error | ¿Quieres cancelar este viaje? | " +
            "CANCELAR VIAJE | CONTINUAR CON EL VIAJE"
        assertEquals(false, OcrTripMarkers.DEFAULT.isTripLike(cancelReasonList))
        assertEquals(false, OcrTripMarkers.DEFAULT.isTripLike(cancelConfirm))
    }
    @Test fun `unread frames and cancel confirmation dialog never finish a trip`() {
        frame(text = "Viaje en curso", t = 1)
        assertTrue(frame(text = "mapa ilegible", t = 2) is LifecycleSignal.ObservationLost)
        assertNull(frame(text = "¿Quieres cancelar este viaje? CANCELAR VIAJE", t = 3))
        assertTrue(frame(text = "Viaje cancelado", t = 4) is LifecycleSignal.TripCancelled)
    }

    @Test fun `same trip phase on a different host still emits its own transition`() {
        assertTrue(frame(text = "Viaje en curso", host = "com.ubercab.driver", t = 1) is LifecycleSignal.TripStateEntered)
        val next = frame(text = "Viaje en curso", host = "com.didiglobal.driver", t = 2)
        assertEquals("com.didiglobal.driver", (next as LifecycleSignal.TripStateEntered).packageName)
    }

}
