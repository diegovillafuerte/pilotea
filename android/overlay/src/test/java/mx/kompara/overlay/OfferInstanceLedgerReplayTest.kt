package mx.kompara.overlay

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mx.kompara.capture.OfferEvent
import mx.kompara.capture.OfferEventBus
import mx.kompara.capture.lifecycle.LifecycleSignal
import mx.kompara.capture.lifecycle.OcrLifecycleBus
import mx.kompara.capture.lifecycle.RollupTrigger
import mx.kompara.capture.lifecycle.TripLifecycleTracker
import mx.kompara.data.db.dao.*
import mx.kompara.data.db.entity.*
import mx.kompara.data.service.ErasedSince
import mx.kompara.data.service.HistoryErasures
import mx.kompara.data.service.ScreenRect
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessReducer
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.NetProfitEngine
import mx.kompara.metrics.OfferRecorder
import mx.kompara.ocr.OcrBlock
import mx.kompara.ocr.OcrBounds
import mx.kompara.ocr.OfferFramePipeline
import mx.kompara.parsers.model.HostRect
import mx.kompara.ui.components.ReglaBand
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Parser → shared buses → actual lifecycle/recorder with in-memory DAO rows. Addresses are fake. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfferInstanceLedgerReplayTest {
    private fun fixture(): List<OcrBlock> {
        val json = JSONArray(File("../ocr/src/test/resources/uber_priority_s25_2026_10_29.json").readText())
        return List(json.length()) { i ->
            val b = json.getJSONObject(i)
            OcrBlock(b.getString("text"), OcrBounds(b.getInt("left"), b.getInt("top"),
                b.getInt("right"), b.getInt("bottom")))
        }
    }

    /**
     * [reader]: the readiness the pipelines read under, for "Borrar datos del teléfono" ([erase]); none by default.
     * [history]: the reader's, which every writer of the ledger shares.
     */
    private class Replay(val reader: ReaderReadinessRepository? = null, history: HistoryErasures = HistoryErasures()) {
        var pipeline = OfferFramePipeline(reader)
        val offers = ReplayOfferDao()
        val trips = ReplayTripDao(offers)
        val shifts = ReplayShiftDao()
        val parsed = mutableListOf<OfferEvent.Parsed>()
        val signals = mutableListOf<LifecycleSignal>()
        val ledgerSnapshots = mutableListOf<List<OfferEntity>>()
        private val store = object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = error("No settings writes")
        }
        private val settings = SettingsRepository(store)
        val recorder = OfferRecorder(offers, CostProfileRepository(ReplayCostProfileDao()),
            settings, NetProfitEngine(), history)
        private val controller by lazy {
            val presentations = Proxy.newProxyInstance(OfferPresentationDao::class.java.classLoader,
                arrayOf(OfferPresentationDao::class.java)) { _, method, _ ->
                error("Evaluation must not record a presentation: ${method.name}")
            } as OfferPresentationDao
            OverlayController(recorder, settings, OverlayPrefs(store), PresentationRecorder(presentations),
                ReaderReadinessRepository(ApplicationProvider.getApplicationContext<Context>()))
        }
        suspend fun actualVerdict(event: OfferEvent.Parsed): VerdictChipState = suspendCoroutineUninterceptedOrReturn { continuation ->
            OverlayController::class.java.getDeclaredMethod("evaluate", OfferEvent.Parsed::class.java,
                Continuation::class.java).apply { isAccessible = true }.invoke(controller, event, continuation)
        }
        val tracker = TripLifecycleTracker(offers, trips, shifts, recorder, RollupTrigger {}, history = history)
        /** Codex final review, finding 1: while set, what the reader emits waits, as on a busy database. */
        var holding = false
        val heldParsed = mutableListOf<OfferEvent.Parsed>()
        val heldSignals = mutableListOf<LifecycleSignal>()
        val epochStart = System.currentTimeMillis()
        private var elapsedMs = 0L
        private var nextFrameMs = 0L
        suspend fun frame(blocks: List<OcrBlock>, atMs: Long = nextFrameMs,
            chip: ScreenRect? = ScreenRect(325, 242, 1040, 572),
            host: String? = "com.ubercab.driver") {
            require(atMs >= elapsedMs)
            ShadowSystemClock.advanceBy(Duration.ofMillis(atMs - elapsedMs))
            elapsedMs = atMs
            nextFrameMs = atMs + 300
            val before = signals.size
            val parsedBefore = parsed.size
            ScreenReaderState.setForegroundHost(host, SystemClock.elapsedRealtime())
            pipeline.processOwnedFrame(blocks, chip, null, capturedAtMs = epochStart + atMs,
                token = reader?.captureToken() ?: 0L, displayBounds = HostRect(0, 0, 1080, 2340), density = 3f)
            yield()
            if (holding) {
                heldParsed += parsed.drop(parsedBefore); heldSignals += signals.drop(before)
                return
            }
            // The overlay records every parsed event and the lifecycle independently records
            // OfferSeen signals. Both real consumers must converge on one durable session row.
            parsed.drop(parsedBefore).forEach { event ->
                recorder.record(requireNotNull(event.card.sessionId), requireNotNull(event.card.sessionStartedAt),
                    OfferMapping.toTripOffer(event.card), event.card.captureSource, event.card.surge, event.timestampMs,
                    event.erasures)
            }
            signals.drop(before).forEach { handle(it) }
            ledgerSnapshots += offers.all()
        }
        /** The driver leaves the host or locks the phone: capture ends, and its signal reaches the ledger as on the phone. */
        suspend fun leave(atMs: Long) {
            val before = signals.size
            pipeline.onCaptureEnd(epochStart + atMs)
            yield()
            signals.drop(before).forEach { handle(it) }
        }
        /** F2: the reader is switched off and on; the silent lane hands its held offer to the pipeline it builds next. */
        suspend fun restart(atMs: Long) {
            val held = pipeline.heldOffer()
            leave(atMs)
            pipeline = OfferFramePipeline(reader, resume = held)
        }
        /** A signal read before an erase and handled after it is refused, and the app's collector drops it; nothing else. */
        suspend fun handle(signal: LifecycleSignal) = try {
            tracker.handle(signal)
        } catch (refused: ErasedSince) {
            // dropped, as by the app's collector
        }
        /** "Borrar datos del teléfono" as LocalHistoryEraser does it: the reader forgets and the ledger is emptied. */
        suspend fun erase() {
            requireNotNull(reader).forgetHistory { offers.erase(); trips.erase(); shifts.erase() }
        }
    }

    private fun replay(reader: ReaderReadinessRepository? = null, history: HistoryErasures = HistoryErasures(),
        body: suspend Replay.() -> Unit): Replay = runBlocking {
        val replay = Replay(reader, history)
        val parsed = launch(Dispatchers.Unconfined) {
            OfferEventBus.events.collect { if (it is OfferEvent.Parsed) replay.parsed += it }
        }
        val lifecycle = launch(Dispatchers.Unconfined) {
            OcrLifecycleBus.signals.collect { replay.signals += it }
        }
        try { replay.body() } finally {
            parsed.cancelAndJoin(); lifecycle.cancelAndJoin()
            ScreenReaderState.setForegroundHost(null, SystemClock.elapsedRealtime())
        }
        replay
    }

    // B-084, S25 2026-06-18: only "Agenda de viajes" is an accepted-screen marker.
    // Coordinates are modeled for this regression, not measured from a retained screenshot.
    private fun s25AcceptedScreen(): List<OcrBlock> = listOf(
        OcrBlock("Agenda de viajes", OcrBounds(120, 140, 960, 220)),
        OcrBlock("Inicio UberX", OcrBounds(120, 800, 960, 880)),
        OcrBlock("Pasajero de prueba", OcrBounds(120, 900, 960, 980)),
        OcrBlock("Destino UberX", OcrBounds(120, 1100, 960, 1180)),
        OcrBlock("Pasajero de prueba", OcrBounds(120, 1200, 960, 1280)),
        OcrBlock("Hoja de ruta", OcrBounds(120, 1400, 960, 1480)),
    )

    /** The S25 home screen with its sheet collapsed and no idle label read: generic strings at the saved June frames' rounded positions. */
    private fun s25Home(): List<OcrBlock> = listOf(
        OcrBlock("Ver tiempo de conducción", OcrBounds(120, 1710, 960, 1750)),
        OcrBlock("Hoja de ruta", OcrBounds(120, 1900, 960, 1945)),
    )

    /**
     * Uber's idle home sheet, which shares the accepted screen's header (17 saved June frames, 8 clusters: all with home
     * chrome, none listing a trip). [scrolling]: the one frame, mid-scroll, with none of the three home-only strings.
     */
    private fun s25HomeSheet(scrolling: Boolean = false): List<OcrBlock> = if (scrolling) listOf(
        OcrBlock("Agenda de viajes", OcrBounds(120, 263, 960, 330)),
        OcrBlock("Ver próximas promociones", OcrBounds(120, 934, 960, 973)),
        OcrBlock("Ver tiempo de conducción", OcrBounds(120, 1162, 960, 1205)),
        OcrBlock("Hoja de ruta", OcrBounds(120, 1464, 960, 1511)),
    ) else listOf(
        OcrBlock("Agenda de viajes", OcrBounds(120, 195, 960, 262)),
        OcrBlock("Ver próximas promociones", OcrBounds(120, 860, 960, 899)),
        OcrBlock("Ver tiempo de conducción", OcrBounds(120, 1092, 960, 1131)),
        OcrBlock("Hoja de ruta", OcrBounds(120, 1387, 960, 1436)),
        OcrBlock("DESCONECTARSE", OcrBounds(120, 2076, 960, 2113)),
    )

    /** 0.2.15: another offer carries its own consistent TOTAL row ($147.46 over 7.0 km or 2.6 km). */
    private fun nextOffer(changedLegs: Boolean): List<OcrBlock> = fixture().map {
        it.copy(text = when (it.text) {
            "$79.45" -> "$147.46"
            "1 min (0.2 km)" -> if (changedLegs) "4 min (0.7 km)" else it.text
            "24 min (2.4 km)" -> if (changedLegs) "49 min (6.3 km)" else it.text
            "25 min • 2.6 km • $30.56/km est." ->
                if (changedLegs) "53 min • 7.0 km • $21.07/km est." else "25 min • 2.6 km • $56.72/km est."
            else -> it.text
        })
    }

    /** 0.2.15: a live fare revision of the same card keeps its TOTAL rate consistent ($99.45/2.6 km). */
    private fun revised(blocks: List<OcrBlock>) = blocks.map {
        when (it.text) {
            "$79.45" -> it.copy(text = "$99.45")
            "25 min • 2.6 km • $30.56/km est." -> it.copy(text = "25 min • 2.6 km • $38.25/km est.")
            else -> it
        }
    }

    @Test fun `S25 accepted header above former card resolves offer and opens one linked trip`() {
        val result = replay {
            frame(fixture(), 0)
            val original = offers.all().single()
            assertTrue("The modeled header is wholly above the observed card",
                s25AcceptedScreen().first().bounds.bottom < parsed.single().card.hostGeometry!!.offerCard.top)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            assertEquals(listOf(original.copy(accepted = true, outcome = "ACCEPTED",
                resolvedAt = original.seenAt + 300)), offers.all())
        }
        val offer = result.offers.all().single()
        val trip = result.trips.all().single()
        assertEquals(offer.id, trip.offerId)
        assertEquals("ACCEPTED_ESTIMATE", trip.lifecycle)
        assertEquals(79.45, trip.grossMxn!!, 0.001)
        assertEquals(offer.distanceKm, trip.distanceKm)
        assertEquals(offer.durationMin, trip.durationMin)
        assertEquals(1, result.signals.filterIsInstance<LifecycleSignal.TripStateEntered>().size)
        assertEquals(1, result.parsed.size)
    }

    private fun assertFreshOfferAfterS25Acceptance(changedLegs: Boolean) {
        val result = replay {
            frame(fixture(), 0)
            val original = offers.all().single()
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            val accepted = original.copy(accepted = true, outcome = "ACCEPTED", resolvedAt = original.seenAt + 300)
            repeat(5) { frame(nextOffer(changedLegs), 1200 + it * 900L) }
            val subsequent = parsed.drop(1)
            assertEquals("Every capture of the next offer parses", 5, subsequent.size)
            assertTrue("No capture of the next offer may reuse the accepted UUID",
                subsequent.all { it.card.sessionId != original.sessionId })
            assertEquals(1, subsequent.map { it.card.sessionId }.distinct().size)
            assertTrue("The first capture already has its own confirmed payment",
                subsequent.all { it.card.fare == 147.46 && it.card.paymentBasis == "DRIVER_PAYMENT" })
            assertEquals("The accepted row remains byte-for-byte unchanged by later offer captures",
                accepted, offers.all().first())
            assertTrue("Even transient ledger writes preserve the original economics and outcome",
                ledgerSnapshots.drop(3).all { it.first() == accepted })
            assertEquals(2, offers.all().size)
            val next = offers.all().last()
            assertEquals("PENDING", next.outcome)
            assertEquals(147.46, next.fareMxn!!, 0.001)
            assertEquals(original.seenAt + 1200, next.seenAt)
            assertEquals(if (changedLegs) 0.7 else 0.2, next.pickupKm!!, 0.001)
            assertEquals(if (changedLegs) 6.3 else 2.4, next.tripKm!!, 0.001)
            assertEquals(if (changedLegs) 4.0 else 1.0, next.pickupMin!!, 0.001)
            assertEquals(if (changedLegs) 49.0 else 24.0, next.tripMin!!, 0.001)
        }
        assertEquals(result.offers.all().first().id, result.trips.all().single().offerId)
        assertEquals(79.45, result.trips.all().single().grossMxn!!, 0.001)
    }

    @Test fun `S25 above-card acceptance then changed-leg offer gets fresh UUID and payment`() =
        assertFreshOfferAfterS25Acceptance(changedLegs = true)

    @Test fun `S25 above-card acceptance then identical-leg offer leaves accepted row untouched`() =
        assertFreshOfferAfterS25Acceptance(changedLegs = false)

    // A-02: offer A, then B's first frame (another trip leg), and the card is taken before B's second
    // frame. Which card was taken is not known: the trip carries no offer, never A's fare or km.
    @Test fun `accepting a replacement before its second frame books no offer`() {
        val result = replay {
            frame(fixture(), 0); frame(fixture(), 900)
            frame(nextOffer(changedLegs = true), 1800)
            frame(s25AcceptedScreen(), 2700)
            frame(s25AcceptedScreen(), 3600, chip = null)
        }
        val trip = result.trips.all().single()
        assertNull(trip.offerId); assertNull(trip.grossMxn); assertNull(trip.distanceKm)
        val a = result.offers.all().single()
        assertEquals("UNKNOWN", a.outcome)
        assertFalse(a.accepted)
    }

    // A-02, the other side: B's second frame confirmed it, so B is the card taken.
    @Test fun `accepting a confirmed replacement books the replacement`() {
        val result = replay {
            frame(fixture(), 0); frame(fixture(), 900)
            frame(nextOffer(changedLegs = true), 1800); frame(nextOffer(changedLegs = true), 2700)
            frame(s25AcceptedScreen(), 3600)
            frame(s25AcceptedScreen(), 4500, chip = null)
        }
        assertEquals(listOf("UNKNOWN", "ACCEPTED"), result.offers.all().map { it.outcome })
        val trip = result.trips.all().single()
        assertEquals(result.offers.all().last().id, trip.offerId)
        assertEquals(147.46, trip.grossMxn!!, 0.001)
    }

    // A-04 review: Uber's next request while trip A's screen is up. Declined, left to time out or taken, the
    // card leaves and A's screen comes back: the same frames. Nothing is booked for it (unconfirmed, never
    // invented money) and A stays open with its money. (This replay used to assert a second trip.)
    @Test fun `an offer over a trip screen that comes back is never booked`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            repeat(3) { frame(nextOffer(changedLegs = true), 60_000 + it * 900L) }
            frame(s25AcceptedScreen(), 63_000)
            frame(s25AcceptedScreen(), 63_900, chip = null)
            frame(emptyList(), 64_800, chip = null)
            frame(s25AcceptedScreen(), 65_700, chip = null)
        }
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertEquals("ACCEPTED_ESTIMATE", a.lifecycle)
        assertNull(a.endedAt)
    }

    // A-04: trip A's end went unseen (a screen no marker reads came after it). A card over that screen, then
    // an accepted screen: a new acceptance with its own trip; A keeps its money and gets no end time. The
    // reader watches that screen at its ~0.85 s captures for more than 5 s. (This replay used to show it in one
    // frame a minute before the card: time without frames is not watched, so A's screen would still stand.)
    @Test fun `an offer taken over a screen that is no trip screen is its own trip`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            repeat(8) { frame(listOf(OcrBlock("Resumen del día", OcrBounds(120, 140, 960, 220))), 1_853_700 + it * 850L, chip = null) }
            repeat(3) { frame(nextOffer(changedLegs = true), 1_860_000 + it * 900L) }
            frame(s25AcceptedScreen(), 1_863_000)
            frame(s25AcceptedScreen(), 1_863_900, chip = null)
        }
        assertEquals(listOf("ACCEPTED", "ACCEPTED"), result.offers.all().map { it.outcome })
        assertEquals(result.offers.all().map { it.id }, result.trips.all().map { it.offerId })
        assertEquals(listOf(79.45, 147.46), result.trips.all().map { it.grossMxn })
        assertEquals("END_UNOBSERVED", result.trips.all().first().lifecycle)
        assertNull(result.trips.all().first().endedAt)
    }

    // A-04 review: A's accepted header stays visible above a stacked card. One frame loses the card's
    // signature, so the header ends the card at once and the card comes back as a new session. Neither
    // that frame nor the driver's real choice books the card: A's screen was up before it.
    @Test fun `a stacked card under an accepted header with a one-frame dropout is never booked`() {
        val header = s25AcceptedScreen().first()
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            frame(listOf(header) + nextOffer(changedLegs = true), 60_000)
            frame(listOf(header) + nextOffer(changedLegs = true), 60_900)
            frame(s25AcceptedScreen(), 61_800)
            frame(listOf(header) + nextOffer(changedLegs = true), 62_700)
            frame(listOf(header) + nextOffer(changedLegs = true), 63_600)
            frame(s25AcceptedScreen(), 64_500)
            frame(s25AcceptedScreen(), 65_400, chip = null)
        }
        assertEquals(listOf("ACCEPTED", "UNKNOWN", "UNKNOWN"), result.offers.all().map { it.outcome })
        assertEquals(listOf(147.46, 147.46), result.offers.all().drop(1).map { it.fareMxn })
        assertTrue(result.offers.all().drop(1).none { it.accepted })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertNull(a.endedAt)
    }

    // A-09: offer A, then minutes in another app; back on Uber a different offer has the same trip leg.
    // Nobody looked in between, so it is a new offer with its own row, fare and time.
    @Test fun `a card after a long unobserved interval is a new offer even with the same trip leg`() {
        val result = replay {
            frame(fixture(), 0); frame(fixture(), 900)
            pipeline.onCaptureEnd(System.currentTimeMillis()); yield()
            frame(revised(fixture()), 180_000)
            assertEquals(99.45, parsed.last().card.fare!!, 0.001)
        }
        val (a, b) = result.offers.all()
        assertNotEquals(a.sessionId, b.sessionId)
        assertEquals(79.45, a.fareMxn!!, 0.001)
        assertEquals("UNKNOWN", a.outcome)
        assertEquals(99.45, b.fareMxn!!, 0.001)
        assertEquals(a.seenAt + 180_000, b.seenAt)
        assertEquals("PENDING", b.outcome)
    }

    // F2 (Android 16 emulator, 2026-12-17): the reader was switched off and on (23 s) with one card on screen. The new
    // pipeline minted a new session for it: Hoy listed the card twice, "Sin confirmar" and "Se fue sin tomar". The same
    // card read again right after the restart continues its session and its one row.
    @Test fun `the same card read right after a reader restart continues its row`() {
        val result = replay {
            frame(fixture(), 0); frame(fixture(), 900)
            restart(1_000)
            frame(fixture(), 23_900); frame(fixture(), 24_800)
            frame(listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030))), 25_700, chip = null)
        }
        val row = result.offers.all().single()
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals("NOT_TAKEN", row.outcome)
        assertEquals(79.45, row.fareMxn!!, 0.001)
        assertEquals(result.epochStart, row.seenAt)
        assertTrue(result.trips.all().isEmpty())
    }

    // F2's limits: a restart continues a card only when nothing could have changed. Past the window, with another fare on
    // the same trip leg, or after a frame that showed no card, the card read next is a new offer with its own row, as A-09
    // has it for any capture gap.
    @Test fun `after a reader restart a later, different or returning card is a new row`() {
        val idle = listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030)))
        val cases = mapOf<String, suspend Replay.() -> Unit>(
            "past the window" to { frame(fixture(), 31_000); frame(fixture(), 31_900) },
            "another fare" to { frame(revised(fixture()), 23_900); frame(revised(fixture()), 24_800) },
            "after a frame with no card" to { frame(emptyList(), 23_000, chip = null); frame(fixture(), 23_900); frame(fixture(), 24_800) },
        )
        for ((case, after) in cases) {
            val result = replay {
                frame(fixture(), 0); frame(fixture(), 900)
                restart(1_000)
                after()
                frame(idle, 40_000, chip = null)
            }
            assertEquals(case, 2, result.offers.all().size)
            assertEquals(case, 2, result.parsed.map { it.card.sessionId }.distinct().size)
            assertEquals(case, listOf("UNKNOWN", "NOT_TAKEN"), result.offers.all().map { it.outcome })
        }
    }

    // Codex final review, Part 2 finding 2: a driver switches the reader off and on in Android Settings. Settings comes
    // forward first, so the reader ends capture before it stops, and the hand-over was empty: the card had two rows
    // again. The offer held when capture ended now waits for the next reader, until a ride app's frame is read.
    @Test fun `a card left up while the reader is switched off and on in Settings keeps its one row`() {
        val result = replay {
            frame(fixture(), 0); frame(fixture(), 900)
            leave(1_500)
            restart(12_000)
            frame(fixture(), 23_900); frame(fixture(), 24_800)
            frame(listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030))), 25_700, chip = null)
        }
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        val row = result.offers.all().single()
        assertEquals("NOT_TAKEN", row.outcome)
        assertEquals(result.epochStart, row.seenAt)
    }

    // What waits across Settings expires as the direct hand-over does: past the 30 s window, on a card-free frame of the
    // ride app, or on another ride app's frame. The card read next is then a new row.
    @Test fun `the offer held across Settings expires on the window, a card-free frame or another ride app`() {
        val idle = listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030)))
        val cases = mapOf<String, suspend Replay.() -> Unit>(
            "past the window" to { restart(12_000); frame(fixture(), 31_000); frame(fixture(), 31_900) },
            "a card-free frame" to {
                frame(emptyList(), 5_000, chip = null); leave(6_000)
                restart(12_000); frame(fixture(), 23_900); frame(fixture(), 24_800)
            },
            "another ride app" to {
                frame(emptyList(), 5_000, chip = null, host = RealGeometryFixtures.DIDI); leave(6_000)
                restart(12_000); frame(fixture(), 23_900); frame(fixture(), 24_800)
            },
        )
        for ((case, after) in cases) {
            val result = replay {
                frame(fixture(), 0); frame(fixture(), 900)
                leave(1_500)
                after()
                frame(idle, 40_000, chip = null)
            }
            assertEquals(case, 2, result.offers.all().size)
            assertEquals(case, 2, result.parsed.map { it.card.sessionId }.distinct().size)
        }
    }

    // F2 must not book what a new row would not: card B over trip A's screen is continued across a restart, then
    // declined, and A's screen comes back. The restarted reader saw nothing under B, as on a new row: B is not booked.
    @Test fun `a card over a trip screen continued across a reader restart is still not booked`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            repeat(3) { frame(nextOffer(changedLegs = true), 60_000 + it * 900L) }
            restart(62_000)
            repeat(2) { frame(nextOffer(changedLegs = true), 70_000 + it * 900L) }
            frame(s25AcceptedScreen(), 72_000)
            frame(s25AcceptedScreen(), 72_900, chip = null)
        }
        assertEquals(2, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertNull(a.endedAt)
    }

    // Codex final review, Part 2 finding 1: DiDi's $61.20 card (0.6 km to the pickup, 5.1 km trip) is read and stored.
    // The reader restarts with the card up, and its first frame loses the pickup's decimal (6 km), the reading the burst
    // replay models. Fare and trip leg match, so the session continues; the fresh stabilizer took that one reading as the
    // pickup's first reveal and the row was revised to 6 km. The driver accepts at once: the trip booked 11.1 km, not 5.7.
    @Test fun `a single misread pickup right after a reader restart never revises the stored row`() {
        val didi = RealGeometryFixtures.DIDI
        val card = RealGeometryFixtures.didiNext()
        val lost = RealGeometryFixtures.retext(card, "3min (0.6km)" to "3min (6km)")
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val result = replay {
            repeat(3) { frame(card, it * 850L, chip = null, host = didi) }
            restart(2_000)
            frame(lost, 25_000, chip = null, host = didi)
            frame(accepted, 25_850, chip = null, host = didi)
            frame(accepted, 26_700, chip = null, host = didi)
        }
        assertTrue(result.parsed.joinToString { "${it.card.fare}/${it.card.pickupDistanceKm}" },
            result.parsed.none { it.card.fare != null && it.card.pickupDistanceKm == 6.0 })
        val row = result.offers.all().single()
        assertEquals("ACCEPTED", row.outcome)
        assertEquals(0.6, row.pickupKm!!, 0.001)
        assertEquals(5.7, row.distanceKm!!, 0.001)
        val trip = result.trips.all().single()
        assertEquals(row.id, trip.offerId)
        assertEquals(61.20, trip.grossMxn!!, 0.001)
        assertEquals(5.7, trip.distanceKm!!, 0.001)
    }

    // The same rule for every stored value: across a restart the held row is revised only as it would be over the same
    // pause without one. Two decimal-lost pickups 1.3 s after the last frame are outliers to the offer's recent readings
    // (the guard's 3 s window) with or without a restart; one misread fare or trip leg never revises the row either.
    @Test fun `a reader restart makes no revision of the stored row easier than the same pause without one`() {
        val didi = RealGeometryFixtures.DIDI
        val card = RealGeometryFixtures.didiNext()
        val lost = RealGeometryFixtures.retext(card, "3min (0.6km)" to "3min (6km)")
        val cases = mapOf(
            "two decimal-lost pickups" to listOf(lost, lost, card, card),
            "one misread fare" to listOf(RealGeometryFixtures.retext(card, "$61.20" to "$51.20"), card, card),
            "one misread trip leg" to listOf(RealGeometryFixtures.retext(card, "14min (5.1km)" to "14min (51km)"), card, card),
        )
        for (restart in listOf(false, true)) for ((case, after) in cases) {
            var restartedAt = 0
            val result = replay {
                repeat(3) { frame(card, it * 850L, chip = null, host = didi) }
                if (restart) restart(1_800) else leave(1_800)
                restartedAt = parsed.size
                after.forEachIndexed { i, blocks -> frame(blocks, 3_000 + i * 850L, chip = null, host = didi) }
            }
            val row = result.offers.all().first()
            val label = "restart=$restart $case: ${result.offers.all().map { "${it.fareMxn}/${it.pickupKm}+${it.tripKm}" }}"
            assertEquals(label, 61.20, row.fareMxn!!, 0.001)
            assertEquals(label, 0.6, row.pickupKm!!, 0.001)
            assertEquals(label, 5.1, row.tripKm!!, 0.001)
            if (!restart) continue
            // Codex final review, leftover B: the restarted reader's first frames were all outliers to the restored
            // readings (6, 6, then 0.6 twice against medians of 6), so it published nothing and the chip stayed away.
            // Its continued session now shows what was confirmed, with this frame's geometry.
            val shown = result.parsed.drop(restartedAt)
            assertTrue("$label: nothing published after the restart", shown.isNotEmpty())
            if (case == "two decimal-lost pickups") assertTrue(label, shown.all { it.card.sessionId == row.sessionId })
            shown.filter { it.card.sessionId == row.sessionId }.forEach {
                assertEquals(label, 61.20, it.card.fare!!, 0.001)
                assertEquals(label, 0.6, it.card.pickupDistanceKm!!, 0.001)
            }
        }
    }

    // Codex final review, finding 2: the accessibility service is rebound within a second or two while the screen-sharing
    // reader keeps running. The chip's window goes with the service; readiness drops, so the projection ends capture on its
    // pipeline and keeps it, with the session, its confirmed fare and pickup and its recent readings. The first frames back
    // lost the pickup's decimal (6 km), outliers to those readings, and were held as if the chip were still up: the card
    // had no chip until a frame was admitted. The next frame of the same card now shows what was confirmed.
    @Test fun `after a quick accessibility reconnect the next frame of the same card shows the confirmed verdict`() {
        val didi = RealGeometryFixtures.DIDI
        val card = RealGeometryFixtures.didiNext()
        val lost = RealGeometryFixtures.retext(card, "3min (0.6km)" to "3min (6km)")
        val history = HistoryErasures()
        val readiness = reader(history)
        var reconnectedAt = 0
        val result = replay(readiness, history) {
            repeat(3) { frame(card, it * 400L, chip = null, host = didi) }
            // The service unbinds: readiness drops and the projection's reader ends capture on the pipeline it keeps.
            readiness.disconnected(permission = true)
            leave(1_000)
            // It binds again and the retained projection still owns capture.
            readiness.bound()
            readiness.captureRunning(true)
            reconnectedAt = parsed.size
            listOf(lost, lost, card, card).forEachIndexed { i, blocks -> frame(blocks, 2_000 + i * 400L, chip = null, host = didi) }
        }
        val row = result.offers.all().single()
        assertEquals(61.20, row.fareMxn!!, 0.001)
        assertEquals(0.6, row.pickupKm!!, 0.001)
        assertEquals(5.1, row.tripKm!!, 0.001)
        val shown = result.parsed.drop(reconnectedAt)
        val first = shown.firstOrNull { it.timestampMs == result.epochStart + 2_000 }
        assertNotNull("The first frame back shows no chip", first)
        val label = shown.joinToString { "${it.card.sessionId?.takeLast(4)} ${it.card.fare}/${it.card.pickupDistanceKm}" }
        shown.forEach {
            assertEquals(label, row.sessionId, it.card.sessionId)
            assertEquals(label, 61.20, it.card.fare!!, 0.001)
            assertEquals(label, 0.6, it.card.pickupDistanceKm!!, 0.001)
        }
    }

    // Codex final review, leftover A:"Borrar datos del teléfono" with an offer held. The live session, a capture's end
    // and a stopped reader's hand-over all outlived the erase, so the card still up (or back within 30 s) was written
    // back with its old id, first-seen time and values. After the erase it is a new offer.
    @Test fun `an offer read before Borrar datos del telefono is never written back after it`() {
        val didi = RealGeometryFixtures.DIDI
        val card = RealGeometryFixtures.didiNext()
        val cases = mapOf<String, suspend Replay.() -> Unit>(
            "the live session" to { erase() },
            "a capture's end" to { leave(2_000); erase() },
            "a suspension handed to a restarted reader" to { leave(2_000); erase(); restart(3_000) },
            "a restart's hand-over" to { restart(2_000); erase() },
        )
        val written = cases.mapNotNull { (case, between) ->
            var erased = emptyList<String?>()
            val result = erasable {
                repeat(3) { frame(card, it * 850L, chip = null, host = didi) }
                erased = parsed.map { it.card.sessionId }.distinct()
                between()
                repeat(3) { frame(card, 10_000 + it * 850L, chip = null, host = didi) }
            }
            assertEquals(case, 1, erased.size)
            val rows = result.offers.all()
            val after = result.parsed.filter { it.timestampMs >= result.epochStart + 10_000 }
            // The card still up is one new offer: a new id, first seen after the erase, its own values.
            "$case: ${rows.map { "${it.sessionId?.takeLast(4)}@${it.seenAt - result.epochStart} ${it.fareMxn}" }}".takeUnless {
                rows.size == 1 && rows.single().sessionId !in erased && rows.single().seenAt >= result.epochStart + 10_000 &&
                    rows.single().fareMxn == 61.20 && after.isNotEmpty() && after.none { it.card.sessionId in erased }
            }
        }
        assertEquals("Written back after the erase", emptyList<String>(), written)
    }

    // Codex final review, finding 1: what the reader saw before "Borrar datos del teléfono" can still be on its way to the
    // ledger when the driver confirms it: an OfferSeen in the app's collector and a Parsed in the overlay's evaluation,
    // both waiting on a busy database. The erase ends first. Written after it, the erased offer came back with its old
    // session, first-seen time and values (and its shift); now none of it is written, and the chip still judges the card.
    @Test fun `an offer seen before Borrar datos and still on its way to the ledger is never written after it`() {
        val didi = RealGeometryFixtures.DIDI
        val card = RealGeometryFixtures.didiNext()
        var verdicts = emptyList<VerdictChipState>()
        val result = erasable {
            holding = true
            repeat(3) { frame(card, it * 850L, chip = null, host = didi) }
            holding = false
            erase()
            verdicts = heldParsed.map { actualVerdict(it) }
            tracker.collect(heldSignals.asFlow())
        }
        assertTrue("The reader saw the offer", result.heldParsed.isNotEmpty() &&
            result.heldSignals.any { it is LifecycleSignal.OfferSeen })
        assertEquals("No offer read before the erase is written after it", emptyList<OfferEntity>(), result.offers.all())
        assertEquals("Nor its shift", emptyList<ShiftEntity>(), result.shifts.all())
        assertEquals(emptyList<TripEntity>(), result.trips.all())
        assertTrue("The chip still judges the card, unsaved",
            verdicts.isNotEmpty() && verdicts.all { it.regla.band is ReglaBand.Rated })
    }

    /** A replay whose writers share its reader's erases. */
    private fun erasable(body: suspend Replay.() -> Unit): Replay {
        val history = HistoryErasures()
        return replay(reader(history), history, body)
    }

    /** A reader that may read both ride apps, as after the disclosure, the grant and a capture start. */
    private fun reader(history: HistoryErasures = HistoryErasures()) = ReaderReadinessRepository(object : ReaderMemoryStore {
        private var memory = ReaderMemory()
        override fun load() = memory
        override fun save(memory: ReaderMemory) { this.memory = memory }
    }, java.time.Clock.systemDefaultZone(), history).apply {
        disclosure(true)
        observeEnvironment(permission = true, batteryRestricted = false)
        supportedApps(ReaderReadinessReducer.apps)
        bound()
        captureRunning(true)
    }

    // These four to-pickup anchors are transcribed from the device capture in B-084, 2026-06-15.
    private fun didiOffer() = listOf(
        OcrBlock("DiDi", OcrBounds(96, 650, 400, 740)),
        OcrBlock("$79.45", OcrBounds(96, 770, 499, 897)),
        OcrBlock("1 min (0.2 km)", OcrBounds(190, 1420, 510, 1477)),
        OcrBlock("24 min (2.4 km)", OcrBounds(190, 1625, 541, 1682)),
        OcrBlock("Aceptar", OcrBounds(442, 1989, 640, 2046)),
    )

    private fun assertDocumentedDiDiAnchorAboveCard(anchor: String) {
        val result = replay {
            frame(didiOffer(), 0, host = "com.didiglobal.driver")
            val accepted = listOf(OcrBlock(anchor, OcrBounds(100, 140, 980, 220)))
            frame(accepted, 300, host = "com.didiglobal.driver")
            frame(accepted, 900, chip = null, host = "com.didiglobal.driver")
        }
        val offer = result.offers.all().single()
        assertEquals("ACCEPTED", offer.outcome)
        assertTrue(offer.accepted)
        assertEquals(offer.id, result.trips.all().single().offerId)
        assertEquals(79.45, result.trips.all().single().grossMxn!!, 0.001)
        assertEquals(1, result.signals.filterIsInstance<LifecycleSignal.TripStateEntered>().size)
    }

    @Test fun `documented Viaje aceptado above card accepts DiDi offer`() =
        assertDocumentedDiDiAnchorAboveCard("Viaje aceptado")

    @Test fun `documented Llegue por el pasajero above card accepts DiDi offer`() =
        assertDocumentedDiDiAnchorAboveCard("Llegué por el pasajero")

    @Test fun `documented recording navigation anchor above card accepts DiDi offer`() =
        assertDocumentedDiDiAnchorAboveCard("La grabación iniciará al empezar el viaje")

    @Test fun `documented Vamos anchor above card accepts DiDi offer`() =
        assertDocumentedDiDiAnchorAboveCard("¡Vamos!")

    // A-04 review, round 2: DiDi's to-pickup anchor sits at the bottom (y≈2035 on all 25 device frames), where the
    // next card slides up. One capture reads neither the anchor nor the card; then card B, which the driver
    // declines, and A's screen comes back. B is not booked and A stays open with its money.
    @Test fun `a DiDi card that slides up over the trip screen's bottom anchor is not booked when declined`() {
        val didi = "com.didiglobal.driver"
        val toPickup = listOf(OcrBlock("Calle de prueba", OcrBounds(200, 600, 700, 660)),
            OcrBlock("Llegué por el pasajero", OcrBounds(120, 1995, 960, 2075)))
        val next = didiOffer().map {
            when (it.text) {
                "$79.45" -> it.copy(text = "$147.46")
                "1 min (0.2 km)" -> it.copy(text = "4 min (0.7 km)")
                "24 min (2.4 km)" -> it.copy(text = "49 min (6.3 km)")
                else -> it
            }
        }
        val result = replay {
            frame(didiOffer(), 0, host = didi)
            frame(toPickup, 300, host = didi)
            frame(toPickup, 900, chip = null, host = didi)
            frame(toPickup, 59_200, chip = null, host = didi)
            frame(toPickup.take(1), 60_050, chip = null, host = didi)
            repeat(3) { frame(next, 60_900 + it * 850L, host = didi) }
            frame(toPickup, 63_450, chip = null, host = didi)
            frame(toPickup, 64_300, chip = null, host = didi)
        }
        assertEquals(listOf(79.45, 147.46), result.offers.all().map { it.fareMxn })
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertEquals("ACCEPTED_ESTIMATE", a.lifecycle)
        assertNull(a.endedAt)
    }

    /** DiDi card B on [didiOffer]'s layout; [trip] null: its trip row is not read (still sliding in, or unreadable). */
    private fun didiNext(trip: String? = "49 min (6.3 km)") = didiOffer().mapNotNull {
        when (it.text) {
            "$79.45" -> it.copy(text = "$147.46")
            "1 min (0.2 km)" -> it.copy(text = "4 min (0.7 km)")
            "24 min (2.4 km)" -> trip?.let { row -> it.copy(text = row) }
            else -> it
        }
    }

    // Codex finding 2: a recognised card that never gets a session (its route incomplete or withheld) still hides
    // which card is taken. The driver declines paid offer A; marker-free waiting frames end its session with A pending.
    // Card B, which the reader never resolves, is accepted 7.65 s after A: the trip links no offer, never A's fare.
    @Test fun `accepting a card the reader never resolved does not book the declined offer before it`() {
        val didi = "com.didiglobal.driver"
        val waiting = listOf(OcrBlock("Buscando", OcrBounds(120, 2150, 960, 2210)))
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val result = replay {
            frame(didiOffer(), 0, host = didi)
            repeat(4) { frame(waiting, 850 + it * 850L, chip = null, host = didi) }
            repeat(4) { frame(didiNext(trip = null), 4_250 + it * 850L, chip = null, host = didi) }
            frame(accepted, 7_650, chip = null, host = didi)
            frame(accepted, 8_500, chip = null, host = didi)
        }
        assertEquals(listOf(79.45), result.offers.all().map { it.fareMxn })
        assertEquals("UNKNOWN", result.offers.all().single().outcome)
        val trip = result.trips.all().single()
        assertNull(trip.offerId)
        assertNull(trip.grossMxn)
    }

    // Codex finding 2: trip A's to-pickup marker is read, two slide-in frames hide it, then three frames of card B
    // whose trip row is not read yet (no session) and B whole at 5.1 s. The screen under B is frozen at its first
    // recognised frame, when A's marker was read 2.55 s before: declined, A's screen comes back and B is not booked.
    @Test fun `a card recognised before it publishes keeps the trip screen under it`() {
        val didi = "com.didiglobal.driver"
        val toPickup = listOf(OcrBlock("Calle de prueba", OcrBounds(200, 600, 700, 660)),
            OcrBlock("Llegué por el pasajero", OcrBounds(120, 1995, 960, 2075)))
        val result = replay {
            frame(didiOffer(), 0, host = didi)
            frame(toPickup, 300, host = didi)
            frame(toPickup, 900, chip = null, host = didi)
            frame(toPickup, 59_200, chip = null, host = didi)
            repeat(2) { frame(toPickup.take(1), 60_050 + it * 850L, chip = null, host = didi) }
            repeat(3) { frame(didiNext(trip = null), 61_750 + it * 850L, host = didi) }
            repeat(2) { frame(didiNext(), 64_300 + it * 850L, host = didi) }
            frame(toPickup, 66_000, chip = null, host = didi)
            frame(toPickup, 66_850, chip = null, host = didi)
        }
        assertEquals(listOf(79.45, 147.46), result.offers.all().map { it.fareMxn })
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertNull(a.endedAt)
    }

    // A-04 review, round 2: trip A's screen, one unread frame, then the driver leaves Uber (capture ends). Minutes
    // later card B is the first frame back; declined, A's screen returns. The time away was not watched, so A's
    // screen is still what was under B: B is not booked.
    @Test fun `a card that is the first frame after capture ended is not booked over an open trip`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            frame(listOf(OcrBlock("Hoja de ruta", OcrBounds(120, 1400, 960, 1480))), 1_750, chip = null)
            pipeline.onCaptureEnd(System.currentTimeMillis()); yield()
            repeat(3) { frame(nextOffer(changedLegs = true), 180_000 + it * 850L) }
            frame(s25AcceptedScreen(), 182_550)
            frame(s25AcceptedScreen(), 183_400, chip = null)
        }
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertNull(a.endedAt)
    }

    // The reader restarts mid-trip (the lane builds a new pipeline) on a screen no marker reads, and watches it for more
    // than 5 s at its ~0.85 s captures. Nothing was read since the restart, so what is under card B stays unknown:
    // declined, A's screen comes back, B is not booked and A stays open with its money.
    @Test fun `a card after a reader restart mid-trip is not booked over the open trip`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            pipeline.onCaptureEnd(System.currentTimeMillis()); yield()
            pipeline = OfferFramePipeline()
            repeat(8) { frame(listOf(OcrBlock("Hoja de ruta", OcrBounds(120, 1400, 960, 1480))), 120_000 + it * 850L, chip = null) }
            repeat(3) { frame(nextOffer(changedLegs = true), 126_800 + it * 850L) }
            frame(s25AcceptedScreen(), 129_350)
            frame(s25AcceptedScreen(), 130_200, chip = null)
        }
        assertEquals(listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
        val a = result.trips.all().single()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertEquals("ACCEPTED_ESTIMATE", a.lifecycle)
        assertNull(a.endedAt)
    }

    // Codex reader 2, blocker 2, on recorded S25 cards: the driver declines A ($132.59, 18.5 km); three waiting captures
    // span 1.7 s, so A's session stays. Card B ($152.36 Más Rápido) comes with its trip row unread twice: the first frame
    // reads B's headline, which contradicts A; the second loses the headline's "$" too (its supplement line is no fare).
    // Neither frame, nor anything after them, shows A's payment, and the driver taking B books no offer: never A's.
    @Test fun `an incomplete replacement never brings back the declined offer's payment or link`() {
        val didi = RealGeometryFixtures.DIDI
        val waiting = listOf(OcrBlock("Buscando", OcrBounds(120, 2150, 960, 2210)))
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val b = RealGeometryFixtures.didiMasRapidoS25().filterNot { it.text == "54 min (13.1 km)" }
        val result = replay {
            repeat(3) { frame(RealGeometryFixtures.didi(), it * 850L, chip = null, host = didi) }
            assertEquals(132.59, parsed.last().card.fare!!, 0.001)
            repeat(3) { frame(waiting, 2_550 + it * 850L, chip = null, host = didi) }
            val before = parsed.size
            frame(b, 5_100, chip = null, host = didi)
            frame(RealGeometryFixtures.retext(b, "$152.36" to "152.36"), 5_950, chip = null, host = didi)
            assertEquals("B's frames publish", before + 2, parsed.size)
            assertTrue(parsed.drop(before).joinToString { "${it.card.fare}" }, parsed.drop(before).none { it.card.fare != null })
            frame(accepted, 6_800, chip = null, host = didi)
            frame(accepted, 7_650, chip = null, host = didi)
        }
        val a = result.offers.all().single()
        assertEquals(132.59, a.fareMxn!!, 0.001)
        assertEquals("UNKNOWN", a.outcome)
        val trip = result.trips.all().single()
        assertNull(trip.offerId)
        assertNull(trip.grossMxn)
    }

    // Codex reader 2, blocker 1: Monday's DiDi trip A is taken and its end goes unseen; the phone restarts overnight.
    // Tuesday: eight marker-free "Buscando" frames, three clean frames of offer B, "Viaje aceptado". B is taken in a new
    // shift: it books its own trip with its own fare, Monday's A keeps its money, and B's cancellation lands on B.
    @Test fun `after an overnight restart Monday's open trip takes neither Tuesday's acceptance nor its cancellation`() {
        val didi = "com.didiglobal.driver"
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val waiting = listOf(OcrBlock("Buscando", OcrBounds(120, 2150, 960, 2210)))
        val cancelled = listOf(OcrBlock("¿Por qué cancelaste el viaje?", OcrBounds(100, 140, 980, 220)),
            OcrBlock("Por favor dinos por qué", OcrBounds(100, 260, 980, 340)))
        val tuesday = 14 * 60 * 60_000L
        val result = replay {
            frame(didiOffer(), 0, host = didi)
            frame(accepted, 300, host = didi)
            frame(accepted, 900, chip = null, host = didi)
            pipeline.onCaptureEnd(System.currentTimeMillis()); yield()
            pipeline = OfferFramePipeline()
            repeat(8) { frame(waiting, tuesday + it * 850L, chip = null, host = didi) }
            repeat(3) { frame(didiNext(), tuesday + 6_800 + it * 850L, host = didi) }
            frame(accepted, tuesday + 9_350, host = didi)
            frame(accepted, tuesday + 10_200, chip = null, host = didi)
            assertEquals(listOf("ACCEPTED", "ACCEPTED"), offers.all().map { it.outcome })
            frame(cancelled, tuesday + 120_000, chip = null, host = didi)
            frame(cancelled, tuesday + 120_850, chip = null, host = didi)
        }
        val (a, b) = result.trips.all()
        assertEquals(result.offers.all().first().id, a.offerId)
        assertEquals(79.45, a.grossMxn!!, 0.001)
        assertEquals("END_UNOBSERVED", a.lifecycle)
        assertNull(a.endedAt)
        assertEquals(result.offers.all().last().id, b.offerId)
        assertEquals(147.46, b.grossMxn!!, 0.001)
        assertEquals("CANCELLED", b.lifecycle)
        assertEquals(listOf("ACCEPTED", "CANCELLED"), result.offers.all().map { it.outcome })
    }

    /** Two June S25 "Pon Tu Precio" carousel frames (DidiOcrParserTest), geometry and amounts verbatim, other text left out. */
    private fun carouselA() = listOf(OcrBlock("on Tu Precio", OcrBounds(13, 639, 280, 691)),
        OcrBlock("216.85 1.6x", OcrBounds(27, 781, 627, 881)), OcrBlock("10min (997m)", OcrBounds(1, 1335, 323, 1392)),
        OcrBlock("47min (8.4km)", OcrBounds(1, 1547, 341, 1602)), OcrBlock("Aceptar \$216.85", OcrBounds(198, 1821, 587, 1879)),
        OcrBlock("23.85 \$229.85 \$236.84", OcrBounds(13, 1994, 649, 2048)), OcrBlock("\$98.46", OcrBounds(733, 621, 1008, 689)),
        OcrBlock("Pon Tu Precio", OcrBounds(745, 1659, 974, 1686)), OcrBlock("\$190.67", OcrBounds(731, 1761, 1040, 1828)))
    private fun carouselB() = listOf(OcrBlock("Tu Precio", OcrBounds(13, 644, 212, 685)),
        OcrBlock("90.67", OcrBounds(34, 781, 338, 881)), OcrBlock("in (973m)", OcrBounds(11, 1334, 228, 1391)),
        OcrBlock("min (12.7km)", OcrBounds(0, 1548, 290, 1602)), OcrBlock("Aceptar \$190", OcrBounds(129, 1827, 438, 1877)),
        OcrBlock("\$98.46 Ox1.6", OcrBounds(527, 621, 971, 687)))

    // Codex 3, finding 3, on the recorded carousel frames: the driver reads A ($216.85, 47 min, 8.4 km), swipes to B and
    // takes it before a clean capture. B's first capture withholds its fare but reads its trip distance, 12.7 km: the
    // first readable trip component that contradicts A vetoes A's link at once. The trip books no offer, never A's.
    @Test fun `the first readable trip component of another card vetoes the held offer's acceptance`() {
        val didi = "com.didiglobal.driver"
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val result = replay {
            repeat(3) { frame(carouselA(), it * 850L, chip = null, host = didi) }
            assertEquals(216.85, parsed.last().card.fare!!, 0.001)
            frame(carouselB(), 2_550, chip = null, host = didi)
            frame(accepted, 3_400, chip = null, host = didi)
            frame(accepted, 4_250, chip = null, host = didi)
        }
        val a = result.offers.all().single()
        assertEquals(216.85, a.fareMxn!!, 0.001)
        assertEquals("UNKNOWN", a.outcome)
        val trip = result.trips.all().single()
        assertNull(trip.offerId)
        assertNull(trip.grossMxn)
    }

    // Codex 4, finding A, on the same carousel frames: the driver swipes to B (12.7 km read, the veto set) and back to A,
    // whose next capture reads it completely and right: $216.85 and both legs. Its button sits where A's always did; it
    // moved only against B's frame. That movement is its only doubt, so the veto clears and taking A books $216.85.
    // A return frame that reads another pickup does not match the held card: the veto stays and the trip books no offer.
    @Test fun `a complete reading of the held card after a swipe back clears the veto set by the other card`() {
        val didi = "com.didiglobal.driver"
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        for (back in listOf(carouselA(), RealGeometryFixtures.retext(carouselA(), "10min (997m)" to "11min (997m)"))) {
            val result = replay {
                repeat(3) { frame(carouselA(), it * 850L, chip = null, host = didi) }
                frame(carouselB(), 2_550, chip = null, host = didi)
                frame(back, 3_400, chip = null, host = didi)
                frame(accepted, 4_250, chip = null, host = didi)
                frame(accepted, 5_100, chip = null, host = didi)
            }
            val a = result.offers.all().single()
            val trip = result.trips.all().single()
            if (back == carouselA()) {
                assertEquals("ACCEPTED", a.outcome)
                assertEquals(a.id, trip.offerId)
                assertEquals(216.85, trip.grossMxn!!, 0.001)
            } else {
                assertEquals("UNKNOWN", a.outcome)
                assertNull(trip.offerId)
                assertNull(trip.grossMxn)
            }
        }
    }

    // Codex 3, finding 4: the recorded $109 UberX Exclusivo card. One capture reads the pickup "h4 min" (unread) and the
    // trip "7 min (7.8 km)": another trip, so the held card is contradicted. The next captures read every number right
    // and pass the card's arithmetic, but their heading says "UberX" without "Exclusivo". The only doubt left is that
    // optional label and nothing points to another card: the payment comes back and the driver's acceptance books $109.
    @Test fun `a recovered card whose only doubt is a lost optional label gets its payment and acceptance back`() {
        val card = RealGeometryFixtures.uberWholePeso()
        val damaged = RealGeometryFixtures.retext(card, "4 min (0.8 km)" to "h4 min (0.8 km)", "47 min (7.8 km)" to "7 min (7.8 km)")
        val recovered = RealGeometryFixtures.retext(card, "2 UberX Exclusivo" to "UberX")
        val result = replay {
            repeat(2) { frame(card, it * 850L, chip = null) }
            frame(damaged, 1_700, chip = null)
            assertNull(parsed.last().card.fare)
            repeat(2) { frame(recovered, 2_550 + it * 850L, chip = null) }
            assertEquals(listOf(109.0, 109.0), parsed.takeLast(2).map { it.card.fare })
            frame(s25AcceptedScreen(), 4_250, chip = null)
            frame(s25AcceptedScreen(), 5_100, chip = null)
        }
        val offer = result.offers.all().single()
        assertEquals("ACCEPTED", offer.outcome)
        val trip = result.trips.all().single()
        assertEquals(offer.id, trip.offerId)
        assertEquals(109.0, trip.grossMxn!!, 0.001)
    }

    // Codex 3, finding 1: DiDi trip A is taken and its trip screen read; the driver leaves for navigation and finishes A
    // unseen. The reader survives the break, or restarts. Back on DiDi: two "Buscando" captures, three clean frames of B,
    // then a trip screen. A break of the shift's inactivity gap began a new shift, which retired A: the screen read before
    // it no longer speaks for B, which books its own trip and fare. A break just under the gap continues the shift and A's
    // trip: a card over A's own screen that comes back is not booked.
    @Test fun `a trip screen read before the current shift never keeps a card from its acceptance`() {
        val didi = "com.didiglobal.driver"
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val waiting = listOf(OcrBlock("Buscando", OcrBounds(120, 2150, 960, 2210)))
        for (restart in listOf(false, true)) for (gap in listOf(ShiftEntity.INACTIVITY_GAP_MS - 1, ShiftEntity.INACTIVITY_GAP_MS)) {
            val result = replay {
                frame(didiOffer(), 0, host = didi)
                frame(accepted, 300, host = didi)
                frame(accepted, 900, chip = null, host = didi)
                leave(1_000)
                if (restart) pipeline = OfferFramePipeline()
                val back = 1_000 + gap
                repeat(2) { frame(waiting, back + it * 850L, chip = null, host = didi) }
                repeat(3) { frame(didiNext(), back + 1_700 + it * 850L, host = didi) }
                frame(accepted, back + 4_250, host = didi)
                frame(accepted, back + 5_100, chip = null, host = didi)
            }
            val label = "restart=$restart gap=$gap"
            val a = result.trips.all().first()
            assertEquals(label, result.offers.all().first().id, a.offerId)
            assertEquals(label, 79.45, a.grossMxn!!, 0.001)
            assertNull(label, a.endedAt)
            if (gap < ShiftEntity.INACTIVITY_GAP_MS) {
                assertEquals(label, listOf("ACCEPTED", "UNKNOWN"), result.offers.all().map { it.outcome })
                assertEquals(label, 1, result.trips.all().size)
                assertEquals(label, "ACCEPTED_ESTIMATE", a.lifecycle)
            } else {
                assertEquals(label, listOf("ACCEPTED", "ACCEPTED"), result.offers.all().map { it.outcome })
                assertEquals(label, "END_UNOBSERVED", a.lifecycle)
                val b = result.trips.all().last()
                assertEquals(label, result.offers.all().last().id, b.offerId)
                assertEquals(label, 147.46, b.grossMxn!!, 0.001)
            }
        }
    }

    // Codex 3, finding 2: an older build (0.2.x, 0.3.0) began Tuesday's shift on Uber's idle screen and left Monday's DiDi
    // trip A open: it began shifts without retiring other apps' trips. The update resumes within that shift: eight
    // "Buscando" frames, three clean frames of B, "Viaje aceptado", later B's cancellation. A, with its shift or with none
    // (a row from before trips carried one), takes none of it and keeps its money; B books its own trip and fare.
    @Test fun `a trip an older build left open before the shift it began takes neither the acceptance nor the cancellation`() {
        val didi = "com.didiglobal.driver"
        val accepted = listOf(OcrBlock("Viaje aceptado", OcrBounds(100, 140, 980, 220)))
        val waiting = listOf(OcrBlock("Buscando", OcrBounds(120, 2150, 960, 2210)))
        val cancelled = listOf(OcrBlock("¿Por qué cancelaste el viaje?", OcrBounds(100, 140, 980, 220)),
            OcrBlock("Por favor dinos por qué", OcrBounds(100, 260, 980, 340)))
        for (shiftless in listOf(false, true)) {
            val result = replay {
                val monday = epochStart - 14 * 60 * 60_000L
                val mondayShift = shifts.insert(ShiftEntity(startedAt = monday, lastEventAt = monday + 3_000, endedAt = monday + 3_000))
                shifts.insert(ShiftEntity(startedAt = epochStart - 10 * 60_000L))
                val a = offers.insert(OfferEntity(seenAt = monday, platform = "DIDI", fareMxn = 79.45, distanceKm = 2.4,
                    durationMin = 24.0, accepted = true, outcome = "ACCEPTED", resolvedAt = monday + 3_000, shiftId = mondayShift))
                trips.insert(TripEntity(offerId = a, shiftId = mondayShift.takeUnless { shiftless }, startedAt = monday + 3_000,
                    platform = "DIDI", grossMxn = 79.45, distanceKm = 2.4, durationMin = 24.0, lifecycle = "ACCEPTED_ESTIMATE"))
                repeat(8) { frame(waiting, it * 850L, chip = null, host = didi) }
                repeat(3) { frame(didiNext(), 6_800 + it * 850L, host = didi) }
                frame(accepted, 9_350, host = didi)
                frame(accepted, 10_200, chip = null, host = didi)
                frame(cancelled, 120_000, chip = null, host = didi)
                frame(cancelled, 120_850, chip = null, host = didi)
            }
            assertEquals("shiftless=$shiftless", 2, result.trips.all().size)
            val (a, b) = result.trips.all()
            assertEquals(79.45, a.grossMxn!!, 0.001)
            assertEquals("END_UNOBSERVED", a.lifecycle)
            assertNull(a.endedAt)
            assertEquals(result.offers.all().last().id, b.offerId)
            assertEquals(147.46, b.grossMxn!!, 0.001)
            assertEquals("CANCELLED", b.lifecycle)
            assertEquals(listOf("ACCEPTED", "CANCELLED"), result.offers.all().map { it.outcome })
        }
    }

    // The card leaves onto the home screen (its idle label unread) and the driver opens the home sheet, whose header
    // is the accepted screen's. The offer is not taken: no trip, the offer stays unconfirmed. The real accepted screen
    // after the same frames (the header over its itinerary) still books it.
    @Test fun `an offer that leaves before the driver opens the home sheet is not booked`() {
        for (sheet in listOf(s25HomeSheet(), s25HomeSheet(scrolling = true))) {
            val result = replay {
                frame(fixture(), 0)
                frame(s25Home(), 850, chip = null)
                frame(sheet, 1_700, chip = null)
                frame(sheet, 2_550, chip = null)
            }
            assertTrue(result.trips.all().isEmpty())
            assertEquals(listOf("PENDING"), result.offers.all().map { it.outcome })
            assertTrue(result.signals.none { it is LifecycleSignal.TripStateEntered })
        }
        val result = replay {
            frame(fixture(), 0)
            frame(s25Home(), 850, chip = null)
            frame(s25AcceptedScreen(), 1_700, chip = null)
            frame(s25AcceptedScreen(), 2_550, chip = null)
        }
        assertEquals(listOf("ACCEPTED"), result.offers.all().map { it.outcome })
        val trip = result.trips.all().single()
        assertEquals(result.offers.all().single().id, trip.offerId)
        assertEquals(79.45, trip.grossMxn!!, 0.001)
    }

    // Nor does the home sheet end or alter an open trip. Trip A's end went unseen; the home screen is watched more than
    // 5 s, card B leaves onto it and the driver opens the sheet: B is not booked and A is untouched.
    @Test fun `the home sheet neither books a card nor ends the open trip`() {
        val result = replay {
            frame(fixture(), 0)
            frame(s25AcceptedScreen(), 300)
            frame(s25AcceptedScreen(), 900, chip = null)
            val a = trips.all().single()
            repeat(8) { frame(s25Home(), 53_000 + it * 850L, chip = null) }
            repeat(3) { frame(nextOffer(changedLegs = true), 60_000 + it * 850L) }
            frame(s25Home(), 62_550, chip = null)
            frame(s25HomeSheet(), 63_400, chip = null)
            frame(s25HomeSheet(), 64_250, chip = null)
            assertEquals(a, trips.all().single())
        }
        assertEquals(listOf("ACCEPTED", "PENDING"), result.offers.all().map { it.outcome })
    }

    // Codex finding 5: the driver waits 35 minutes on Uber's recognised searching screen, read every ~0.85 s, then gets
    // an offer. A repeated phase emits nothing, so the shift used to stop at the first idle read and the offer opened a
    // new shift, dropping the wait. The wait stays in the shift. An offline screen or another app in front adds none.
    @Test fun `waiting on the recognised searching screen stays in the shift`() {
        val minute = 60_000L
        val searching = listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030)))
        val waited = replay {
            (0L until 35 * minute step 850).forEach { frame(searching, it, chip = null) }
            frame(fixture(), 35 * minute)
        }
        val shift = waited.shifts.all().single()
        assertNull(shift.endedAt)
        assertEquals(35 * minute, shift.lastEventAt - shift.startedAt)

        val offline = listOf(OcrBlock("Estás desconectado", OcrBounds(240, 1940, 840, 2030)))
        val stopped = replay {
            (0L until 10 * minute step 850).forEach { frame(searching, it, chip = null) }
            (10 * minute until 25 * minute step 850).forEach { frame(offline, it, chip = null) }
            (25 * minute until 40 * minute step 850).forEach { frame(searching, it, chip = null, host = null) }
        }
        assertTrue("Offline or away adds no shift time", stopped.shifts.all().single().let { it.lastEventAt - it.startedAt } <= 10 * minute)
        assertTrue(stopped.trips.all().isEmpty())
        assertTrue(stopped.offers.all().isEmpty())
    }

    @Test fun `documented cancellation above card retires pending without a phantom trip or inherited offer`() {
        val cancelled = listOf(
            OcrBlock("¿Por qué cancelaste el viaje?", OcrBounds(100, 140, 980, 220)),
            OcrBlock("Por favor dinos por qué", OcrBounds(100, 260, 980, 340)),
            OcrBlock("Punto de encuentro muy lejano", OcrBounds(100, 900, 980, 980)),
            OcrBlock("Tenía otro viaje en curso", OcrBounds(100, 1100, 980, 1180)),
        )
        val result = replay {
            frame(didiOffer(), 0, host = "com.didiglobal.driver")
            val original = offers.all().single()
            frame(cancelled, 300, host = "com.didiglobal.driver")
            frame(cancelled, 900, chip = null, host = "com.didiglobal.driver")
            assertEquals("UNKNOWN", offers.all().single().outcome)
            assertTrue(trips.all().isEmpty())
            val resolved = offers.all().single()
            frame(didiOffer().map { if (it.text == "$79.45") it.copy(text = "$147.46") else it },
                1200, host = "com.didiglobal.driver")
            assertEquals(2, offers.all().size)
            assertEquals(resolved, offers.all().first())
            assertNotEquals(original.sessionId, offers.all().last().sessionId)
            assertEquals(147.46, offers.all().last().fareMxn!!, 0.001)
            assertEquals("PENDING", offers.all().last().outcome)
        }
        assertTrue(result.trips.all().isEmpty())
        assertTrue(result.signals.none { it is LifecycleSignal.TripStateEntered })
    }

    @Test fun `decline X or timeout pixel idle resolves before fresh offer with its own payment`() {
        // These endings share the observed return-to-idle screen; no host action is synthesized.
        // Baseline control: this in-card idle path was already correct in 1301a3f.
        for (changedLegs in listOf(false, true)) replay {
            frame(fixture(), 0)
            val original = offers.all().single()
            frame(listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030))), 300, chip = null)
            val declined = original.copy(outcome = "NOT_TAKEN", resolvedAt = original.seenAt + 300)
            assertEquals(listOf(declined), offers.all())
            frame(nextOffer(changedLegs), 900)
            assertEquals(2, offers.all().size)
            assertEquals(declined, offers.all().first())
            assertNotEquals(original.sessionId, parsed.last().card.sessionId)
            assertEquals(147.46, parsed.last().card.fare!!, 0.001)
            assertEquals(147.46, offers.all().last().fareMxn!!, 0.001)
            assertEquals("PENDING", offers.all().last().outcome)
            assertTrue(trips.all().isEmpty())
        }
    }

    @Test fun `review action jitter cannot reset first payment allowance or create ledger rows`() {
        val full = fixture()
        // 0.2.15: the isolated misread frame lost its TOTAL row (with it, it is contradictory).
        val jitteredMisread = full.map {
            when (it.text) {
                "$79.45" -> it.copy(text = "$99.45")
                "Aceptar" -> it.copy(bounds = it.bounds.copy(top = it.bounds.top + 30, bottom = it.bounds.bottom + 30))
                else -> it
            }
        }.let(RealGeometryFixtures::withoutTotal)
        val result = replay {
            frame(full, 0); frame(full, 900); frame(jitteredMisread, 1800); frame(full, 2700)
        }
        assertEquals("Every frame parses, including the plausible isolated fare error", 4, result.parsed.size)
        assertEquals("A single moving action origin is uncertainty, not replacement", 1,
            result.parsed.map { it.card.sessionId }.distinct().size)
        assertTrue("The unconfirmed 99.45 must never be shown", result.parsed.all { it.card.fare == 79.45 })
        assertEquals(1, result.offers.all().size)
        assertTrue("The unconfirmed fare must never enter even a transient DAO snapshot",
            result.ledgerSnapshots.all { it.single().fareMxn == 79.45 })
    }

    // Round 2 (Codex F4): the TOTAL-bearing twin of the jitter test above. The misread keeps its TOTAL
    // row, so it is CONTRADICTORY: it publishes Sin lectura in the same session and votes nothing. Its
    // latch holds through the next frame (the action slides back 30 px: uncertain) and clears on the
    // first steady consistent frame.
    @Test fun `modern twin - a contradictory fare with action jitter publishes Sin lectura and never a row change`() {
        val full = fixture()
        val jitteredContradiction = full.map {
            when (it.text) {
                "$79.45" -> it.copy(text = "$99.45")
                "Aceptar" -> it.copy(bounds = it.bounds.copy(top = it.bounds.top + 30, bottom = it.bounds.bottom + 30))
                else -> it
            }
        }
        val result = replay {
            frame(full, 0); frame(full, 900); frame(jitteredContradiction, 1800); frame(full, 2700); frame(full, 3600)
        }
        assertEquals("Every frame publishes, the contradiction as Sin lectura", 5, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(listOf(79.45, 79.45, null, null, 79.45), result.parsed.map { it.card.fare })
        assertEquals(1, result.offers.all().size)
        assertTrue("The contradiction never enters even a transient DAO snapshot",
            result.ledgerSnapshots.all { it.single().fareMxn == 79.45 })
    }

    @Test fun `review continuous thirty pixel slide is one durable session`() {
        val full = fixture()
        val result = replay {
            for (index in 0..4) {
                val shifted = full.map {
                    if (it.bounds.top < 650) it else it.copy(bounds = it.bounds.copy(
                        top = it.bounds.top + 30 * index, bottom = it.bounds.bottom + 30 * index))
                }
                frame(shifted, index * 900L)
            }
        }
        assertEquals(5, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(1, result.offers.all().size)
        assertTrue(result.parsed.all { it.card.fare == 79.45 })
    }

    @Test fun `review missing surge label preserves independent exclusive evidence and ledger session`() {
        val full = fixture()
        val surge = full + OcrBlock("Tarifa dinámica", OcrBounds(96, 1220, 550, 1280))
        val result = replay { frame(surge, 0); frame(surge, 900); frame(full, 1800); frame(surge, 2700) }
        assertEquals(4, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(1, result.offers.all().size)
        assertTrue(result.parsed.all { it.card.fare == 79.45 })
    }

    @Test fun `review empty and own UI dropouts at silent lane cadence never duplicate a steady offer`() {
        val full = fixture()
        val ownUi = full + OcrBlock("Comparar Ajustes", OcrBounds(0, 2200, 1080, 2280))
        val result = replay {
            frame(full, 0); frame(emptyList(), 900); frame(full, 1800); frame(ownUi, 2700); frame(full, 3600)
        }
        assertEquals(3, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(1, result.offers.all().size)
        assertEquals("PENDING", result.offers.all().single().outcome)
        assertTrue(result.ledgerSnapshots.all { it.single().fareMxn == 79.45 })
        assertEquals(1, result.signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
    }

    @Test fun `review masked Uber heading cannot create a DiDi phantom or persist a rate as payment`() {
        val full = fixture()
        val grown = full.map {
            if (it.bounds.top >= 650 && it.text != "Aceptar") it.copy(bounds = it.bounds.copy(
                top = it.bounds.top - 250, bottom = it.bounds.bottom - 250)) else it
        }
        val result = replay {
            frame(full, 0)
            frame(grown, 900, chip = ScreenRect(324, 221, 1044, 557))
            frame(grown, 1800, chip = ScreenRect(324, 221, 1044, 557))
            frame(grown, 2700, chip = null)
        }
        assertEquals(1, result.offers.all().size)
        assertEquals("UBER", result.offers.all().single().platform)
        assertEquals(79.45, result.offers.all().single().fareMxn!!, 0.001)
        assertTrue(result.parsed.all { it.card.platform == "com.ubercab.driver" && it.card.fare == 79.45 })
        assertTrue(result.ledgerSnapshots.all { it.single().platform == "UBER" && it.single().fareMxn == 79.45 })
    }

    // 0.2.14: main's rule is back: a different trip leg on two consecutive frames is a new offer
    // (back-to-back Radar cards differ only in route). Countdown text and one isolated route
    // misread still cannot replace.
    @Test fun `countdown and isolated route changes cannot manufacture replacement evidence`() {
        val full = fixture()
        // 0.2.15 (round 2): the isolated misread keeps the card's TOTAL row, which it contradicts
        // (1+25 ≠ 25 min, 0.2+2.5 ≠ 2.6 km); the later genuine card carries its own consistent TOTAL.
        val isolatedMisread = full.map { if (it.text == "24 min (2.4 km)") it.copy(text = "25 min (2.5 km)") else it }
        val changedRoute = isolatedMisread.map {
            if (it.text == "25 min • 2.6 km • $30.56/km est.") it.copy(text = "26 min • 2.7 km • $29.43/km est.") else it
        }
        val result = replay {
            for (seconds in 8 downTo 0) {
                frame(full + OcrBlock("${seconds}s", OcrBounds(700, 1990, 780, 2040)), (8 - seconds) * 900L)
            }
            frame(isolatedMisread, 8100)
            frame(full, 9000)
            assertEquals(1, parsed.map { it.card.sessionId }.distinct().size)
            assertNull("The isolated misread shows no payment", parsed[9].card.fare)
            assertTrue(ledgerSnapshots.all { it.single().fareMxn == 79.45 && it.single().tripKm == 2.4 })
            frame(changedRoute, 9900)
            frame(changedRoute, 10800)
        }
        assertEquals(13, result.parsed.size)
        assertEquals(2, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(2, result.offers.all().size)
        assertEquals(2.4, result.offers.all().first().tripKm!!, 0.0)
        assertEquals(2.5, result.offers.all().last().tripKm!!, 0.0)
        assertTrue(result.offers.all().all { it.fareMxn == 79.45 })
    }

    @Test fun `a dropout breaks revision agreement without dropping the confirmed session payment`() {
        val full = fixture()
        val candidate = revised(full)
        val result = replay {
            frame(full, 0)
            frame(candidate, 900)
            frame(emptyList(), 1800)
            frame(candidate, 2700)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            frame(candidate, 3600)
            assertEquals(99.45, parsed.last().card.fare!!, 0.001)
        }
        assertEquals(1, result.offers.all().size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(99.45, result.offers.all().single().fareMxn!!, 0.001)
        assertEquals(2, result.signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
    }

    @Test fun `identical next offer after corroborated disappearance gets one new epoch-stamped row`() {
        val full = fixture()
        val result = replay {
            frame(full, 0)
            val before = offers.all().single()
            frame(emptyList(), 900)
            frame(emptyList(), 1800)
            frame(listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030))), 2700)
            assertEquals("Only the observed lifecycle outcome changes",
                listOf(before.copy(outcome = "NOT_TAKEN", resolvedAt = before.seenAt + 2700)), offers.all())
            assertEquals("Clear absence never writes or revises payment", before.fareMxn, offers.all().single().fareMxn)
            assertEquals(before.seenAt, offers.all().single().seenAt)
            assertEquals(before.sessionId, offers.all().single().sessionId)
            assertEquals("NOT_TAKEN", offers.all().single().outcome)
            frame(full, 3600)
            frame(full, 4500)
        }
        assertEquals(2, result.offers.all().size)
        assertEquals(2, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(listOf("NOT_TAKEN", "PENDING"), result.offers.all().map { it.outcome })
        assertTrue(result.offers.all().all { it.seenAt > 1_700_000_000_000L && it.lastSeenAt >= it.seenAt })
        assertTrue(result.offers.all().all { it.fareMxn == 79.45 })
    }

    @Test fun `self-masked compact card absence is uncertain until an unobscured capture resolves it`() {
        val compact = fixture().filter { it.bounds.top >= 650 }.map {
            it.copy(bounds = it.bounds.copy(top = 650 + ((it.bounds.top - 650) * .2).toInt(),
                bottom = 650 + ((it.bounds.bottom - 650) * .2).toInt()))
        }
        val coveringChip = ScreenRect(324, 640, 1044, 976)
        val result = replay {
            frame(compact, 0, chip = null)
            frame(compact, 900, chip = coveringChip)
            frame(compact, 1800, chip = coveringChip)
            frame(compact, 2700, chip = coveringChip)
            frame(compact, 3600, chip = null)
        }
        assertEquals("Masking cannot supply disappearance evidence", 1, result.offers.all().size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertTrue(result.parsed.all { it.card.fare == 79.45 })
    }

    @Test fun `masking primary stacked heading cannot corroborate replacement using secondary semantic signals`() {
        val first = fixture().filter { it.bounds.top >= 650 }.map {
            it.copy(bounds = it.bounds.copy(top = 650 + ((it.bounds.top - 650) * .45).toInt(),
                bottom = 650 + ((it.bounds.bottom - 650) * .45).toInt()))
        }
        val second = first.map {
            it.copy(text = when (it.text) {
                "Uber Priority" -> "UberX"
                "Exclusivo" -> "Radar de solicitud"
                "Aceptar" -> "Me interesa"
                "$79.45" -> "$149.45"
                "1 min (0.2 km)" -> "4 min (0.7 km)"
                "24 min (2.4 km)" -> "49 min (6.3 km)"
                // 0.2.15: the secondary card's own consistent TOTAL row ($149.45/7.0 km).
                "25 min • 2.6 km • $30.56/km est." -> "53 min • 7.0 km • $21.35/km est."
                else -> it.text
            }, bounds = it.bounds.copy(top = it.bounds.top + 800, bottom = it.bounds.bottom + 800))
        }
        val coveringPrimary = ScreenRect(324, 640, 1044, 976)
        val result = replay {
            frame(first + second, 0, chip = null)
            frame(first + second, 900, chip = coveringPrimary)
            frame(first + second, 1800, chip = coveringPrimary)
            frame(first + second, 2700, chip = null)
            frame(first + second, 3600, chip = null)
        }
        assertEquals("The still-present primary card must not be replaced by masked selection", 1, result.offers.all().size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertTrue(result.parsed.all { it.card.fare == 79.45 })
        assertTrue("Secondary payment must never reach a transient DAO snapshot",
            result.ledgerSnapshots.all { it.single().fareMxn == 79.45 })
    }

    @Test fun `malformed legacy route cannot supply the first vote for a fare revision`() {
        val full = listOf(
            OcrBlock("Uber Priority", OcrBounds(96, 653, 502, 746)),
            OcrBlock("Exclusivo", OcrBounds(530, 653, 785, 746)),
            OcrBlock("X", OcrBounds(837, 650, 983, 793)),
            OcrBlock("MXN79.45", OcrBounds(96, 770, 499, 897)),
            OcrBlock("A 1 min (0.2 km)", OcrBounds(190, 1420, 510, 1477)),
            OcrBlock("Viaje: 24 min (2.4 km)", OcrBounds(190, 1625, 741, 1682)),
            OcrBlock("Aceptar", OcrBounds(442, 1989, 640, 2046)),
        )
        val revised = full.map { if (it.text == "MXN79.45") it.copy(text = "MXN99.45") else it }
        val malformed = revised.map {
            if (it.text == "A 1 min (0.2 km)") it.copy(text = "A 1 min 0.2 km)") else it
        }
        val result = replay {
            frame(full, 0)
            frame(malformed, 900)
            assertEquals("Permissive parsing still recovers the unchanged complete route", 1.0,
                parsed.last().card.pickupEtaMin!!, 0.0)
            assertEquals(0.2, parsed.last().card.pickupDistanceKm!!, 0.0)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            frame(revised, 1800)
            assertEquals("Malformed evidence cannot vote toward two consecutive confident prices", 79.45,
                parsed.last().card.fare!!, 0.001)
            assertTrue("No unconfirmed revision may enter the ledger",
                ledgerSnapshots.all { it.single().fareMxn == 79.45 })
            frame(revised, 2700)
        }
        assertEquals(4, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(1, result.offers.all().size)
        assertEquals("Two later intact observations may confirm the revision", 99.45,
            result.offers.all().single().fareMxn!!, 0.001)
    }

    @Test fun `foreground host switch scopes genuine offers and never attributes Uber OCR to DiDi`() {
        val didi = listOf(
            OcrBlock("DiDi", OcrBounds(96, 650, 400, 740)),
            OcrBlock("$132.59", OcrBounds(96, 770, 499, 897)),
            OcrBlock("6 min (1.2 km)", OcrBounds(190, 1420, 510, 1477)),
            OcrBlock("39 min (17.3 km)", OcrBounds(190, 1625, 541, 1682)),
            OcrBlock("Aceptar", OcrBounds(442, 1989, 640, 2046)),
        )
        val result = replay {
            frame(fixture(), 0)
            frame(didi, 900, host = "com.didiglobal.driver")
            frame(didi, 1800, host = "com.didiglobal.driver")
        }
        assertEquals(2, result.offers.all().size)
        assertEquals(listOf("UBER", "DIDI"), result.offers.all().map { it.platform })
        assertEquals(listOf(79.45, 132.59), result.offers.all().map { it.fareMxn })
        assertNotEquals(result.offers.all()[0].sessionId, result.offers.all()[1].sessionId)
    }

    @Test fun `Trip Radar replacing exclusive identical legs cannot inherit or persist its payment`() {
        val original = fixture()
        val radar = original.filterNot { it.text == "$79.45" }.map {
            it.copy(text = when (it.text) {
                "Exclusivo" -> "Radar de solicitud"
                "Aceptar" -> "Me interesa"
                else -> it.text
            })
        }
        val result = replay {
            frame(original, 0)
            frame(radar, 900)
            assertEquals("One changed observation cannot replace", parsed.first().card.sessionId, parsed.last().card.sessionId)
            assertNull("Unresolved replacement cannot show the previous offer payment", parsed.last().card.fare)
            frame(radar, 1800)
        }
        assertEquals(3, result.parsed.size)
        assertEquals("trip_radar", result.parsed.last().card.variant)
        assertNull("Replacement must not borrow the previous exclusive fare", result.parsed.last().card.fare)
        assertNotEquals(result.parsed.first().card.sessionId, result.parsed.last().card.sessionId)
        assertEquals(2, result.offers.all().size)
        assertEquals(79.45, result.offers.all().first().fareMxn!!, 0.001)
        assertNull(result.offers.all().last().fareMxn)
        assertEquals("UNKNOWN", result.offers.all().first().outcome)
        assertEquals("PENDING", result.offers.all().last().outcome)
    }

    @Test fun `stacked first card disappearing cannot lend fare to the newly active identical route`() {
        val first = fixture().filter { it.bounds.top >= 650 }.map {
            it.copy(bounds = it.bounds.copy(top = 650 + ((it.bounds.top - 650) * .45).toInt(),
                bottom = 650 + ((it.bounds.bottom - 650) * .45).toInt()))
        }
        val second = first.filterNot { it.text == "$79.45" }.map {
            it.copy(bounds = it.bounds.copy(top = it.bounds.top + 800, bottom = it.bounds.bottom + 800))
        }
        val result = replay {
            frame(first + second, 0)
            frame(second, 900)
            assertEquals("First disappearance observation remains provisional", parsed.first().card.sessionId, parsed.last().card.sessionId)
            frame(second, 1800)
        }
        assertEquals(3, result.parsed.size)
        assertEquals(79.45, result.parsed.first().card.fare!!, 0.001)
        assertNull(result.parsed.last().card.fare)
        assertNotEquals(result.parsed.first().card.sessionId, result.parsed.last().card.sessionId)
        assertEquals(2, result.offers.all().size)
        assertNull(result.offers.all().last().fareMxn)
    }

    @Test fun `inactive stacked card disappearing does not duplicate the unchanged active offer`() {
        val first = fixture().filter { it.bounds.top >= 650 }.map {
            it.copy(bounds = it.bounds.copy(top = 650 + ((it.bounds.top - 650) * .45).toInt(),
                bottom = 650 + ((it.bounds.bottom - 650) * .45).toInt()))
        }
        val second = first.map {
            it.copy(bounds = it.bounds.copy(top = it.bounds.top + 800, bottom = it.bounds.bottom + 800))
        }
        val result = replay { frame(first + second); frame(first) }
        assertEquals(2, result.parsed.size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(1, result.offers.all().size)
        assertEquals(79.45, result.offers.all().single().fareMxn!!, 0.001)
    }

    @Test fun `partial pickup legs produce one durable record across normal partial partial normal`() {
        val full = fixture()
        val partial = full.map { if (it.text == "1 min (0.2 km)") it.copy(text = "— min (0.2 km)") else it }
        val result = replay { frame(full); frame(partial); frame(partial); frame(full) }
        assertEquals("All four frames pass parsing and the outlier guard", 4, result.parsed.size)
        assertEquals("One durable offer even while pickup minutes are unreadable", 1, result.offers.all().size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals("PENDING", result.offers.all().single().outcome)
        assertEquals(79.45, result.offers.all().single().fareMxn!!, 0.001)
        assertEquals(1.0, result.offers.all().single().pickupMin!!, 0.0)
    }

    @Test fun `uncertain partial route retains confirmed payment and actual verdict without ledger duplication`() {
        val full = fixture()
        val partial = full.map { if (it.text == "1 min (0.2 km)") it.copy(text = "— min (0.2 km)") else it }
        val result = replay {
            frame(full)
            val firstVerdict = actualVerdict(parsed.last())
            assertTrue(firstVerdict.regla.band is ReglaBand.Rated)
            frame(partial)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            assertEquals(firstVerdict.regla.band, actualVerdict(parsed.last()).regla.band)
            frame(full)
            assertEquals("A session retains its confirmed payment across uncertainty", 79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(firstVerdict.regla.band, actualVerdict(parsed.last()).regla.band)
            frame(full)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertTrue(actualVerdict(parsed.last()).regla.band is ReglaBand.Rated)
        }
        assertEquals(1, result.offers.all().size)
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(79.45, result.offers.all().single().fareMxn!!, 0.001)
    }

    @Test fun `alternating candidates never flip displayed fare or write ledger corrections`() {
        val full = fixture()
        val candidate = revised(full)
        val result = replay {
            frame(full)
            repeat(12) { frame(if (it % 2 == 0) candidate else full, (it + 1) * 350L) }
        }
        assertEquals(13, result.parsed.size)
        assertTrue(result.parsed.all { it.card.fare == 79.45 })
        assertEquals(1, result.signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
        assertTrue(result.ledgerSnapshots.all { it.single().fareMxn == 79.45 })
        assertEquals(1, result.offers.all().size)
    }

    @Test fun `expired samples cannot promote one candidate into displayed or persisted confirmed payment`() {
        val full = fixture()
        val candidate = revised(full)
        val unread = full.filterNot { it.text == "$79.45" }
        val result = replay {
            frame(full, 0); frame(full, 300)
            frame(unread, 600); frame(unread, 900); frame(unread, 1200)
            frame(candidate, 3000)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            // A-09: the gap stays inside the 15 s parse ceiling (it was 57 s, which no card survives).
            frame(unread, 12_000)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            assertEquals(1, signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
            frame(candidate, 12_300)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            frame(candidate, 12_600)
            assertEquals(99.45, parsed.last().card.fare!!, 0.001)
            assertEquals(99.45, offers.all().single().fareMxn!!, 0.001)
        }
        assertEquals(1, result.offers.all().size)
        assertEquals(2, result.signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
    }

    @Test fun `empty capture creates no phantom offers and an unread returning card cannot borrow departed money`() {
        val full = fixture()
        val unread = full.filterNot { it.text == "$79.45" }
        val result = replay {
            frame(emptyList(), 0)
            assertTrue(offers.all().isEmpty())
            assertTrue(parsed.isEmpty())
            frame(full, 900)
            val original = offers.all().single()
            frame(emptyList(), 1800)
            assertEquals(listOf(original), offers.all())
            frame(emptyList(), 2700)
            frame(listOf(OcrBlock("Buscando viajes", OcrBounds(240, 1940, 840, 2030))), 3600)
            assertEquals("Only the observed lifecycle outcome changes",
                listOf(original.copy(outcome = "NOT_TAKEN", resolvedAt = original.seenAt + 2700)), offers.all())
            assertEquals("Clear absence creates no rows", 1, offers.all().size)
            assertEquals(original.sessionId, offers.all().single().sessionId)
            assertEquals(original.fareMxn, offers.all().single().fareMxn)
            assertEquals("NOT_TAKEN", offers.all().single().outcome)
            frame(unread, 4500)
            assertNull(parsed.last().card.fare)
        }
        assertEquals(2, result.offers.all().size)
        assertEquals(79.45, result.offers.all().first().fareMxn!!, 0.001)
        assertNull(result.offers.all().last().fareMxn)
        assertNotEquals(result.offers.all().first().sessionId, result.offers.all().last().sessionId)
        assertTrue(result.trips.all().isEmpty())
        assertTrue(result.offers.all().all { it.seenAt > 1_700_000_000_000L && it.lastSeenAt >= it.seenAt })
    }

    @Test fun `repeated confirmation revises one record and disappearance cannot persist retained money`() {
        val full = fixture()
        val candidate = revised(full)
        val unread = full.filterNot { it.text == "$79.45" }
        val result = replay {
            frame(full); frame(full); frame(unread); frame(unread)
            frame(candidate)
            assertEquals(79.45, parsed.last().card.fare!!, 0.001)
            assertEquals(79.45, offers.all().single().fareMxn!!, 0.001)
            frame(candidate)
            assertEquals(99.45, parsed.last().card.fare!!, 0.001)
            assertEquals(99.45, offers.all().single().fareMxn!!, 0.001)
            val before = offers.all()
            frame(emptyList()); frame(emptyList()); frame(emptyList())
            pipeline.onCaptureEnd(System.currentTimeMillis())
            yield()
            assertEquals("Absent frames cannot write retained payment", before, offers.all())
        }
        val row = result.offers.all().single()
        assertEquals(1, result.parsed.map { it.card.sessionId }.distinct().size)
        assertEquals(2, result.signals.filterIsInstance<LifecycleSignal.OfferSeen>().size)
        assertTrue("Offer timestamp must be epoch time", row.seenAt > 1_700_000_000_000L)
        assertTrue(row.lastSeenAt >= row.seenAt)
        assertEquals(row.seenAt, row.evaluation!!.evaluatedAt)
        assertTrue(result.trips.all().isEmpty())
        assertTrue(result.shifts.all().all { it.startedAt > 1_700_000_000_000L })
    }
}

private class ReplayOfferDao : OfferDao {
    override suspend fun hasSeenBefore(before: Long) = rows.values.any { it.seenAt < before }
    private val rows = mutableMapOf<Long, OfferEntity>()
    private var nextId = 1L

    fun all(): List<OfferEntity> = rows.values.sortedBy { it.id }
    fun erase() = rows.clear()

    override suspend fun insert(offer: OfferEntity): Long {
        if (offer.sessionId != null && rows.values.any { it.sessionId == offer.sessionId }) return -1L
        val id = if (offer.id == 0L) nextId++ else offer.id
        rows[id] = offer.copy(id = id)
        return id
    }

    override suspend fun attachShift(id: Long, shiftId: Long?) { rows[id]?.let { if (it.shiftId == null) rows[id] = it.copy(shiftId = shiftId) } }
    override suspend fun retireOlderPending(platform: String, before: Long, at: Long) {
        rows.values.filter { it.platform == platform && it.outcome == "PENDING" && it.seenAt < before && it.lastSeenAt <= at }
            .forEach { rows[it.id] = it.copy(outcome = "UNKNOWN", resolvedAt = at) }
    }
    override suspend fun forSession(sessionId: String) = rows.values.firstOrNull { it.sessionId == sessionId }
    override suspend fun touch(id: Long, at: Long) { rows[id]?.let { rows[id] = it.copy(lastSeenAt = maxOf(at, it.lastSeenAt)) } }

    override suspend fun update(offer: OfferEntity) {
        rows[offer.id] = offer
    }

    override suspend fun resolvePending(id: Long, outcome: String, at: Long, lastSeenAtMost: Long) {
        rows[id]?.takeIf { it.outcome == "PENDING" && it.lastSeenAt <= lastSeenAtMost }
            ?.let { rows[id] = it.copy(outcome = outcome, resolvedAt = at) }
    }

    override fun observeAll(): Flow<List<OfferEntity>> = MutableStateFlow(all())
    override fun observeByPlatform(platform: String): Flow<List<OfferEntity>> =
        MutableStateFlow(all().filter { it.platform == platform })

    override suspend fun findById(id: Long): OfferEntity? = rows[id]

    override suspend fun latestPending(platform: String?): OfferEntity? =
        rows.values.filter { it.outcome == OfferOutcome.PENDING.name && (platform == null || it.platform == platform) }.maxByOrNull { it.seenAt }

    override suspend fun seenBetween(from: Long, until: Long): List<OfferEntity> =
        rows.values.filter { it.seenAt in from until until }.sortedBy { it.seenAt }

    override fun observeSeenBetween(from: Long, until: Long): Flow<List<OfferEntity>> =
        MutableStateFlow(rows.values.filter { it.seenAt in from until until }.sortedBy { it.seenAt })
}

private class ReplayTripDao(private val offers: ReplayOfferDao? = null) : TripDao {
    override suspend fun startedBetween(from: Long, until: Long) = rows.values.filter { it.startedAt >= from && it.startedAt < until }.sortedBy { it.startedAt }

    private val rows = mutableMapOf<Long, TripEntity>()
    private var nextId = 1L

    fun all(): List<TripEntity> = rows.values.sortedBy { it.id }
    fun erase() = rows.clear()

    override suspend fun insert(trip: TripEntity): Long {
        val id = if (trip.id == 0L) nextId++ else trip.id
        rows[id] = trip.copy(id = id)
        return id
    }

    override suspend fun forOffer(offerId: Long) = rows.values.firstOrNull { it.offerId == offerId }
    override suspend fun offerForAcceptance(offerId: Long) = offers?.findById(offerId)
    override suspend fun resolveOffer(id: Long, outcome: String, accepted: Boolean, at: Long) {
        offers?.findById(id)?.let { offers.update(it.copy(outcome = outcome, accepted = accepted, resolvedAt = at)) }
    }

    override suspend fun update(trip: TripEntity) {
        rows[trip.id] = trip
    }

    override suspend fun findById(id: Long): TripEntity? = rows[id]
    override fun observeAll(): Flow<List<TripEntity>> = MutableStateFlow(all())
    override fun observeSince(since: Long): Flow<List<TripEntity>> =
        MutableStateFlow(all().filter { it.startedAt >= since })

    override fun observeGrossSince(since: Long): Flow<Double> =
        MutableStateFlow(all().filter { it.startedAt >= since }.sumOf { it.grossMxn ?: 0.0 })

    // Mirrors TripDao.latestOpen's SQL, lifecycle filter included.
    override suspend fun latestOpen(platform: String?): TripEntity? =
        rows.values.filter { it.endedAt == null && it.lifecycle in setOf("ACCEPTED_ESTIMATE", "IN_PROGRESS", "UNKNOWN") &&
            (platform == null || it.platform == platform) }.maxByOrNull { it.startedAt }
    override suspend fun allOpen(): List<TripEntity> =
        rows.values.filter { it.endedAt == null && it.lifecycle in setOf("ACCEPTED_ESTIMATE", "IN_PROGRESS", "UNKNOWN") }.sortedBy { it.startedAt }

    override suspend fun completedStartedBetween(from: Long, until: Long): List<TripEntity> =
        rows.values.filter { it.endedAt != null && it.startedAt in from until until }
            .sortedBy { it.startedAt }

    override fun observeCompletedStartedBetween(from: Long, until: Long): Flow<List<TripEntity>> =
        MutableStateFlow(
            rows.values.filter { it.endedAt != null && it.startedAt in from until until }
                .sortedBy { it.startedAt },
        )
}

private class ReplayShiftDao : ShiftDao {
    private val rows = mutableMapOf<Long, ShiftEntity>()
    private var nextId = 1L

    fun all(): List<ShiftEntity> = rows.values.sortedBy { it.id }
    fun erase() = rows.clear()

    override suspend fun insert(shift: ShiftEntity): Long {
        val id = if (shift.id == 0L) nextId++ else shift.id
        rows[id] = shift.copy(id = id)
        return id
    }

    override suspend fun update(shift: ShiftEntity) {
        rows[shift.id] = shift
    }

    override suspend fun findById(id: Long): ShiftEntity? = rows[id]
    override fun observeAll(): Flow<List<ShiftEntity>> = MutableStateFlow(all())
    override fun observeActive(): Flow<ShiftEntity?> =
        MutableStateFlow(rows.values.firstOrNull { it.endedAt == null })

    override suspend fun latestOpen(): ShiftEntity? =
        rows.values.filter { it.endedAt == null }.maxByOrNull { it.startedAt }

    override suspend fun overlapping(from: Long, until: Long): List<ShiftEntity> =
        rows.values.filter { it.startedAt < until && (it.endedAt == null || it.endedAt!! > from) }
            .sortedBy { it.startedAt }
}

private class ReplayCostProfileDao : CostProfileDao {
    // These tests isolate thresholds/lifecycle from running costs: explicitly configured zero.
    private val costVersions = mutableListOf(mx.kompara.data.db.entity.CostVersionEntity.from(
        mx.kompara.data.accounting.RunningCostVersion(1, 0, 0,
            mx.kompara.data.accounting.RunningCostInputs(mx.kompara.data.accounting.RunningCostMode.DIRECT,
                directPerKm = java.math.BigDecimal.ZERO), mx.kompara.data.accounting.CostConfirmation.CONFIRMED, 0)))
    override suspend fun insertVersion(version: mx.kompara.data.db.entity.CostVersionEntity): Long {
        costVersions += version.copy(id = costVersions.size + 1L)
        return costVersions.size.toLong()
    }
    override suspend fun versions() = costVersions.toList()
    override fun observeVersions() = MutableStateFlow(costVersions.toList())

    override suspend fun upsert(profile: CostProfileEntity) = Unit
    override fun observe(id: Long): Flow<CostProfileEntity?> = MutableStateFlow(null)
    override suspend fun get(id: Long): CostProfileEntity? = null
}

