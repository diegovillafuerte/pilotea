package mx.kompara.ui.ask

import mx.kompara.data.accounting.CostConfirmation
import mx.kompara.data.accounting.RunningCostMode
import mx.kompara.data.settings.RateBasis
import mx.kompara.data.settings.Settings
import mx.kompara.metrics.DriverSlices
import mx.kompara.metrics.TodayMoneySnapshot
import mx.kompara.metrics.WeekMoneySnapshot
import mx.kompara.metrics.imss.ImssMonth
import mx.kompara.metrics.imss.ImssState
import mx.kompara.sync.ask.AskFact
import mx.kompara.ui.format.Formatters
import mx.kompara.ui.stats.*
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

/**
 * Everything Pregúntale a Kompara draws its facts from (S-025), each read at the instant its own screen reads it.
 * [hasTrips]: at least one trip was ever taken, one whose fare was never read included; without one nothing is sent.
 */
data class AskSources(
    val hasTrips: Boolean,
    val today: TodayMoneySnapshot,
    /** The week in progress, Monday to Sunday. */
    val week: WeekMoneySnapshot,
    val lastWeek: WeekMoneySnapshot,
    /** Comparar · Tú's 28 days before today. */
    val slices: DriverSlices,
    /** IMSS's month in progress, at [imssInstant]. */
    val imss: ImssMonth,
    val settings: Settings,
)

/** The facts sent with a question and what the app has no data for. With no [hasHistory], nothing is sent at all. */
data class AskFactSheet(val facts: List<AskFact>, val missing: List<String>, val hasHistory: Boolean) {
    companion object { val NO_HISTORY = AskFactSheet(emptyList(), emptyList(), hasHistory = false) }
}

/**
 * The one place a question's facts are built (S-025): what Ganancias (Hoy, Ayer, Semana and its weekly bill), Comparar · Tú,
 * IMSS and Ajustes show, each value taken from the presentation those screens draw ([DayPresentation], [WeekPresentation],
 * [TuPresentation], [ImssPresentation], [ThresholdEditor], [Formatters]), never computed again, so a fact cannot differ
 * from its screen. Comparisons and "best" claims are facts of their own, as the screens state them: the model is told
 * never to compare figures itself. A fact is sent only when its screen shows that figure in that state: a fare never read
 * is said as the screen says it (a missing fare), never as $0. Nothing about a single offer or trip, no address,
 * passenger, id or time of a trip.
 */
object AskFacts {
    private val spanish = Locale.forLanguageTag("es-MX")
    private val dayIds = mapOf(DayOfWeek.MONDAY to "lunes", DayOfWeek.TUESDAY to "martes", DayOfWeek.WEDNESDAY to "miercoles",
        DayOfWeek.THURSDAY to "jueves", DayOfWeek.FRIDAY to "viernes", DayOfWeek.SATURDAY to "sabado", DayOfWeek.SUNDAY to "domingo")

