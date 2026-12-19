package mx.kompara.capture.telemetry

/**
 * A-12/B-12: what the OCR reader, the one that runs for every supported host, did with one offer card: counted once
 * for what the driver saw, never once per frame. Counters only: a host package, a kind and the parser's variant tag,
 * never a fare, a leg or any screen text.
 */
data class OcrReadOutcome(val packageName: String, val kind: Kind, val variant: String? = null,
    /** The reader's erase count when it was counted: an erase since keeps it out of the counters (Codex final, finding 1). */
    val erasures: Long = 0L) {
    enum class Kind {
        /** An offer session whose payment was read: the driver got a verdict. */
        READ,

        /** An offer session that ended without its payment ever being read: "Sin lectura" on the chip. */
        FAILED,

        /**
         * The grey "Sin lectura" notice: a card on screen that no frame could publish, with no session, counted when the
         * notice ends with its card still unread. A card read after it counts as its session instead.
         */
        UNREAD,
    }
}
