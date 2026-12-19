package mx.kompara.metrics

import mx.kompara.data.accounting.ExactCostPerKm
import mx.kompara.data.accounting.MONEY_CONTEXT
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import java.math.BigDecimal
import javax.inject.Inject

/**
 * Complete legs only; no unit substitution, commission guess or fixed car allocation. The verdict
 * judges the rate in [RateBasis] (net or gross) against limits kept in that basis; only a
 * DRIVER_PAYMENT fare is judged in either basis, and a missing cost blocks only a NET verdict.
 */
class NetProfitEngine @Inject constructor() {
    fun evaluate(offer: TripOffer, costProfile: CostProfile, threshold: PlatformThreshold,
        preferredMetric: PreferredMetric = PreferredMetric.DEFAULT, rateBasis: RateBasis = RateBasis.DEFAULT): OfferMetrics {
        val fuel = costProfile.fuelCostPerKm.takeIf { it.isFinite() && it >= 0 }?.toBigDecimal()
        val wear = costProfile.maintenancePerKm.takeIf { it.isFinite() && it >= 0 }?.toBigDecimal()
        return evaluate(offer, fuel?.let { wear?.add(it) }, threshold, preferredMetric, rateBasis)
    }

    /**
     * [exactCost] is [costPerKm] before rounding ([mx.kompara.data.accounting.RunningCostInputs.exactCostPerKm]); the
     * verdict compares limits with it (B-02). A decimal cost is its own exact value.
     */
    fun evaluate(offer: TripOffer, costPerKm: BigDecimal?, threshold: PlatformThreshold,
        preferredMetric: PreferredMetric = PreferredMetric.DEFAULT, rateBasis: RateBasis = RateBasis.DEFAULT,
        exactCost: ExactCostPerKm? = costPerKm?.let { ExactCostPerKm(it, BigDecimal.ONE) }): OfferMetrics {
        fun valid(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }?.toBigDecimal()
        val fields = linkedMapOf("fareMxn" to valid(offer.fareMxn), "pickupKm" to valid(offer.pickupKm),
            "pickupMin" to valid(offer.pickupMin), "tripKm" to valid(offer.tripKm), "tripMin" to valid(offer.tripMin))
        val missing = fields.filterValues { it == null }.keys.toList()
        fun sum(a: String, b: String): BigDecimal? = fields[a]?.let { x -> fields[b]?.add(x) }
        fun rate(value: BigDecimal?, denominator: BigDecimal?): BigDecimal? =
            if (value != null && denominator != null && denominator.signum() > 0) value.divide(denominator, MONEY_CONTEXT) else null
        val km = sum("pickupKm", "tripKm")
        val minutes = sum("pickupMin", "tripMin")
        val gross = fields["fareMxn"]
        val cost = costPerKm?.takeIf { it.signum() >= 0 }
        val driverPayment = offer.paymentBasis == "DRIVER_PAYMENT"
        val net = if (driverPayment && cost != null && km != null) gross?.subtract(cost.multiply(km)) else null
        // B-02: the judged amount over the cost's denominator, exactly: the net (fare × d − n × km) or the fare (over one).
        val exact = exactCost?.takeIf { cost != null }
        val exactNet = exact?.let { e -> km?.let { k -> net?.let { ScaledAmount(requireNotNull(gross).multiply(e.denominator).subtract(e.numerator.multiply(k)), e.denominator) } } }
        val fare = gross?.let { ScaledAmount(it, BigDecimal.ONE) }
        // M1: a rate is that same exact amount over its km or minutes, one division, so it sits where the verdict put it.
        fun judged(value: ScaledAmount?, unit: PreferredMetric): BigDecimal? = value?.let { amount ->
            (if (unit == PreferredMetric.IPK) km else minutes)?.takeIf { it.signum() > 0 }?.let { judgedRate(amount.amount, it.multiply(amount.scale), unit) }
        }
        val netAmount = exactNet ?: net?.let { ScaledAmount(it, BigDecimal.ONE) }
        val perKm = judged(netAmount, PreferredMetric.IPK)
        val perMin = rate(net, minutes)
        val perHour = judged(netAmount, PreferredMetric.IPH)
        val grossPerKm = judged(fare, PreferredMetric.IPK)
        val grossPerHour = judged(fare, PreferredMetric.IPH)
        val judgeNet = rateBasis == RateBasis.NET
        val judgedKm = if (judgeNet) perKm else grossPerKm?.takeIf { driverPayment }
        val judgedHour = if (judgeNet) perHour else grossPerHour?.takeIf { driverPayment }
        val scaled = if (!judgeNet) fare else exactNet
        val kmLevel = judgedKm?.let { classify(scaled, km, PreferredMetric.IPK, threshold.minPerKmMxn, threshold.redPerKmMxn) }
        val hourLevel = judgedHour?.let { classify(scaled, minutes, PreferredMetric.IPH, threshold.minPerHourMxn, threshold.redPerHourMxn) }
        val chosen = if (preferredMetric == PreferredMetric.IPK) kmLevel else hourLevel
        val reason = when {
            gross == null -> "FARE"
            !driverPayment -> "PAYMENT_BASIS"
            (km == null && (judgeNet || preferredMetric == PreferredMetric.IPK)) ||
                (preferredMetric == PreferredMetric.IPK && km != null && km.signum() <= 0) -> "DISTANCE"
            judgeNet && cost == null -> "COST"
            preferredMetric == PreferredMetric.IPH && (minutes == null || minutes.signum() <= 0) -> "TIME"
            chosen == null -> "LIMITS"
            else -> null
        }
        val verdict = Verdict(level = chosen ?: VerdictLevel.UNKNOWN, unavailableReason = reason,
            netPerKm = perKm?.toDouble(), netPerHourEquivalent = perHour?.toDouble(), netProfitMxn = net?.toDouble(),
            grossPerKm = grossPerKm?.toDouble(), missingInputs = missing, netPerKmLevel = kmLevel,
            netPerHourLevel = hourLevel, preferredMetric = preferredMetric, rateBasis = rateBasis,
            goal = (if (preferredMetric == PreferredMetric.IPK) threshold.minPerKmMxn else threshold.minPerHourMxn).takeIf { it.isFinite() }?.toBigDecimal(),
            minimum = (if (preferredMetric == PreferredMetric.IPK) threshold.redPerKmMxn else threshold.redPerHourMxn).takeIf { it.isFinite() }?.toBigDecimal())
        return OfferMetrics(gross?.toDouble(), net?.toDouble(), km?.toDouble(), minutes?.toDouble(),
            grossPerKm?.toDouble(), rate(gross, minutes)?.toDouble(), perKm?.toDouble(), perMin?.toDouble(),
            perHour?.toDouble(), verdict, net?.toPlainString(), perKm?.toPlainString(), perHour?.toPlainString(),
            grossPerHour?.toDouble(), km?.toPlainString(), minutes?.toPlainString())
    }

