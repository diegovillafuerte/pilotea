package mx.kompara.metrics

import mx.kompara.data.accounting.RunningCostInputs
import mx.kompara.data.accounting.RunningCostMode
import mx.kompara.data.settings.PlatformThreshold
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * B-02: the engine's verdict and Pon Tu Precio's counter-offers against an independent oracle in exact fractions
 * (BigInteger numerator over denominator, no decimal division anywhere). Includes offers built to land exactly on a
 * limit, per km and per hour, with gas costs whose cost per km has no finite decimal.
 */
class ExactLimitOracleTest {
    private class Q(n: BigInteger, d: BigInteger) : Comparable<Q> {
        val n: BigInteger; val d: BigInteger
        init { val g = n.gcd(d).let { if (d.signum() < 0) it.negate() else it }; this.n = n / g; this.d = d / g }
        operator fun plus(o: Q) = Q(n * o.d + o.n * d, d * o.d)
        operator fun minus(o: Q) = Q(n * o.d - o.n * d, d * o.d)
        operator fun times(o: Q) = Q(n * o.n, d * o.d)
        operator fun div(o: Q) = Q(n * o.d, d * o.n)
        override fun compareTo(other: Q) = (n * other.d).compareTo(other.n * d)
        fun ceil(): BigInteger = n.divide(d).let { if (n.mod(d).signum() != 0 && n.signum() > 0) it + BigInteger.ONE else it }
        val finite: Boolean get() = d.let { var x = it; for (p in listOf(2L, 5L).map { BigInteger.valueOf(it) }) while (x.mod(p).signum() == 0) x /= p; x == BigInteger.ONE }
        fun decimal(): BigDecimal = BigDecimal(n).divide(BigDecimal(d))
        companion object {
            fun of(v: BigDecimal) = if (v.scale() >= 0) Q(v.unscaledValue(), BigInteger.TEN.pow(v.scale())) else Q(v.toBigIntegerExact(), BigInteger.ONE)
            fun of(v: String) = of(BigDecimal(v))
            fun of(v: Double) = of(BigDecimal.valueOf(v))
        }
    }

    private val engine = NetProfitEngine()
    private val costs = listOf(
        RunningCostInputs.TYPICAL, // 24.50 ÷ 12 + 0.80 = 341/120
        RunningCostInputs(RunningCostMode.GAS, BigDecimal("0.65"), BigDecimal("23.99"), BigDecimal("11.5")),
        RunningCostInputs(RunningCostMode.GAS, BigDecimal("1.25"), BigDecimal("25.30"), BigDecimal("7")),
        RunningCostInputs(RunningCostMode.GAS, BigDecimal("0.50"), BigDecimal("22.10"), BigDecimal("9.7")),
    )

    private fun perKm(cost: RunningCostInputs) = Q.of(cost.fuelPricePerLitre!!) / Q.of(cost.kmPerLitre!!) + Q.of(cost.wearPerKm)

    /** The oracle: the exact rate in [unit] and [basis], then the kit's three positions. */
    private fun rate(fare: Q, km: Q, minutes: Q, cost: RunningCostInputs, unit: PreferredMetric, basis: RateBasis): Q {
        val amount = if (basis == RateBasis.NET) fare - perKm(cost) * km else fare
        return if (unit == PreferredMetric.IPK) amount / km else amount * Q.of("60") / minutes
    }
    private fun level(r: Q, goal: Q, minimum: Q) = when {
        r >= goal -> VerdictLevel.GREEN
        r >= minimum -> VerdictLevel.YELLOW
        else -> VerdictLevel.RED
    }
    private fun threshold(unit: PreferredMetric, goal: String, minimum: String) = if (unit == PreferredMetric.IPK)
        PlatformThreshold(goal.toDouble(), 10_000.0, minimum.toDouble(), 9_000.0) else PlatformThreshold(1_000.0, goal.toDouble(), 900.0, minimum.toDouble())

    private data class Case(val fare: String, val km: String, val minutes: String, val cost: RunningCostInputs, val unit: PreferredMetric,
        val basis: RateBasis, val goal: String, val minimum: String)

