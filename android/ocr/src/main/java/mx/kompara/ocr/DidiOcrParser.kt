package mx.kompara.ocr

import mx.kompara.parsers.model.OfferCard
import mx.kompara.parsers.model.OfferContentBounds
import java.util.Locale
import kotlin.math.abs

/**
 * Parses a DiDi Conductor (MX) offer card from OCR text blocks. DiDi renders its UI on a Flutter
 * SurfaceView (design doc §7), so there is no accessibility text — we read the screen-capture OCR
 * output instead. Validated against real captured cards (2026-06-11).
 *
 * Strategy (geometry + pattern, never absolute coordinates):
 * - **Fare**: the `$NNN.NN` rendered far larger than anything else — pick the currency match in the
 *   tallest block above the legs. This separates the real fare ("$132.59") from the small dynamic-fare
 *   line ("$13.87 de tarifa base dinámica"). An "Aceptar $X" button must agree with it ([extractFare]).
 * - **Pickup / trip**: the two `Nmin (X.Ykm)` lines, top-to-bottom: first is pickup, second is trip.
 * - **Payment / surge**: keyword presence.
 *
 * Recognition uses the route lines and offer action independently of fare/time extraction, so a
 * recognized card can show Sin lectura or Falta tiempo. Known two-leg offers carry estimated driver
 * payment; other recognized shapes keep an unconfirmed payment basis.
 */
class DidiOcrParser {

    // A bare "$" fare. The OS chooses this parser; rate/bonus context still cannot supply payment.
    private val fareRegex = Regex("""(?<![A-Za-z])\$\s*([0-9][0-9,]*\.[0-9]{2})""")
    private val acceptRegex = Regex("""Aceptar\s*\$\s*([0-9][0-9,]*\.[0-9]{2})""", RegexOption.IGNORE_CASE)
    // Distance leg: "6min (1.2km)" OR short pickups in meters "5min (862m)".
    private val legRegex =
        Regex("""(?:([0-9]+)\s*min\s*)?\(\s*([0-9]+(?:[.,][0-9]+)?)\s*(km|m)\b""", RegexOption.IGNORE_CASE)
    private val surgeRegex = Regex("""[0-9]+(?:\.[0-9]+)?\s*x\b""", RegexOption.IGNORE_CASE)

    fun parse(blocks: List<OcrBlock>): OfferCard? {
        if (!hasCardSignature(blocks)) return null
        val legs = extractLegs(blocks)
        val fareHit = extractFare(blocks, legs.firstOrNull()?.bounds)
        val pickup = legs.getOrNull(0)
        val trip = legs.getOrNull(1)

        val text = blocks.joinToString(" ") { it.text }
        val payment = when {
            text.contains("Tarjeta", ignoreCase = true) -> "tarjeta"
            text.contains("Efectivo", ignoreCase = true) -> "efectivo"
            else -> null
        }
        val bid = text.contains("Pon Tu Precio", ignoreCase = true)
        val surge = text.contains("dinámica", ignoreCase = true) ||
            text.contains("dinamica", ignoreCase = true) ||
            surgeRegex.containsMatchIn(text)

        return OfferCard(
            platform = DIDI_PACKAGE,
            variant = if (bid) "bid" else if (surge) "surge" else null,
            fare = fareHit?.value,
            captureSource = "OCR",
            // The existing two-leg standard/surge/bid offers quote estimated driver payment.
            paymentBasis = if (legs.size >= 2) "DRIVER_PAYMENT" else "UNCONFIRMED",
            pickupDistanceKm = pickup?.km,
            pickupEtaMin = pickup?.min,
            tripDistanceKm = trip?.km,
            tripDurationMin = trip?.min,
            surge = surge,
            paymentType = payment,
            raw = fareHit?.value?.let { mapOf("fare" to String.format(Locale.US, "%.2f", it)) } ?: emptyMap(),
            contentBounds = unionBounds(fareHit?.bounds, pickup?.bounds, trip?.bounds),
            fareBounds = visibleFareBounds(blocks, legs.firstOrNull()?.bounds?.top),
            instanceEvidence = instanceEvidence(blocks, blocks),
        )
    }

