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
 * v5 (review A-01): what the pipeline does with a DiDi reading the parser withholds. A field withheld on
 * every frame paints no verdict: with no complete route there is no session, and the card gets the grey
 * "Sin lectura" notice. Withheld on one frame of a live session, it keeps the session and its payment.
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
}
