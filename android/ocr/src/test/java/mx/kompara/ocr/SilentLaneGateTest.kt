package mx.kompara.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

/** The pure gating decision for the silent-screenshot capture lane (B-091). */
class SilentLaneGateTest {

    @Test fun `pause and missing permission suppress capture and failure alerts`() {
        assertEquals(LaneAction.IDLE, SilentLaneGate.decide(true, true, 0, 5, readingAllowed = false))
        assertEquals(LaneAction.IDLE, SilentLaneGate.decide(true, true, 5, 5, readingAllowed = false))
        assertEquals(LaneAction.CAPTURE, SilentLaneGate.decide(true, true, 0, 5, readingAllowed = true))
    }

    private val maxFailures = 5

    @Test
    fun `captures when a host app is foreground and the screen is on`() {
        assertEquals(
            LaneAction.CAPTURE,
            SilentLaneGate.decide(hostForeground = true, screenInteractive = true, consecutiveHardFailures = 0, maxHardFailures = maxFailures),
        )
    }

    @Test
    fun `idles when no host app is foreground`() {
        assertEquals(
            LaneAction.IDLE,
            SilentLaneGate.decide(hostForeground = false, screenInteractive = true, consecutiveHardFailures = 0, maxHardFailures = maxFailures),
        )
    }

    @Test
    fun `idles when the screen is off even though a host is foreground`() {
        assertEquals(
            LaneAction.IDLE,
            SilentLaneGate.decide(hostForeground = true, screenInteractive = false, consecutiveHardFailures = 0, maxHardFailures = maxFailures),
        )
    }

    @Test
    fun `does not disable while under the hard-failure threshold`() {
        assertEquals(
            LaneAction.CAPTURE,
            SilentLaneGate.decide(hostForeground = true, screenInteractive = true, consecutiveHardFailures = maxFailures - 1, maxHardFailures = maxFailures),
        )
    }

    @Test
    fun `disables once the hard-failure threshold is reached, regardless of host state`() {
        assertEquals(
            LaneAction.DISABLE,
            SilentLaneGate.decide(hostForeground = true, screenInteractive = true, consecutiveHardFailures = maxFailures, maxHardFailures = maxFailures),
        )
        // Disable wins even if nothing is foreground — the lane is standing down for good.
        assertEquals(
            LaneAction.DISABLE,
            SilentLaneGate.decide(hostForeground = false, screenInteractive = false, consecutiveHardFailures = maxFailures + 3, maxHardFailures = maxFailures),
        )
    }

    // A-06: attempts with no frame answered stand the lane down, but only while there is something to read.
    @Test
    fun `disables after the attempts bound only with a host in front and the screen on`() {
        fun decide(host: Boolean, screen: Boolean, attempts: Int) =
            SilentLaneGate.decide(host, screen, 0, maxFailures, attemptsWithoutFrame = attempts, maxAttemptsWithoutFrame = 15)
        assertEquals(LaneAction.CAPTURE, decide(host = true, screen = true, attempts = 14))
        assertEquals(LaneAction.DISABLE, decide(host = true, screen = true, attempts = 15))
        assertEquals(LaneAction.IDLE, decide(host = false, screen = true, attempts = 15))
        assertEquals(LaneAction.IDLE, decide(host = true, screen = false, attempts = 15))
        assertEquals(LaneAction.IDLE, SilentLaneGate.decide(true, true, 0, maxFailures, readingAllowed = false,
            attemptsWithoutFrame = 15, maxAttemptsWithoutFrame = 15))
    }
}
