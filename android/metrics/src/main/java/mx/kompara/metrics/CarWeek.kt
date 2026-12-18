package mx.kompara.metrics

import mx.kompara.data.accounting.BillHolds
import mx.kompara.data.accounting.CostSchedule
import mx.kompara.data.accounting.PeriodWindow
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek

/**
 * The car as a weekly bill (v4 plan 4.5): the weekly amount, whole, against the week's
 * contribution. Nothing is charged per day and no figure subtracts it; it is only drawn on the week.
 */
data class CarWeek(
    /** The weekly bill in force that week (S-026: the earlier car amount plus the fixed expenses); null when none or zero. */
    val bill: BigDecimal?,
    /** Monday … Sunday contribution (fares − gasoline and wear); null for a day not yet elapsed. */
    val days: List<BigDecimal?>,
    /** What [bill] holds, for its name ("El coche", "El celular", "El coche y el celular"). */
    val holds: BillHolds = BillHolds.CAR,
) {
    val earned: BigDecimal get() = days.fold(BigDecimal.ZERO) { sum, day -> sum.add(day ?: BigDecimal.ZERO) }

    /**
     * "Cubierto el martes": the first day from which the week's running total never falls below the
     * bill again; null while the running total is under it, even after it once reached it.
     *
     * TD-V4-80: the one place covered, "Te faltan" and "Tuyo" are decided, on both sides rounded to the centavo (half up).
     * A trip's contribution uses the cost per km already rounded, so a week that earns exactly its bill can sit a residue
     * under it; the contributions themselves are not changed.
     */
    val coveredOn: DayOfWeek? get() {
        val bill = bill?.centavos() ?: return null
        var total = BigDecimal.ZERO
        var from: DayOfWeek? = null
        days.forEachIndexed { i, day ->
            total = total.add(day ?: BigDecimal.ZERO)
            from = if (total.centavos() < bill) null else from ?: DayOfWeek.of(i + 1)
        }
        return from
    }

    /** "Te faltan" / "Te faltaron": bill − earned, while not covered. */
    val missing: BigDecimal? get() = bill?.takeIf { coveredOn == null }?.subtract(earned)

    /** "Tuyo": earned − bill, once covered; never negative (covered can be a residue under the bill). */
    val yours: BigDecimal? get() = bill?.takeIf { coveredOn != null }?.let { earned.subtract(it).max(BigDecimal.ZERO) }

    private fun BigDecimal.centavos(): BigDecimal = setScale(2, RoundingMode.HALF_UP)

    companion object {
        /** The bill in force on the week's last elapsed day ([CostSchedule.billAt]) applies to the whole week. */
        fun of(costs: CostSchedule, week: PeriodWindow, days: List<BigDecimal?>): CarWeek {
            val bill = costs.billAt(week.elapsedEnd)
            return CarWeek(bill.total.takeIf { it.signum() > 0 }, days, bill.holds ?: BillHolds.CAR)
        }
    }
}