    private fun classify(amount: ScaledAmount?, denominator: BigDecimal?, unit: PreferredMetric, goal: Double, minimum: Double): VerdictLevel? {
        if (amount == null || denominator == null || !goal.isFinite() || !minimum.isFinite() || minimum < 0 || minimum >= goal) return null
        return when {
            amount.reaches(goal.toBigDecimal(), denominator, unit) -> VerdictLevel.GREEN
            amount.reaches(minimum.toBigDecimal(), denominator, unit) -> VerdictLevel.YELLOW
            else -> VerdictLevel.RED
        }
    }
}

/**
 * B-02: a judged amount as [amount] ÷ [scale] ([scale] > 0), so a limit is compared without dividing: the rate per km
 * of a positive [denominator], or per hour of [denominator] minutes, is at least [limit] when
 * [amount] (× 60 per hour) ≥ [limit] × [denominator] × [scale]. [CounterOffers] checks its fares through this too.
 */
internal class ScaledAmount(val amount: BigDecimal, val scale: BigDecimal) {
    fun reaches(limit: BigDecimal, denominator: BigDecimal, unit: PreferredMetric): Boolean =
        (if (unit == PreferredMetric.IPK) amount else amount.multiply(BigDecimal(60))) >= limit.multiply(denominator).multiply(scale)
}

/**
 * The rate the engine reports: [amount] (the net or the fare) per km of a positive [denominator], or
 * per hour of [denominator] minutes. Limits are compared with [ScaledAmount], without this division.
 */
internal fun judgedRate(amount: BigDecimal, denominator: BigDecimal, unit: PreferredMetric): BigDecimal =
    (if (unit == PreferredMetric.IPK) amount else amount.multiply(BigDecimal(60))).divide(denominator, MONEY_CONTEXT)
