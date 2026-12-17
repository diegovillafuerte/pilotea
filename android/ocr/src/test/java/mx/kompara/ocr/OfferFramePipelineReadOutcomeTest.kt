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

    /** Frames 900 ms apart; a null frame is the end of capture (a host switch). [chipOn]: a run captured with our chip. */
    private fun outcomes(vararg runs: Pair<List<OcrBlock>?, Int>, chipOn: Pair<Int, ScreenRect>? = null): List<OcrReadOutcome> = runBlocking {
        val seen = mutableListOf<OcrReadOutcome>()
        val collector = launch(Dispatchers.Unconfined) { OcrReadOutcomeBus.outcomes.collect { seen += it } }
        try {
            val pipeline = OfferFramePipeline(null)
            for ((run, frames) in runs.withIndex()) repeat(frames.second) {
                val blocks = frames.first
                ShadowSystemClock.advanceBy(Duration.ofMillis(900))
                if (blocks == null) pipeline.onCaptureEnd(System.currentTimeMillis())
                else pipeline.processOwnedFrame(blocks, chipOn?.takeIf { it.first == run }?.second, null,
                    displayBounds = HostRect(0, 0, 1080, 2340), density = 3f, foregroundPackage = uber)
                yield()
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

    @Test fun `leaving the host and coming back to the same offer counts it once`() {
        assertEquals(listOf(OcrReadOutcome(uber, READ, "exclusive")), outcomes(readable to 3, end to 1, readable to 3, blank to 4))
        assertEquals(listOf(OcrReadOutcome(uber, FAILED)), outcomes(paymentUnread to 3, end to 1, paymentUnread to 3, blank to 4))
    }
}