    /** Offers on a limit: per hour, minutes that make the net exactly L; per km, a fare that does (km a multiple of km per litre). */
    private fun boundaries(): List<Case> {
        val out = mutableListOf<Case>()
        for (cost in costs) {
            val k = Q.of(cost.kmPerLitre!!)
            for (limit in listOf("4.50", "6", "8", "11.50")) for (t in listOf("1", "2", "3.5")) {
                val km = Q.of(t) * k
                val fare = (Q.of(limit) + perKm(cost)) * km
                if (!km.finite || !fare.finite || fare.decimal().scale() > 2) continue
                out += Case(fare.decimal().toPlainString(), km.decimal().toPlainString(), "30", cost, PreferredMetric.IPK, RateBasis.NET,
                    (Q.of(limit) + Q.of("1")).decimal().toPlainString(), limit) // on the minimum
                out += Case(fare.decimal().toPlainString(), km.decimal().toPlainString(), "30", cost, PreferredMetric.IPK, RateBasis.NET,
                    limit, (Q.of(limit) - Q.of("1")).decimal().toPlainString()) // on the goal
            }
            for (fare in listOf("217", "148.50", "96", "333.33", "90.05")) for (km in listOf("40", "12", "22.9", "10.4")) {
                val net = Q.of(fare) - perKm(cost) * Q.of(km)
                for (limit in listOf("50", "100", "150", "200", "240")) {
                    if (net <= Q.of("0")) continue
                    val minutes = net * Q.of("60") / Q.of(limit)
                    if (!minutes.finite || minutes.decimal().scale() > 2) continue
                    out += Case(fare, km, minutes.decimal().toPlainString(), cost, PreferredMetric.IPH, RateBasis.NET, "${limit.toInt() + 50}", limit)
                    out += Case(fare, km, minutes.decimal().toPlainString(), cost, PreferredMetric.IPH, RateBasis.NET, limit, "${limit.toInt() - 25}")
                }
            }
        }
        return out
    }

    private fun sweep(): List<Case> = costs.flatMap { cost ->
        listOf("37", "90.05", "148", "216", "333.33").flatMap { fare -> listOf("1.3", "10.4", "22.9", "40").flatMap { km ->
            listOf("7", "22", "62", "95").flatMap { minutes -> PreferredMetric.entries.flatMap { unit -> RateBasis.entries.map { basis ->
                if (unit == PreferredMetric.IPK) Case(fare, km, minutes, cost, unit, basis, "8", "6")
                else Case(fare, km, minutes, cost, unit, basis, "200", "150")
            } } }
        } }
    }

    @Test fun `the verdict and the counter-offers agree with exact fractions, on the limits included`() {
        val edges = boundaries()
        assertTrue("built ${edges.size} offers exactly on a limit", edges.size >= 40)
        var onLimit = 0
        for (case in edges + sweep()) {
            val unit = case.unit
            val offer = TripOffer("DIDI", case.fare.toDouble(), 0.0, 0.0, case.km.toDouble(), case.minutes.toDouble())
            val m = engine.evaluate(offer, case.cost.costPerKm, threshold(unit, case.goal, case.minimum), unit, case.basis, case.cost.exactCostPerKm)
            val r = rate(Q.of(case.fare), Q.of(case.km), Q.of(case.minutes), case.cost, unit, case.basis)
            if (r.compareTo(Q.of(case.goal)) == 0 || r.compareTo(Q.of(case.minimum)) == 0) onLimit++
            assertEquals("$case rate ${r.n}/${r.d}", level(r, Q.of(case.goal), Q.of(case.minimum)), m.verdict.level)
            // M1: the rate the engine reports for display is the amount it judged, so it sits on the same side of each limit.
            val shown = Q.of(requireNotNull(m.rate(unit, case.basis)))
            assertEquals("$case shown ${shown.decimal().toPlainString()}", m.verdict.level, level(shown, Q.of(case.goal), Q.of(case.minimum)))
            // The smallest whole peso whose exact rate reaches each limit, with the offer's own km and minutes.
            fun oracle(limit: String): Int? {
                if (r >= Q.of(limit)) return null
                var peso = BigInteger.ZERO.max(Q.of(case.fare).ceil())
                while (rate(Q.of(BigDecimal(peso)), Q.of(case.km), Q.of(case.minutes), case.cost, unit, case.basis) < Q.of(limit)) peso += BigInteger.ONE
                return peso.toInt()
            }
            assertEquals("$case counter-offers", CounterOffers(oracle(case.minimum), oracle(case.goal)),
                CounterOffers.of(m, BigDecimal(case.goal), BigDecimal(case.minimum), unit, case.basis, case.cost.exactCostPerKm))
        }
        assertEquals("every built offer is exactly on its limit", edges.size, onLimit)
    }
}