    fun of(sources: AskSources): AskFactSheet {
        if (!sources.hasTrips) return AskFactSheet.NO_HISTORY
        val facts = mutableListOf<AskFact>()
        val missing = mutableListOf<String>()
        fun fact(id: String, label: String, value: String?) { if (value != null) facts += AskFact(id, label, value) }
        val settings = sources.settings
        val cost = sources.today.today.activeCost

        // Ganancias · Hoy (L1), and the day before as its own screen shows it (L6).
        val day = DayPresentation(sources.today.today, settings)
        fact("hoy.fecha", "La fecha de hoy", day.title)
        fact("manana.dia", "Qué día es mañana", day.date.plusDays(1).dayOfWeek.getDisplayName(TextStyle.FULL, spanish))
        day(facts, missing, "hoy", "Hoy", day, "Hoy llevas: lo que pagaron tus viajes de hoy, ya restados ${running(day.money)}")
        val yesterday = DayPresentation(sources.today.yesterday, settings)
        fact("ayer.fecha", "La fecha de ayer", yesterday.title)
        day(facts, missing, "ayer", "Ayer", yesterday, "Ayer ganaste: lo que pagaron tus viajes de ayer, ya restados ${running(yesterday.money)}")

        // Ganancias · Semana (L5): the week in progress, its days, its best day and the weekly bill's bar.
        val week = WeekPresentation(sources.week)
        fact("semana.fechas", "La semana en curso, de lunes a domingo", week.title)
        week(facts, missing, "semana", "Esta semana", week,
            "Esta semana llevas: lo que pagaron tus viajes, ya restados ${running(week.money)}; no resta tus gastos fijos")
        // A day whose taken trips had no fare read: its bar says the missing fare, never its $0 (GananciasScreen's WeekBars).
        week.bars.filter { it.elapsed }.forEach { bar ->
            val title = bar.date.dayTitle(bar.date).replaceFirstChar { it.lowercase(spanish) }
            if (bar.unread == null) fact("semana.dia.${dayIds.getValue(bar.date.dayOfWeek)}", "Esta semana, lo que dejó el $title", bar.value)
            else missing += "Esta semana, el $title: ${bar.unread}"
        }
        fact("semana.mejor_dia", "Esta semana, el día que más dejó", week.bars.firstOrNull { it.best }?.let { it.date.dayTitle(it.date) })
        // The bar's two sides, label and figure as drawn: "El coche, cubierto el martes $1,500 · Tuyo $4,980" or
        // "El coche $762 de $1,500 · Te faltan $738".
        week.car?.let { car ->
            if (car.covered) {
                fact("semana.cuenta", "Esta semana, tus gastos fijos de la semana: ${car.label}", car.amount)
                fact("semana.cuenta_resto", "Esta semana: ${car.restLabel}, lo que te queda después de cubrir tus gastos fijos", car.rest)
            } else {
                fact("semana.cuenta", "Esta semana: ${car.label}, lo que llevas de lo que pagas a la semana de gastos fijos", car.amount)
                fact("semana.cuenta_resto", "Esta semana: ${car.restLabel} para cubrir tus gastos fijos", car.rest)
            }
        }
        val lastWeek = WeekPresentation(sources.lastWeek)
        fact("semana_pasada.fechas", "La semana pasada, de lunes a domingo", lastWeek.title)
        week(facts, missing, "semana_pasada", "La semana pasada", lastWeek,
            "La semana pasada ganaste: lo que pagaron tus viajes, ya restados ${running(lastWeek.money)}; no resta tus gastos fijos")

        tu(facts, missing, TuPresentation.of(sources.slices, settings.preferredMetric, settings.rateBasis), settings)
        imss(facts, missing, sources.imss)

        // Ajustes: the cost per km and the weekly bill (J1, Tus costos), the semáforo's two limits (J2).
        val perKm = cost?.inputs?.costPerKm
        val energy = if (cost?.inputs?.mode == RunningCostMode.ELECTRIC) "energía y desgaste" else "gasolina y desgaste"
        fact("costos.por_km", "Lo que te cuesta manejar un km: $energy" +
            if (cost?.confirmation == CostConfirmation.TYPICAL) " (costo típico de un sedán; aún no lo confirmas)" else "",
            perKm?.let(Formatters::formatMxn))
        if (perKm == null) missing += "Tu costo por km no está confirmado"
        sources.week.car.bill?.let { bill ->
            fact("costos.gastos_fijos", "Tus gastos fijos (${billName(sources.week.car.holds, bare = true)}): lo que pagas a la semana",
                Formatters.formatMxnWhole(bill))
        }
        val limits = LimitDraft.from(settings.effectiveThreshold, settings.preferredMetric, settings.rateBasis)
        val unit = unitWords(settings.preferredMetric, settings.rateBasis)
        fact("ajustes.meta", "Tu meta en el semáforo: una oferta arriba de ella sale en verde",
            "${ThresholdEditor.amount(limits.pair.goal, limits.unit)} $unit")
        fact("ajustes.minimo", "Tu mínimo en el semáforo: abajo de él la oferta sale en rojo; entre tu mínimo y tu meta, en amarillo",
            "${ThresholdEditor.amount(limits.pair.minimum, limits.unit)} $unit")

        return AskFactSheet(facts.filter { it.sendable }.distinctBy { it.id }.take(AskFact.MAX_FACTS),
            missing.filter { it.length in 1..AskFact.MAX_LABEL }.distinct().take(AskFact.MAX_MISSING), hasHistory = true)
    }

    /** "gasolina y desgaste" or "energía y desgaste", as the period's own Cómo se calculó names its running cost. */
    private fun running(money: mx.kompara.data.accounting.PeriodMoney) = money.runningLabel().lowercase(spanish)

