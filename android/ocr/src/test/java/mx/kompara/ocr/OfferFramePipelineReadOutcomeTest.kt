package mx.kompara.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mx.kompara.capture.telemetry.OcrReadOutcome
import mx.kompara.capture.telemetry.OcrReadOutcome.Kind.FAILED
import mx.kompara.capture.telemetry.OcrReadOutcome.Kind.READ
import mx.kompara.capture.telemetry.OcrReadOutcome.Kind.UNREAD
import mx.kompara.capture.telemetry.OcrReadOutcomeBus
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.data.service.ScreenRect
import mx.kompara.parsers.model.HostRect
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * A-12/B-12: parse-health telemetry hears the OCR reader that runs, once per thing the driver saw: a verdict (READ),
 * an offer session that never got its payment (FAILED, when it is gone) or the grey notice (UNREAD). Never once per
 * frame, and never a fare, a leg or screen text. The sanitized S25 `$109` frame (UberWholePesoFareTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfferFramePipelineReadOutcomeTest {
    @Before fun foreground() {
        ScreenReaderState.setForegroundHost(UberOcrParser.UBER_PACKAGE, android.os.SystemClock.elapsedRealtime())
    }

    private val uber = UberOcrParser.UBER_PACKAGE
    private val readable get() = UberWholePesoFrame.blocks
    /** The headline unread on every frame: the session is confirmed by its route, its payment never. */
    private val paymentUnread get() = readable.filterNot { it.text == UberWholePesoFrame.HEADLINE }
    /** The TOTAL row contradicts the fare on every frame: no frame publishes, the notice shows. */
    private val contradictory get() = readable.map {
        if (it.text == UberWholePesoFrame.TOTAL) it.copy(text = "51 min 8.6 km \$9.99/km est.") else it
    }
    private val blank = emptyList<OcrBlock>()
    private val end: List<OcrBlock>? = null

    /** Round 3b: a chip rect inside the card with no text beneath it (OfferFramePipelineUnreadNoticeTest). */
    private val chipOnCard = ScreenRect(460, 1040, 840, 1100)

    /**
     * Frames 900 ms apart; a null frame is the end of capture (a host switch). [chipOn]: a run captured with our chip.
     * [host]: the foreground app of every frame. [erasedAfter]: the run after which the driver taps "Borrar datos del
     * teléfono" (the pipeline then reads under a reader).
     */
    private fun outcomes(vararg runs: Pair<List<OcrBlock>?, Int>, chipOn: Pair<Int, ScreenRect>? = null,
        host: String = uber, erasedAfter: Int? = null): List<OcrReadOutcome> = runBlocking {
        val seen = mutableListOf<OcrReadOutcome>()
        val collector = launch(Dispatchers.Unconfined) { OcrReadOutcomeBus.outcomes.collect { seen += it } }
        try {
            val reader = erasedAfter?.let {
                ReaderReadinessRepository(object : ReaderMemoryStore {
                    override fun load() = ReaderMemory()
                    override fun save(memory: ReaderMemory) = Unit
                }, java.time.Clock.systemUTC()).apply { disclosure(true); bound(); supportedApps(setOf(uber)) }
            }
            val pipeline = OfferFramePipeline(reader)
            for ((run, frames) in runs.withIndex()) {
                repeat(frames.second) {
                    val blocks = frames.first
                    ShadowSystemClock.advanceBy(Duration.ofMillis(900))
                    if (blocks == null) pipeline.onCaptureEnd(System.currentTimeMillis())
                    else pipeline.processOwnedFrame(blocks, chipOn?.takeIf { it.first == run }?.second, null,
                        token = reader?.captureToken() ?: 0L, displayBounds = HostRect(0, 0, 1080, 2340), density = 3f,
                        foregroundPackage = host)
                    yield()
                }
                if (run == erasedAfter) requireNotNull(reader).forgetHistory {}
            }
        } finally { collector.cancelAndJoin() }
        seen
    }

    @Test fun `a read offer counts one READ however many frames show it`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")), outcomes(readable to 8, blank to 4))
    }

    @Test fun `an offer whose payment is never read counts one FAILED once it is gone`() {
        assertEquals("Nothing while it may still be read", emptyList<OcrReadOutcome>(), outcomes(paymentUnread to 8))
        assertEquals(listOf(OcrReadOutcome(uber, FAILED)), outcomes(paymentUnread to 8, blank to 4))
    }

    @Test fun `a payment read on a later frame of the same offer is one READ`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")), outcomes(paymentUnread to 2, readable to 4, blank to 4))
    }

    // S5 review: one card is one attempt. The notice is held until it ends with its card unread (gone, or retired at its
    // 15 s cap); a card that reads after it is that session's one attempt.
    @Test fun `the grey notice counts one UNREAD once its card is gone, however long it stayed`() {
        assertEquals("Nothing while the card may still be read", emptyList<OcrReadOutcome>(), outcomes(contradictory to 12))
        assertEquals(listOf(OcrReadOutcome(uber, UNREAD)), outcomes(contradictory to 12, blank to 4))
        assertEquals("Retired at its cap", listOf(OcrReadOutcome(uber, UNREAD)), outcomes(contradictory to 25))
    }

    @Test fun `a card that shows the grey notice and then reads counts one READ`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")), outcomes(contradictory to 4, readable to 4, blank to 4))
        // Round 3b: the notice's own chip in the reader's way ends it at once; the next frame reads the same card.
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")),
            outcomes(contradictory to 3, readable to 1, readable to 3, blank to 4, chipOn = 1 to chipOnCard))
    }

    // Codex reader 2, blocker 4: leaving the host suspends the notice's card, as it does a session. Back within the
    // notice's 15 s and read, it is one READ; back later, the notice had ended unread and the reading is its own attempt.
    @Test fun `a card left with its grey notice and read on coming back counts one READ`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")),
            outcomes(contradictory to 4, end to 1, readable to 4, blank to 4))
        assertEquals("Back after the notice's 15 s", listOf(OcrReadOutcome(uber, UNREAD), OcrReadOutcome(uber, READ, "exclusive")),
            outcomes(contradictory to 4, end to 20, readable to 4, blank to 4))
    }

    /** Real S25 Pon Tu Precio cards (2026-11-06; bounds verbatim, addresses left out): $68.60 with its trip row unread. */
    private val ptpUnread = listOf(OcrBlock("X Rechazo permitido", OcrBounds(480, 163, 993, 213)),
        OcrBlock("\$68.60", OcrBounds(83, 774, 511, 886)), OcrBlock("1 punto", OcrBounds(101, 936, 247, 991)),
        OcrBlock("O 10 min (1.2 km)", OcrBounds(118, 1339, 504, 1394)), OcrBlock("3? min (?.2 km)", OcrBounds(151, 1550, 524, 1602)),
        OcrBlock("Aceptar \$68.60", OcrBounds(348, 1822, 722, 1876)), OcrBlock("\$73.60 \$76.60 \$79.60", OcrBounds(99, 1996, 796, 2045)))
    /** The tall $41.58 Pon Tu Precio card that replaced it, read whole. */
    private val ptpTall = listOf(OcrBlock("X Rechazo permitido", OcrBounds(479, 156, 993, 212)),
        OcrBlock("Pon Tu Precio", OcrBounds(104, 471, 420, 529)), OcrBlock("\$41.58", OcrBounds(12, 618, 472, 730)),
        OcrBlock("1 punto", OcrBounds(96, 780, 247, 834)), OcrBlock("8 min (1.2 km)", OcrBounds(176, 1337, 483, 1394)),
        OcrBlock("14 min (2.1 km)", OcrBounds(150, 1547, 502, 1601)), OcrBlock("Aceptar \$41.58", OcrBounds(357, 1823, 717, 1882)),
        OcrBlock("\$42.58 \$43.58 \$45.58", OcrBounds(98, 1996, 795, 2045)))

    // Codex reader 2, blocker 4: a notice's card replaced by another offer read within the notice's 15 s is two offers:
    // the fare the notice's card showed is not the one read.
    @Test fun `another offer read after the grey notice counts the notice UNREAD and itself READ`() {
        val didi = DidiOcrParser.DIDI_PACKAGE
        assertEquals(listOf(OcrReadOutcome(didi, UNREAD), OcrReadOutcome(didi, READ, "bid")),
            outcomes(ptpUnread to 4, ptpTall to 4, blank to 4, host = didi))
    }

    // Codex final review, finding 1b: "Borrar datos del teléfono" with an offer whose payment was never read, or a grey
    // notice, still open in the tally. Its end was counted after the erase, into the counters the erase had just emptied.
    // The card still up after it is a new offer, counted under the new erase count.
    @Test fun `an offer or notice still open at Borrar datos is never counted after it`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive", erasures = 1)),
            outcomes(paymentUnread to 8, readable to 4, blank to 4, erasedAfter = 0))
        assertEquals("Not even when the notice's hold runs out", emptyList<OcrReadOutcome>(),
            outcomes(contradictory to 4, blank to 20, erasedAfter = 0))
    }

    @Test fun `leaving the host and coming back to the same offer counts it once`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")), outcomes(readable to 3, end to 1, readable to 3, blank to 4))
        assertEquals(listOf(OcrReadOutcome(uber, FAILED)), outcomes(paymentUnread to 3, end to 1, paymentUnread to 3, blank to 4))
    }
}
