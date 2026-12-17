package mx.kompara.metrics

import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import java.math.BigDecimal

/**
 * The engine's full judgment on an offer: the traffic-light [level] plus the numbers behind it.
 *
 * Carrying both the net rates *and* the gross $/km is deliberate — the overlay's whole pitch is
 * "Uber shows you gross, we show you what's left", so the UI can render the two side by side.
 *
 * [missingInputs] lists unread fields. A missing non-selected time leg does not downgrade a
 * complete per-km judgement; a missing selected denominator produces UNKNOWN with a reason.
 *
 * @property level traffic-light decision
 * @property netPerKm net MXN per total km (pickup + trip), after marginal costs; null if total
 *   distance was unknown
 * @property netPerHourEquivalent net MXN per hour (pickup + trip time), after marginal costs; null
 *   if total time was unknown
 * @property netProfitMxn net MXN for the whole offer (fare − marginal cost over total distance);
 *   null if the fare was missing
 * @property grossPerKm gross MXN per total km, before costs; null if total distance was unknown
 * @property missingInputs names of the inputs that were absent from the [TripOffer]
 * @property netPerKmLevel how the km metric alone classified against its two floors, in
 *   [rateBasis]; null when the rate was untestable. Lets the UI explain *why* the overall light
 *   landed where it did.
 * @property netPerHourLevel same for the hour metric
 * @property preferredMetric which metric's floors decided [level] (B-079). Stamped here so the UI
 *   can never pair the light with the wrong hero figure.
 * @property rateBasis whether [level] judged the net or the gross rate (v4); the limits it was
 *   compared with are in the same basis.
 * @property goal the [preferredMetric] goal [level] was judged against, in [rateBasis]; null when unknown
 * @property minimum the [preferredMetric] minimum, likewise
 */
data class Verdict(
    val level: VerdictLevel,
    val netPerKm: Double?,
    val netPerHourEquivalent: Double?,
    val netProfitMxn: Double?,
    val grossPerKm: Double?,
    val missingInputs: List<String>,
    val netPerKmLevel: VerdictLevel? = null,
    val netPerHourLevel: VerdictLevel? = null,
    val preferredMetric: PreferredMetric = PreferredMetric.DEFAULT,
    val unavailableReason: String? = null,
    val rateBasis: RateBasis = RateBasis.DEFAULT,
    val goal: BigDecimal? = null,
    val minimum: BigDecimal? = null,
) {
    /** B-11: the limit [level] puts the judged rate under (the minimum for red, the goal for yellow), so no figure prints it. */
    val under: BigDecimal? get() = when (level) {
        VerdictLevel.RED -> minimum
        VerdictLevel.YELLOW -> goal
        else -> null
    }

    /** M1: the limit [level] says the judged rate reached (the goal for green, the minimum for yellow); no figure prints under it. */
    val over: BigDecimal? get() = when (level) {
        VerdictLevel.GREEN -> goal
        VerdictLevel.YELLOW -> minimum
        else -> null
    }
}