    /** A day as Ganancias draws it: its figure, trips and hours (the quiet line), and Cómo se calculó's first two rows. */
    private fun day(facts: MutableList<AskFact>, missing: MutableList<String>, id: String, name: String, day: DayPresentation, amountLabel: String) {
        fun fact(suffix: String, label: String, value: String?) { if (value != null) facts += AskFact("$id.$suffix", label, value) }
        if (day.trips == 0) { missing += "$name: ${day.quietLine.replace("\n", ". ")}"; return }
        fact("ganancia", amountLabel, day.amount)
        if (day.amount == null) missing += "$name: ${day.quietLine.replace("\n", ". ")}"
        fact("viajes", "$name: viajes que tomaste", tripsLabel(day.trips))
        fact("horas", "$name: tiempo conectado, según el semáforo", day.online?.takeIf { day.amount != null })
        fact("sin_tarifa", "$name: viajes cuya tarifa no pudimos leer; no cuentan en lo que llevas",
            day.snapshot.unreadFares.takeIf { it > 0 }?.let(::tripsLabel))
        if (day.calculable) day.calculation.rows.take(2).let { (fares, running) ->
            fact("tarifas", "$name: lo que pagaron tus viajes, antes de restar ${running.label.lowercase(spanish)}", fares.value)
            fact("gasolina", "$name: ${running.label.lowercase(spanish)} de tus viajes", running.value)
        }
        if (day.isToday) fact("ofertas", "$name: ofertas que leyó el semáforo", day.rows.size.takeIf { it > 0 }?.toString())
    }

    /** A week as Semana draws it: its figure, its trips and Cómo se calculó's first two rows. */
    private fun week(facts: MutableList<AskFact>, missing: MutableList<String>, id: String, name: String, week: WeekPresentation, amountLabel: String) {
        fun fact(suffix: String, label: String, value: String?) { if (value != null) facts += AskFact("$id.$suffix", label, value) }
        if (week.trips == 0) { missing += "$name: ${week.quietLine}"; return }
        fact("ganancia", amountLabel, week.amount)
        if (week.amount == null) missing += "$name: ${week.quietLine.replace("\n", ". ")}"
        fact("viajes", "$name: viajes que tomaste", tripsLabel(week.trips))
        fact("sin_tarifa", "$name: viajes cuya tarifa no pudimos leer; no cuentan en lo que llevas",
            week.snapshot.unreadFares.takeIf { it > 0 }?.let(::tripsLabel))
        if (week.calculable) week.calculation.rows.take(2).let { (fares, running) ->
            fact("tarifas", "$name: lo que pagaron tus viajes, antes de restar ${running.label.lowercase(spanish)}", fares.value)
            fact("gasolina", "$name: ${running.label.lowercase(spanish)} de tus viajes", running.value)
        }
    }

