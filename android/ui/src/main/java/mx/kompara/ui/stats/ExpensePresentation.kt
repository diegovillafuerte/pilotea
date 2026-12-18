package mx.kompara.ui.stats

import mx.kompara.data.accounting.*
import mx.kompara.ui.format.Formatters
import java.math.BigDecimal
import java.time.LocalDate

/**
 * S-026: the weekly bill's name by what it holds, the one place Semana and Ajustes get it. [bare] drops the articles
 * for J1's summary ("coche $1,500 a la semana").
 */
fun billName(holds: BillHolds, bare: Boolean = false): String = when (holds) {
    BillHolds.CAR -> if (bare) "coche" else "El coche"
    BillHolds.PHONE -> if (bare) "celular" else "El celular"
    BillHolds.CAR_AND_PHONE -> if (bare) "coche y celular" else "El coche y el celular"
}

/** Semana's covered bill: "El coche, cubierto el martes"; two things are "cubiertos". */
fun billCovered(holds: BillHolds, day: String): String =
    "${billName(holds)}, ${if (holds == BillHolds.CAR_AND_PHONE) "cubiertos" else "cubierto"} el $day"

fun expenseTitle(category: ExpenseCategory): String = when (category) {
    ExpenseCategory.RENT -> "Renta o crédito"
    ExpenseCategory.INSURANCE -> "Seguro"
    ExpenseCategory.PHONE -> "Celular"
}

fun frequencyWords(frequency: PaymentFrequency): String = when (frequency) {
    PaymentFrequency.WEEK -> "a la semana"
    PaymentFrequency.FORTNIGHT -> "a la quincena"
    PaymentFrequency.MONTH -> "al mes"
    PaymentFrequency.YEAR -> "al año"
}

/** An entry's own amount as typed: whole pesos, or with its cents ("$299.90"). */
fun expenseAmount(amount: BigDecimal): String =
    if (amount.stripTrailingZeros().scale() <= 0) Formatters.formatMxnWhole(amount) else Formatters.formatMxn(amount)

/** A Tus costos row: "$900 al mes · Qualitas", or "Agregar" when nothing is in force. */
fun expenseRow(entry: ExpenseVersion?): String {
    val amount = entry?.amount ?: return "Agregar"
    return "${expenseAmount(amount)} ${frequencyWords(entry.frequency!!)}" + (entry.provider?.let { " · $it" } ?: "")
}

/** J3's fixed costs (S-026), for the screen and its fixture alike. */
data class FixedCostRows(
    val expenses: Map<ExpenseCategory, String>,
    /** The earlier row's own value: "$1,500 a la semana" or "Sin agregar". */
    val earlier: String,
    /** The earlier row shows only for a driver who has something there ([EarlierCar.present]). */
    val showEarlier: Boolean,
    /** "En total: $1,754 a la semana", the bill today, when above zero. */
    val total: String?,
)

fun fixedCostRows(schedule: CostSchedule, today: LocalDate, earlierPresent: Boolean): FixedCostRows = FixedCostRows(
    ExpenseCategory.entries.associateWith { expenseRow(schedule.expenseAt(it, today)) },
    schedule.carAt(today)?.weeklyMxn?.let { "${Formatters.formatMxnWhole(it)} a la semana" } ?: "Sin agregar",
    earlierPresent,
    schedule.billAt(today).total.takeIf { it.signum() > 0 }?.let { "En total: ${Formatters.formatMxnWhole(it)} a la semana" },
)
