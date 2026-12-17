package mx.kompara.ocr

/** What the silent-screenshot capture loop should do on a given tick. */
internal enum class LaneAction {
    /** A target host app is foreground and the screen is on — take a screenshot and OCR it. */
    CAPTURE,

    /** Nothing to read right now (no host foreground, or screen off) — poll again shortly. */
    IDLE,

    /** Too many consecutive capture attempts have failed — hand off to the fallback lane. */
    DISABLE,
}

/**
 * The pure decision at the heart of the silent-screenshot lane (B-091), split out so the gating is
 * unit-tested without Android. Given whether a target host app is currently foreground, whether the
 * screen is interactive, and how many consecutive HARD capture failures we've seen (a screenshot error
 * or lost callback, an OCR failure or timeout), it decides whether to capture, idle, or disable the
 * lane (falling back to MediaProjection).
 *
 * Rate-limit failures ([android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT])
 * are NOT hard failures — the caller just backs off and does not increment the hard-failure counter — so a
 * busy device throttling us never reaches the hard-failure bound. They do count toward the attempts bound below.
 *
 * A-06: "capture running" is not "frames arriving". [attemptsWithoutFrame] counts the capture attempts, of any kind,
 * since OCR last answered a frame while a host was in front with the screen on (the caller restarts it whenever
 * not). Reaching [maxAttemptsWithoutFrame] disables the lane too: a run of rate limits or skipped frames that never
 * ends is a reader that reads nothing.
 */
internal object SilentLaneGate {

    fun decide(
        hostForeground: Boolean,
        screenInteractive: Boolean,
        consecutiveHardFailures: Int,
        maxHardFailures: Int,
        readingAllowed: Boolean = true,
        attemptsWithoutFrame: Int = 0,
        maxAttemptsWithoutFrame: Int = Int.MAX_VALUE,
    ): LaneAction = when {
        !readingAllowed -> LaneAction.IDLE
        consecutiveHardFailures >= maxHardFailures -> LaneAction.DISABLE
        hostForeground && screenInteractive ->
            if (attemptsWithoutFrame >= maxAttemptsWithoutFrame) LaneAction.DISABLE else LaneAction.CAPTURE
        else -> LaneAction.IDLE
    }
}
