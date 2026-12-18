package mx.kompara.ui.stats

import mx.kompara.data.accounting.MONEY_CONTEXT
import mx.kompara.data.model.Platform
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.metrics.DriverSlices
import mx.kompara.metrics.HourBlock
import mx.kompara.metrics.SliceTotals
import mx.kompara.ui.format.Formatters
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek

/** A sentence with one emphasised run, as the kit's `<b>`: [lead], then [strong] in bold, then [tail]. */
data class Emphasis(val lead: String, val strong: String = "", val tail: String = "") {
    val text: String get() = lead + strong + tail
}

/**
 * One group of a Comparar · Tú chart (K1). [fraction] is of the best group's rate; null draws a hairline
 * (under 3 trips, or no rate in this basis). [value] is printed only where the kit prints it.
 */
data class TuBar(val label: String, val fraction: Float?, val value: String?, val best: Boolean = false, val low: Boolean = false)

/** One drawn group as the chart is read aloud: its [key] (platform, weekday or hour block name), name and printed rate. */
data class TuReading(val key: String, val name: String, val value: String)

/**
 * What a question's sentence states, part by part, each as the sentence prints it (S-025: Pregúntale a Kompara sends
 * these, so it never compares figures itself). [best] leads, by [gap] over [worst]; [same] pay the same; [only] is the one
 * app with trips. Null parts are not in the sentence.
 */
data class TuClaim(val best: String? = null, val worst: String? = null, val gap: String? = null, val same: String? = null,
    val only: String? = null)

/**
 * One question of K1: its sentence, its chart and the chart's accessible reading ([readings], joined). [claim] is null when
 * the sentence says the groups cannot be compared yet.
 */
data class TuQuestion(val finding: String, val bars: List<TuBar>, val readings: List<TuReading>, val claim: TuClaim?) {
    val description: String get() = readings.joinToString(", ") { "${it.name} ${it.value}" }
}

/** Comparar · Tú (plan 4.6): the driver's own taken trips of the last 28 days, compared with each other. */
sealed interface TuPresentation {
    /** K2: under [DriverSlices.MIN_TRIPS_TO_COMPARE] taken trips in the window, which ends yesterday (C-10). */
    data class Gathering(val trips: Int) : TuPresentation {
        val line: Emphasis get() = Emphasis("Con ${DriverSlices.MIN_TRIPS_TO_COMPARE} viajes empezamos a comparar tus apps, " +
            "tus días y tus horas. Llevas ", "$trips", " hasta ayer. Los de hoy se suman mañana.")
        val progress: Float get() = (trips.toFloat() / DriverSlices.MIN_TRIPS_TO_COMPARE).coerceIn(0f, 1f)
    }

    /** K1, in the driver's unit and basis. */
    data class Ready(val header: String, val apps: TuQuestion, val days: TuQuestion, val hours: TuQuestion) : TuPresentation