    /** Comparar · Tú (K1, K2): each drawn group's printed rate and what each sentence states. */
    private fun tu(facts: MutableList<AskFact>, missing: MutableList<String>, tu: TuPresentation, settings: Settings) {
        fun fact(id: String, label: String, value: String?) { if (value != null) facts += AskFact(id, label, value) }
        val window = "Comparar, tus viajes de las últimas 4 semanas hasta ayer"
        when (tu) {
            is TuPresentation.Gathering -> {
                fact("tu.viajes", "$window: cuántos llevas", tu.trips.toString())
                // K2's "Con 30 viajes empezamos a comparar…": the figure as the line writes it, so an answer never writes it.
                fact("tu.viajes_minimo", "Comparar: con cuántos viajes empieza a comparar tus apps, tus días y tus horas",
                    tu.line.lead.removePrefix("Con ").substringBefore(" empezamos"))
                missing += tu.line.text
            }
            is TuPresentation.Ready -> {
                val per = unitWords(settings.preferredMetric, settings.rateBasis)
                val leaves = if (settings.rateBasis == RateBasis.GROSS) "te paga" else "te deja"
                val leavesMany = if (settings.rateBasis == RateBasis.GROSS) "te pagan" else "te dejan"
                // The header's window, "últimas 4 semanas, hasta ayer", so an answer can name it without writing a figure.
                fact("tu.periodo", "Comparar: de qué días son sus cifras", tu.header.split(" · ").getOrNull(1))

                tu.apps.readings.forEach { fact("tu.app.${it.key.lowercase()}", "$window: lo que $leaves ${it.name}, $per", it.value) }
                when (val claim = tu.apps.claim) {
                    null -> missing += tu.apps.finding
                    else -> {
                        fact("tu.app.unica", "$window: la única app con viajes", claim.only)
                        fact("tu.app.iguales", "$window: apps que $leavesMany lo mismo, $per", claim.same)
                        fact("tu.app.mejor", "$window: la app que más $leaves, $per", claim.best)
                        fact("tu.app.ventaja", "$window: cuánto más $leaves ${claim.best}, $per, que la app que menos $leaves", claim.gap)
                    }
                }

                tu.days.readings.forEach {
                    // "los lunes", "los sábados": each weekday of the 4 weeks.
                    val days = if (it.name.endsWith("o")) "${it.name}s" else it.name
                    fact("tu.dia.${dayIds.getValue(DayOfWeek.valueOf(it.key))}", "$window: lo que $leavesMany los $days, $per", it.value)
                }
                when (val claim = tu.days.claim) {
                    null -> missing += tu.days.finding
                    else -> {
                        fact("tu.dia.iguales", "$window: días que $leavesMany lo mismo, $per", claim.same?.replaceFirstChar { it.lowercase(spanish) })
                        fact("tu.dia.mejor", "$window: el día que más $leaves, $per", claim.best)
                        fact("tu.dia.peor", "$window: el día que menos $leaves, $per", claim.worst)
                        fact("tu.dia.ventaja", "$window: cuánto más $leaves el ${claim.best}, $per, que el ${claim.worst}", claim.gap)
                    }
                }

                tu.hours.readings.forEach {
                    fact("tu.hora.${it.key.removePrefix("H").lowercase()}", "$window: lo que $leaves manejar ${it.name.replaceFirstChar { c -> c.lowercase(spanish) }}, $per", it.value)
                }
                when (val claim = tu.hours.claim) {
                    null -> missing += tu.hours.finding
                    else -> fact("tu.hora.mejor", "$window: las horas en que más $leaves, $per", claim.best?.replaceFirstChar { it.lowercase(spanish) })
                }
            }
        }
    }

    /** IMSS (M1, M2): the month, the amount one app has to pay, and each app's amount, pace and what its sentence says. */
    private fun imss(facts: MutableList<AskFact>, missing: MutableList<String>, month: ImssMonth) {
        fun fact(id: String, label: String, value: String?) { if (value != null) facts += AskFact(id, label, value) }
        val view = ImssPresentation.of(month)
        fact("imss.mes", "IMSS: el mes", view.title)
        fact("imss.monto", "IMSS: lo que una app te tiene que pagar en el mes para darte IMSS completo; cada app cuenta por separado", view.need)
        view.empty?.let { missing += "IMSS: $it" }
        view.blocks.zip(month.apps).forEach { (block, app) ->
            val id = "imss.${block.platform.lowercase()}"
            fact("$id.lleva", "IMSS, este mes: lo que te cuenta ${block.name} (tus viajes y los incentivos que escribiste)", block.amount)
            when (app.state) {
                ImssState.OVER -> fact("$id.pasaste", "IMSS, este mes: con ${block.name} ya pasaste este monto, según lo que leímos; confírmalo en el IMSS", view.need)
                ImssState.WILL_REACH -> fact("$id.ritmo", "IMSS: a este ritmo cierras el mes con ${block.name} en unos; así lo alcanzas", block.pace)
                ImssState.WILL_FALL_SHORT -> {
                    fact("$id.ritmo", "IMSS: a este ritmo cierras el mes con ${block.name} en unos; así no lo alcanzas", block.pace)
                    fact("$id.faltaria", "IMSS: a este ritmo, lo que te faltaría con ${block.name}", block.short)
                }
                ImssState.FELL_SHORT -> fact("$id.falto", "IMSS: lo que te faltó con ${block.name}", block.short)
                // M1 prints no sentence (and so no day) before the pace starts: said without a figure.
                ImssState.NO_PACE_YET -> if (month.current && month.today.dayOfMonth < ImssMonth.PACE_FROM_DAY) {
                    missing += "IMSS: todavía es pronto en el mes para calcular a qué ritmo vas"
                }
            }
        }
        view.combined?.let { fact("imss.entre_apps", "IMSS, este mes: lo que llevas entre tus apps; en una sola app ya lo habrías alcanzado", it.strong) }
    }
}
