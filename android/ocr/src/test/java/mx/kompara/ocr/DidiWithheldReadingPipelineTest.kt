package mx.kompara.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mx.kompara.capture.OfferEvent
import mx.kompara.capture.OfferEventBus
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.parsers.model.HostRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * v5 (reviews A-01, A-03): what the pipeline does with a DiDi reading the parser withholds. A distance
 * withheld on every frame paints no verdict: with no complete route there is no session, and the card gets
 * the grey "Sin lectura" notice. Withheld on one frame of a live session, it keeps the session and its
 * payment. A withheld fare on the first frame starts the session without payment; the next clear frame is
 * the fare's first reveal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DidiWithheldReadingPipelineTest {
    private val didi = DidiOcrParser.DIDI_PACKAGE

    @Before fun foreground() {
        ScreenReaderState.setForegroundHost(didi, android.os.SystemClock.elapsedRealtime())
    }

    /** Main's real DiDi S25 layout (2026-06-11), addresses invented; [fare] and the trip row as given. */
    private fun didiCard(fare: String, trip: String) = listOf(
        OcrBlock(fare, OcrBounds(83, 973, 543, 1085)), OcrBlock("1 punto(s)", OcrBounds(96, 1134, 306, 1194)),
        OcrBlock("4.84 293 viajes", OcrBounds(168, 1446, 527, 1499)), OcrBlock("Tarjeta bancaria verificada", OcrBounds(138, 1534, 756, 1580)),
        OcrBlock("6min (1.2km)", OcrBounds(139, 1692, 441, 1745)), OcrBlock("Calle Ficticia 10, Colonia Ejemplo,", OcrBounds(138, 1761, 934, 1811)),
        OcrBlock(trip, OcrBounds(156, 1902, 514, 1960)), OcrBlock("Privada Inventada 26, Colonia Prueba,", OcrBounds(139, 1968, 832, 2025)))

    /** The real S25 Pon Tu Precio layout (2026-11-06), bounds verbatim; [headline] and [button] as given. */
    private fun bidCard(headline: String, button: String) = listOf(
        OcrBlock("X Rechazo permitido", OcrBounds(479, 156, 993, 212)), OcrBlock("Pon Tu Precio", OcrBounds(104, 471, 420, 529)),
        OcrBlock(headline, OcrBounds(12, 618, 472, 730)), OcrBlock("8 min (1.2 km)", OcrBounds(176, 1337, 483, 1394)),
        OcrBlock("14 min (2.1 km)", OcrBounds(150, 1547, 502, 1601)), OcrBlock(button, OcrBounds(357, 1823, 717, 1882)),
        OcrBlock("\$42.58 \$43.58 \$45.58", OcrBounds(98, 1996, 795, 2045)))

    private fun run(frames: List<List<OcrBlock>>, stepMs: Long = 900): List<List<OfferEvent>> = runBlocking {
        val events = mutableListOf<OfferEvent>()
        val collector = launch(Dispatchers.Unconfined) { OfferEventBus.events.collect { events += it } }
        val perFrame = mutableListOf<List<OfferEvent>>()
        try {
            val pipeline = OfferFramePipeline()
            for (blocks in frames) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(stepMs))
                val before = events.size
                pipeline.processOwnedFrame(blocks, null, null, displayBounds = HostRect(0, 0, 1080, 2340),
                    density = 3f, foregroundPackage = didi)
                yield()
                perFrame += events.drop(before)
            }
        } finally { collector.cancelAndJoin() }
        perFrame
    }

    private fun List<OfferEvent>.parsed() = filterIsInstance<OfferEvent.Parsed>().singleOrNull()?.card

    /** The real S25 Más Rápido layout (2026-11-06), bounds verbatim; [headline] as given, its supplement cut in two. */
    private fun masRapidoSplit(headline: String) = listOf(
        OcrBlock("X", OcrBounds(957, 163, 997, 200)), OcrBlock("Más Rápido", OcrBounds(104, 836, 371, 888)),
        OcrBlock(headline, OcrBounds(84, 973, 541, 1085)), OcrBlock("1 punto", OcrBounds(97, 1135, 249, 1188)),
        OcrBlock("9 \$30.46", OcrBounds(77, 1287, 300, 1335)), OcrBlock("de tarifa Más Rápido", OcrBounds(318, 1289, 830, 1333)),
        OcrBlock("6 min (688 m)", OcrBounds(152, 1694, 495, 1746)), OcrBlock("54 min (13.1 km)", OcrBounds(165, 1902, 536, 1956)))

    // Codex reader 2, blocker 3: a correct $152.36 first reading, then two captures (at the lane's 850 ms) that lose the
    // headline's "$" and cut the supplement line in two. The outlier guard has too few priors to judge them, and two
    // agreeing readings revise a fare: the supplement's $30.46 must not be read as one.
    @Test fun `a supplement split over its row never revises a correct fare`() {
        val events = run(listOf(masRapidoSplit("\$152.36")) + List(2) { masRapidoSplit("152.36") }, stepMs = 850)
        assertEquals(listOf(152.36, 152.36, 152.36), events.map { it.parsed()?.fare })
    }

    @Test fun `a trip leg that reads 30 km or 3 km on every frame gets the grey notice, never a verdict`() {
        val events = run(List(4) { didiCard("\$180.79", "29 min (30 km)") })
        assertTrue("No frame publishes an offer: $events", events.flatten().none { it is OfferEvent.Parsed })
        assertEquals("Three unread frames over 1,800 ms show the notice", 1,
            events[2].filterIsInstance<OfferEvent.Unreadable>().size)
    }

    @Test fun `one withheld frame in a live session keeps its session and payment`() {
        val events = run(listOf(didiCard("\$180.79", "29 min (3.0 km)"), didiCard("\$180.79", "29 min (30 km)"),
            didiCard("\$180.79", "29 min (3.0 km)")))
        val first = events[0].parsed()!!
        assertNotNull(first.sessionId)
        assertEquals(180.79, first.fare!!, 0.001)
        val held = events[1].parsed()!!
        assertEquals("The same session", first.sessionId, held.sessionId)
        assertEquals("The confirmed payment stays", 180.79, held.fare!!, 0.001)
        assertEquals("The held trip leg, not a guess", 3.0, held.tripDistanceKm!!, 0.001)
        assertEquals(first.sessionId, events[2].parsed()!!.sessionId)
        assertNull("Nothing hides the chip", events.flatten().firstOrNull { it is OfferEvent.NoCard })
    }

    // Review A-01 (round 2): a first frame that lost the minutes' leading digit fixes the trip at 3 km; the clean frames
    // withhold their distance, so their minutes alone must be able to contradict the held trip.
    @Test fun `a first frame that misreads the minutes loses its payment once two clean frames disagree with it`() {
        val events = run(listOf(didiCard("\$180.79", "9 min (30 km)")) + List(4) { didiCard("\$180.79", "29 min (30 km)") })
        val first = events[0].parsed()!!
        assertEquals("The misread first frame fixes the trip at 3 km", 3.0, first.tripDistanceKm!!, 0.001)
        assertEquals(180.79, first.fare!!, 0.001)
        assertEquals("One disagreeing frame is not yet a contradiction", 180.79, events[1].parsed()!!.fare!!, 0.001)
        for (i in 2..4) {
            val event = events[i].filterIsInstance<OfferEvent.Parsed>().single()
            assertEquals("f$i: the same session", first.sessionId, event.card.sessionId)
            assertNull("f$i: no payment from a contradicted trip", event.card.fare)
            assertTrue("f$i: the held offer is no acceptance candidate", event.identityUnresolved)
        }
    }

    @Test fun `a single frame that misreads one part of the trip leg keeps the payment`() {
        val events = run(listOf(didiCard("\$40.00", "39min (17.3km)"), didiCard("\$40.00", "?min (11.3km)"),
            didiCard("\$40.00", "39min (17.3km)"), didiCard("\$40.00", "?min (11.3km)"), didiCard("\$40.00", "39min (17.3km)")))
        val sessions = events.map { it.parsed()!!.sessionId }.distinct()
        assertEquals(1, sessions.size)
        assertEquals("No frame flickers", List(5) { 40.0 }, events.map { it.parsed()!!.fare })
    }

    @Test fun `a contradicted trip gets its payment back when a frame reads the held trip again`() {
        val events = run(listOf(didiCard("\$40.00", "39min (17.3km)")) + List(2) { didiCard("\$40.00", "?min (11.3km)") } +
            listOf(didiCard("\$40.00", "39min (17.3km)")))
        assertEquals(listOf(40.0, 40.0, null, 40.0), events.map { it.parsed()!!.fare })
        assertEquals(1, events.map { it.parsed()!!.sessionId }.distinct().size)
    }

    @Test fun `a first frame whose button disagrees with its headline starts the session without payment`() {
        val events = run(listOf(bidCard("\$41.58", "Aceptar \$1.58"), bidCard("\$41.58", "Aceptar \$41.58")))
        val first = events[0].parsed()!!
        assertNotNull(first.sessionId)
        assertNull("No fare from a disagreement", first.fare)
        val clear = events[1].parsed()!!
        assertEquals("The same session", first.sessionId, clear.sessionId)
        assertEquals("The clear frame is the first reveal", 41.58, clear.fare!!, 0.001)
    }
}