    companion object {
        private val dayLetters = listOf("L", "M", "M", "J", "V", "S", "D")
        private val dayNames = listOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")

        fun of(slices: DriverSlices, unit: PreferredMetric, basis: RateBasis): TuPresentation {
            if (!slices.ready) return Gathering(slices.trips)
            val perKm = unit == PreferredMetric.IPK
            val gross = basis == RateBasis.GROSS
            val per = if (perKm) "por km" else "por hora"
            // In bruto the trips pay ("te paga"); in neto they leave ("te deja"), as the chip's word says.
            val leaves = if (gross) "te paga" else "te deja"
            val leavesMany = if (gross) "te pagan" else "te dejan"
            val chart = TuChart(unit, basis)

            val apps = slices.byApp.entries.sortedBy { (app, _) -> Platform.entries.indexOfFirst { it.name == app }.let { if (it < 0) Int.MAX_VALUE else it } }
            val appChart = chart.rank(apps.map { appName(it.key) }, apps.map { it.value }, labelAll = true, labelLow = false)
            val appOrder = appChart.bars.indices.sortedWith(compareBy<Int> { appChart.printed[it] == null }.thenByDescending { appChart.printed[it] })
            val appBars = appOrder.map { appChart.bars[it] }
            val appGap = appChart.gap
            val appClaim = when {
                apps.size == 1 -> TuClaim(only = appName(apps.single().key))
                appGap == null -> null
                appGap.signum() == 0 -> TuClaim(same = together(appChart.drawnLabels))
                else -> TuClaim(best = appChart.bestLabel, gap = chart.show(appGap))
            }
            val appFinding = when {
                appClaim == null -> "Aún no podemos comparar tus apps."
                appClaim.only != null -> "Solo tienes viajes de ${appClaim.only} en estas semanas."
                appClaim.same != null -> "${appClaim.same} $leavesMany lo mismo $per."
                else -> "${appClaim.best} $leaves ${appClaim.gap} más $per."
            }

            val days = DayOfWeek.entries.map { slices.byWeekday[it] }
            val dayChart = chart.rank(dayLetters, days, labelAll = false, labelLow = true)
            val dayGap = dayChart.gap
            // The days sentence says its unit, as the apps sentence does (C-10: K1 drew the per-km one without it).
            val dayPer = " $per"
            val dayClaim = when {
                dayGap == null -> null
                dayGap.signum() == 0 && dayChart.drawn >= 3 -> TuClaim(same = "Todos tus días")
                dayGap.signum() == 0 -> TuClaim(same = together(dayChart.drawnIndices.map { "el ${dayNames[it]}" }).replaceFirstChar { it.uppercase() })
                else -> TuClaim(best = dayNames[dayChart.best!!], worst = dayNames[dayChart.worst!!], gap = chart.show(dayGap))
            }
            val dayFinding = when {
                dayClaim == null -> "Aún no podemos comparar tus días."
                dayClaim.same != null -> "${dayClaim.same} $leavesMany lo mismo$dayPer."
                else -> "El ${dayClaim.best} $leaves ${dayClaim.gap} más$dayPer que el ${dayClaim.worst}."
            }

            val blocks = HourBlock.entries
            val hourChart = chart.rank(blocks.map { "${it.fromHour}–${it.untilHour}" }, blocks.map { slices.byHourBlock[it] }, labelAll = false, labelLow = false)
            // Blocks that print the best figure are all named, in the order of the day.
            val hourClaim = if (hourChart.drawn < 2) null else {
                val bestHours = hourChart.drawnIndices.filter { hourChart.printed[it]!!.compareTo(hourChart.printed[hourChart.best!!]) == 0 }
                TuClaim(best = together(bestHours.mapIndexed { i, b -> blockName(blocks[b]).let { if (i == 0) it else it.replaceFirstChar(Char::lowercase) } }))
            }
            val hourFinding = if (hourClaim == null) "Aún no podemos comparar tus horas." else "${hourClaim.best} es cuando más $leaves."

            return Ready("Tus viajes · últimas 4 semanas, hasta ayer · $per, ${if (gross) "bruto" else "neto"}",
                // Read aloud in the order drawn, best first; every drawn app prints its rate.
                TuQuestion(appFinding, appBars, appOrder.filter { appChart.bars[it].value != null }
                    .map { TuReading(apps[it].key, appChart.bars[it].label, appChart.bars[it].value!!) }, appClaim),
                TuQuestion(dayFinding, dayChart.bars, chart.readings(DayOfWeek.entries.map { it.name }, dayNames, dayChart), dayClaim),
                TuQuestion(hourFinding, hourChart.bars, chart.readings(blocks.map { it.name }, blocks.map(::blockName), hourChart), hourClaim))
        }

        private fun blockName(block: HourBlock) = "De ${block.fromHour} a ${block.untilHour} h"

        private fun together(names: List<String>) = if (names.size == 1) names.single() else names.dropLast(1).joinToString(", ") + " y " + names.last()
    }
}

/** Ranks groups by their printed rate (differences come from the printed figures) and scales bars to the best raw rate. */
private class TuChart(private val unit: PreferredMetric, private val basis: RateBasis) {
    private val scale = if (unit == PreferredMetric.IPK) 2 else 0

    fun show(value: BigDecimal): String = if (scale == 2) Formatters.formatMxn(value) else Formatters.formatMxnWhole(value)

    /** [worst] is null when every drawn group prints the same figure. */
    class Ranked(val labels: List<String>, val bars: List<TuBar>, val printed: List<BigDecimal?>, val best: Int?, val worst: Int?) {
        val drawn: Int get() = printed.count { it != null }
        val drawnIndices: List<Int> get() = printed.indices.filter { printed[it] != null }
        val drawnLabels: List<String> get() = labels.filterIndexed { i, _ -> printed[i] != null }
        val bestLabel: String get() = labels[best!!]
        /** Best minus worst printed figure; null under two drawn groups. */
        val gap: BigDecimal? get() = if (drawn < 2) null else worst?.let { printed[best!!]!!.subtract(printed[it]!!) } ?: BigDecimal.ZERO
    }

    fun rank(labels: List<String>, groups: List<SliceTotals?>, labelAll: Boolean, labelLow: Boolean): Ranked {
        val rates = groups.map { group -> group?.takeIf { it.drawable }?.rate(unit, basis) }
        val printed = rates.map { it?.setScale(scale, RoundingMode.HALF_UP) }
        val drawn = printed.indices.filter { printed[it] != null }
        val best = drawn.maxByOrNull { printed[it]!! }
        val worst = drawn.minByOrNull { printed[it]!! }?.takeIf { it != best }
        val top = best?.let { rates[it] }
        val bars = labels.mapIndexed { i, label ->
            val rate = rates[i]
            val fraction = rate?.let { if (top!!.signum() > 0) it.divide(top, MONEY_CONTEXT).toFloat().coerceIn(0f, 1f) else 0f }
            val labelled = rate != null && (labelAll || i == best || (labelLow && i == worst))
            TuBar(label, fraction, if (labelled) show(rate!!) else null, best = i == best, low = i == worst)
        }
        return Ranked(labels, bars, printed, best, worst)
    }

    fun readings(keys: List<String>, names: List<String>, ranked: Ranked): List<TuReading> = names.indices.filter { ranked.printed[it] != null }
        .map { TuReading(keys[it], names[it], show(ranked.printed[it]!!)) }
}