    /** Missing fields keep a card visible; Uber signatures and zero wallet pills never claim DiDi. */
    fun hasCardSignature(blocks: List<OcrBlock>): Boolean {
        val text = blocks.joinToString(" ") { it.text }
        if (Regex("""MX[N$]|\bUber\w*""", RegexOption.IGNORE_CASE)
                .containsMatchIn(text)) return false
        // Any amount where a fare stands, agreed or withheld and above the legs or not: presence never
        // depends on which reading of the price wins. A fare supplement's amount is a card's, never its fare.
        val amount = extractFare(blocks, firstLeg = null) != null || blocks.any { b ->
            isFareSupplement(b, blocks) && fareRegex.findAll(b.text).any {
                (it.groupValues[1].replace(",", "").toDoubleOrNull() ?: 0.0) > 0.0
            }
        }
        val legs = extractLegs(blocks)
        val action = Regex("""\bAceptar\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        // The wallet is independent of an offer's price; retain C4 when the action/route identify it.
        if (!amount && !(action && (legs.size >= 2 || text.contains("DiDi", ignoreCase = true))) &&
            blocks.any { b -> fareRegex.findAll(b.text).any {
                it.groupValues[1].replace(",", "").toDoubleOrNull() == 0.0
            } }) return false
        return (amount && legs.isNotEmpty()) || (action && legs.size >= 2) ||
            (action && text.contains("DiDi", ignoreCase = true))
    }

    /** [value] null: the button and the headline disagree, so this frame's fare is withheld. */
    private data class FareHit(val value: Double?, val bounds: OcrBounds)

    private val rateContext = Regex("""/\s*km\b|\bkm\s+est\b|\best\.""", RegexOption.IGNORE_CASE)

    /**
     * A line under the headline naming an amount of its own (S25 captures): "$13.87 de tarifa base dinámica",
     * "$30.46 de tarifa Más Rápido", "$21.00 adicionales".
     */
    private val fareSupplement = Regex("""tarifa base|de\s+tarifa|adicional""", RegexOption.IGNORE_CASE)

    /**
     * An amount on a fare supplement's row: never the fare or where it is drawn, yet card evidence. The row decides, not
     * the box: OCR can cut the line between its amount and its words (Codex reader 2, blocker 3).
     */
    private fun isFareSupplement(block: OcrBlock, blocks: List<OcrBlock>) = fareSupplement.containsMatchIn(row(block, blocks))

    /** Never the fare or where it is drawn ([extractFare], [visibleFareBounds]): a fare supplement, a bonus, a "+" amount. */
    private fun isSupplement(block: OcrBlock, blocks: List<OcrBlock>) = isFareSupplement(block, blocks) ||
        block.text.contains("bono", ignoreCase = true) || block.text.trimStart().startsWith("+")

    /** Currency and rate suffixes can be separate OCR boxes; inspect the visual row as Uber does. */
    private fun isRate(block: OcrBlock, blocks: List<OcrBlock>) = rateContext.containsMatchIn(row(block, blocks))

    /** The text of [block]'s visual row: the boxes overlapping it by at least half the shorter one's height. */
    private fun row(block: OcrBlock, blocks: List<OcrBlock>): String {
        val a = block.bounds
        return blocks.filter { other ->
            val b = other.bounds
            val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            other == block || overlap >= minOf(a.bottom - a.top, b.bottom - b.top) * 0.5
        }.sortedBy { it.bounds.left }.joinToString(" ") { it.text }
    }

    /**
     * The amount on the "Aceptar $X" button and the headline, the fare rendered far taller than any other
     * currency text, are two readings of one price. Both read: they agree, or this frame's fare is withheld
     * (review A-03: one dropped digit on either would otherwise paint at once, and a first reveal is one
     * frame). One read: that one. The headline stands above the first leg ([firstLeg]) or, with no leg
     * read, above the button: below them sit the higher counter-offer prices of "Pon Tu Precio". It also
     * stands in the card's own column, over the first leg or the button: a sliding "Pon Tu Precio" carousel
     * shows the next card's headline beside this one. Neither anchor: the tallest amount anywhere.
     * A non-positive fare is never a real offer — it's the "$0.00" wallet/earnings pill (or Kompara's own
     * "$0.00/km" chip text self-captured). Reject ≤0 in BOTH readings so the frame reads as "no card"
     * instead of emitting a $0 verdict (the cross-app $0.00 chip bug).
     */
    private fun extractFare(blocks: List<OcrBlock>, firstLeg: OcrBounds?): FareHit? {
        val paymentBlocks = blocks.filterNot { isRate(it, blocks) }
        fun amount(m: MatchResult) = m.groupValues[1].replace(",", "").toDoubleOrNull()?.takeIf { it > 0.0 }
        val button = paymentBlocks.firstNotNullOfOrNull { b ->
            acceptRegex.find(b.text)?.let(::amount)?.let { FareHit(it, b.bounds) }
        }
        val above = firstLeg?.top ?: button?.bounds?.top
        val column = listOfNotNull(firstLeg, button?.bounds)
        val headline = paymentBlocks
            .filterNot { acceptRegex.containsMatchIn(it.text) || isSupplement(it, blocks) }
            .filter { above == null || it.bounds.bottom <= above }
            .filter { b -> column.isEmpty() || column.any { it.left < b.bounds.right && b.bounds.left < it.right } }
            .mapNotNull { b -> fareRegex.find(b.text)?.let(::amount)?.let { FareHit(it, b.bounds) } }
            .maxByOrNull { it.bounds.bottom - it.bounds.top }
        return when {
            button == null -> headline
            headline == null || headline.value == button.value -> button
            else -> button.copy(value = null)
        }
    }

    /**
     * Where the fare is DRAWN, for placement only: the tallest standalone amount above the first
     * leg. Never the "Aceptar $X" button below the legs, whose amount [extractFare] cross-checks
     * against the headline (techdebt 2026-06-15, DiDi Aceptar bounds). This never changes the parsed payment.
     */
    private fun visibleFareBounds(blocks: List<OcrBlock>, firstLegTop: Int?): OfferContentBounds? {
        if (firstLegTop == null) return null
        return blocks.filterNot { isRate(it, blocks) || acceptRegex.containsMatchIn(it.text) || isSupplement(it, blocks) }
            .filter { it.bounds.bottom <= firstLegTop && fareRegex.containsMatchIn(it.text) }
            .maxByOrNull { it.bounds.bottom - it.bounds.top }
            ?.bounds?.let { OfferContentBounds(it.left, it.top, it.right, it.bottom) }
    }

    /**
     * [minToken], [startsBlock] and [printedKm] are the row as read, for [plausibleMinutes] and [extractLegs].
     * [restoredKm] is the km token with the point OCR may have dropped put back; null when it cannot have
     * lost one (a separator, a single digit, metres). [km] is null when the distance is withheld.
     */
    private data class Leg(val min: Double?, val km: Double?, val bounds: OcrBounds, val minToken: String,
        val startsBlock: Boolean, val printedKm: Double, val restoredKm: Double?)

    private fun extractLegs(blocks: List<OcrBlock>): List<Leg> {
        val legs = blocks
            .mapNotNull { b ->
                legRegex.find(b.text)?.let { m ->
                    val normalized = m.groupValues[2].replace(",", ".")
                    // Meters are a genuine integer ("862m" → 0.862 km) — never a dropped decimal.
                    val meters = m.groupValues[3].equals("m", ignoreCase = true)
                    val printed = normalized.toDouble() / if (meters) 1000.0 else 1.0
                    val restored = recoverDroppedDistanceDecimal(normalized).takeIf { !meters && it != normalized }
                    Leg(m.groupValues[1].toDoubleOrNull(), printed, b.bounds, m.groupValues[1],
                        b.text.take(m.range.first).isBlank(), printed, restored?.toDouble())
                }
            }
            .sortedBy { it.bounds.top }
        return legs.map { leg ->
            val min = plausibleMinutes(leg, legs, blocks)
            leg.copy(min = min,
                km = if (leg.restoredKm == null) leg.printedKm else wholeOrRestoredKm(leg.printedKm, leg.restoredKm, min))
        }
    }

    /**
     * A km token of two or more digits with no separator is either whole kilometres, as DiDi prints some
     * cards ("59 min (30 km)"), or a decimal OCR dropped ("50" for 5.0). DiDi prints no total to check it
     * against, so the row's own minutes decide: the one reading at a plausible speed wins. When both are
     * plausible ("29 min (30 km)": 62 or 6.2 km/h), neither is, or the minutes are unread, the distance is
     * withheld: no verdict is painted from a guess (review A-01).
     */
    private fun wholeOrRestoredKm(printed: Double, restored: Double, min: Double?): Double? {
        if (min == null) return null
        return listOf(printed, restored).singleOrNull { kmPerHour(it, min) in MIN_READING_KMH..MAX_LEG_KMH }
    }

    /**
     * On a dimmed card OCR can merge the round row icon into the row as a leading digit (0.2.19:
     * "925 min (7.4 km)" for 25), and DiDi prints no total to check a leg against. Low speed alone is
     * not corruption (a real "2 min (50 m)" is 1.5 km/h): only a leg of at least [QUESTIONED_MIN]
     * minutes implying under [MIN_LEG_KMH] is questioned. An icon-glued row whose minutes begin its
     * block drops that digit when the rest is plausible; any other questioned row's minutes stay
     * unread and its distance stands (unless [wholeOrRestoredKm] must choose it: then it is withheld).
     * An icon already read apart ("9 94 min") is not in the token.
     * Speed uses the distance as printed: a row with no separator ("243min (14km)") is ambiguous
     * and cannot prove its minutes wrong.
     */
    private fun plausibleMinutes(leg: Leg, legs: List<Leg>, blocks: List<OcrBlock>): Double? {
        val min = leg.min ?: return null
        if (min < QUESTIONED_MIN || kmPerHour(leg.printedKm, min) >= MIN_LEG_KMH) return min
        if (!leg.startsBlock || !isIconGlued(leg, legs, blocks)) return null
        return leg.minToken.drop(1).toDouble().takeIf { it >= 1.0 && kmPerHour(leg.printedKm, it) in MIN_LEG_KMH..MAX_LEG_KMH }
    }

    private fun kmPerHour(km: Double, min: Double) = km / (min / 60.0)

    /**
     * The row starts at least half its own height left of the text column: the nearest non-leg text
     * directly below it (its address line, within two row heights), else the other leg's left edge.
     */
    private fun isIconGlued(leg: Leg, legs: List<Leg>, blocks: List<OcrBlock>): Boolean {
        val row = leg.bounds
        val height = row.bottom - row.top
        val addressLine = blocks.filter {
            it.text.isNotBlank() && !legRegex.containsMatchIn(it.text) &&
                it.bounds.top in row.bottom..row.bottom + 2 * height &&
                it.bounds.left < row.right && it.bounds.right > row.left
        }.minByOrNull { it.bounds.top }
        val column = addressLine?.bounds?.left
            ?: legs.filter { it !== leg }.minByOrNull { abs(it.bounds.top - row.top) }?.bounds?.left
            ?: return false
        return column - row.left >= height / 2.0
    }

    /** Union the fare + leg block bounds into the offer-content rect the overlay keeps the chip off. */
    private fun unionBounds(vararg parts: OcrBounds?): OfferContentBounds? {
        val present = parts.filterNotNull()
        if (present.isEmpty()) return null
        return OfferContentBounds(
            left = present.minOf { it.left },
            top = present.minOf { it.top },
            right = present.maxOf { it.right },
            bottom = present.maxOf { it.bottom },
        )
    }

    companion object {
        const val DIDI_PACKAGE = "com.didiglobal.driver"
        private const val QUESTIONED_MIN = 60.0
        private const val MIN_LEG_KMH = 2.0
        private const val MAX_LEG_KMH = 110.0
        /**
         * The slowest plausible reading of a km token without a separator. Real DiDi legs with a separator
         * (June and November S25 captures) run from 6.6 km/h; the restored readings of the three real
         * whole-km offers would run at 1.4 to 3.8 km/h.
         */
        private const val MIN_READING_KMH = 5.0
    }
}
