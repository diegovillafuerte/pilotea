package mx.kompara.ui.ask

import androidx.test.core.app.ApplicationProvider
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.data.settings.Settings
import mx.kompara.sync.ask.AskFact
import mx.kompara.ui.fixtures.GananciasFixture
import mx.kompara.ui.fixtures.ImssFixture
import mx.kompara.ui.fixtures.TuFixture
import mx.kompara.ui.format.Formatters
import mx.kompara.ui.stats.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S-025 (a): for the kit's fixtures, every fact's value is what its screen shows: Ganancias (Hoy, Ayer, Semana and its
 * weekly bill), Comparar · Tú, IMSS and Ajustes, each from the same presentation the screen draws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AskFactsTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val ganancias get() = GananciasFixture(context)
    private val tu get() = TuFixture(context)
    private val imss get() = ImssFixture(context)

    private fun sources(today: String = "L1", ready: Boolean = true, settings: Settings = Settings.DEFAULT, overAmount: Boolean = false) =
        ganancias.let { f ->
            AskSources(f.today(today).hasHistory, f.today(today), f.week("L5").snapshot, f.week("L4").snapshot, if (ready) tu.k1() else tu.k2(),
                if (overAmount) imss.m2() else imss.m1(), settings)
        }
    private fun AskFactSheet.value(id: String) = facts.singleOrNull { it.id == id }?.value
    private fun AskFactSheet.label(id: String) = facts.single { it.id == id }.label

    @Test fun `every fact fits the wire and names nothing of a single trip`() {
        for (sheet in listOf(AskFacts.of(sources()), AskFacts.of(sources("L3", ready = false, overAmount = true)),
            AskFacts.of(sources(settings = Settings.DEFAULT.copy(preferredMetric = PreferredMetric.IPH, rateBasis = RateBasis.GROSS))))) {
            assertTrue(sheet.hasHistory)
            assertTrue(sheet.facts.size in 1..AskFact.MAX_FACTS)
            assertEquals(sheet.facts.size, sheet.facts.map { it.id }.distinct().size)
            sheet.facts.forEach { fact ->
                assertTrue("$fact", fact.sendable)
                assertFalse("$fact carries a brace", '{' in fact.value || '}' in fact.value)
                // No clock time anywhere: nothing dates a single offer or trip.
                assertFalse("$fact names a time of day", Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(fact.label + " " + fact.value))
            }
            assertTrue(sheet.missing.size <= AskFact.MAX_MISSING)
            assertTrue(sheet.missing.all { it.length in 1..AskFact.MAX_LABEL })
        }
    }

    @Test fun `Hoy and Semana are what Ganancias shows`() {
        val sheet = AskFacts.of(sources())
        val day = ganancias.dayPresentation("L1")
        assertEquals("$762", day.amount)
        assertEquals(day.amount, sheet.value("hoy.ganancia"))
        assertEquals("Lunes 19 oct", sheet.value("hoy.fecha")); assertEquals(day.title, sheet.value("hoy.fecha"))
        assertEquals("martes", sheet.value("manana.dia"))
        // The quiet line "6 viajes · 4 h 50 min" holds both.
        assertTrue(day.quietLine.startsWith("${sheet.value("hoy.viajes")} · ${sheet.value("hoy.horas")}"))
        assertEquals("6 viajes", sheet.value("hoy.viajes"))
        assertEquals(day.calculation.rows.map { it.value }.take(2), listOf(sheet.value("hoy.tarifas"), sheet.value("hoy.gasolina")))
        assertEquals(day.rows.size.toString(), sheet.value("hoy.ofertas"))
        assertNull(sheet.value("hoy.sin_tarifa"))
        // Yesterday had no offer: said as missing, no figure invented.
        assertNull(sheet.value("ayer.ganancia")); assertTrue("Ayer: No registramos ofertas este día" in sheet.missing)

        val week = ganancias.week("L5")
        assertEquals(week.title, sheet.value("semana.fechas")); assertEquals("19 – 25 oct · en curso", sheet.value("semana.fechas"))
        assertEquals(week.amount, sheet.value("semana.ganancia"))
        assertEquals(week.calculation.rows.map { it.value }.take(2), listOf(sheet.value("semana.tarifas"), sheet.value("semana.gasolina")))
        assertEquals(week.bars[0].value, sheet.value("semana.dia.lunes"))
        assertNull("a day still to come has no fact", sheet.value("semana.dia.martes"))
        assertEquals("Lunes 19 oct", sheet.value("semana.mejor_dia"))
        // The weekly bill's bar, label and figure as drawn: "El coche  $762 de $1,500 · Te faltan $738".
        val car = week.car!!
        assertEquals(car.amount, sheet.value("semana.cuenta")); assertEquals("$762 de $1,500", sheet.value("semana.cuenta"))
        assertTrue(car.label in sheet.label("semana.cuenta"))
        assertEquals(car.rest, sheet.value("semana.cuenta_resto")); assertTrue(car.restLabel in sheet.label("semana.cuenta_resto"))
        // Last week (L4), and Ganancias' Ajustes row for the same bill.
        val last = ganancias.week("L4")
        assertEquals(listOf(last.title, last.amount, "62 viajes"),
            listOf(sheet.value("semana_pasada.fechas"), sheet.value("semana_pasada.ganancia"), sheet.value("semana_pasada.viajes")))
        assertEquals("$1,500", sheet.value("costos.gastos_fijos"))
    }

    /** GananciasStats' own line about yesterday ("Ayer, lunes 19 oct, ganaste $1,240.") carries the same figure. */
    @Test fun `yesterday is the figure Ganancias states for it`() {
        val sheet = AskFacts.of(sources("L3"))
        val line = ganancias.ganancias("L3").yesterday!!
        assertEquals(line.amount, sheet.value("ayer.ganancia")); assertEquals("$1,240", sheet.value("ayer.ganancia"))
        val past = ganancias.dayPresentation("L6")
        assertEquals(past.title, sheet.value("ayer.fecha")); assertEquals("9 viajes", sheet.value("ayer.viajes"))
        assertEquals(past.online, sheet.value("ayer.horas"))
        // Today has no trip yet: Hoy's own line, no figure.
        assertNull(sheet.value("hoy.ganancia")); assertTrue("Hoy: Aún no hay viajes hoy" in sheet.missing)
    }

    @Test fun `Comparar · Tú is each printed rate and each sentence's claim`() {
        val sheet = AskFacts.of(sources())
        val k1 = TuPresentation.of(tu.k1(), PreferredMetric.IPK, RateBasis.NET) as TuPresentation.Ready
        for ((prefix, question) in listOf("tu.app" to k1.apps, "tu.dia" to k1.days, "tu.hora" to k1.hours)) {
            assertTrue(question.readings.isNotEmpty())
            question.readings.forEach { reading ->
                val fact = sheet.facts.single { it.id.startsWith("$prefix.") && it.value == reading.value && it.label.contains(reading.name, ignoreCase = true) }
                assertTrue("${reading.name} ${reading.value}" in question.description); assertTrue(fact.label.endsWith("por km, neto"))
            }
        }
        assertEquals("últimas 4 semanas, hasta ayer", sheet.value("tu.periodo")); assertTrue(sheet.value("tu.periodo")!! in k1.header)
        assertEquals("DiDi te deja \$1.67 más por km.", k1.apps.finding)
        assertEquals(listOf("\$10.62", "\$8.95", "DiDi", "\$1.67"),
            listOf("tu.app.didi", "tu.app.uber", "tu.app.mejor", "tu.app.ventaja").map { sheet.value(it) })
        assertEquals("El sábado te deja \$5.05 más por km que el viernes.", k1.days.finding)
        assertEquals(listOf("\$12.66", "sábado", "viernes", "\$5.05"), listOf("tu.dia.sabado", "tu.dia.mejor", "tu.dia.peor", "tu.dia.ventaja").map { sheet.value(it) })
        assertEquals("De 18 a 22 h es cuando más te deja.", k1.hours.finding)
        assertEquals(listOf("\$11.62", "de 18 a 22 h"), listOf("tu.hora.18_22", "tu.hora.mejor").map { sheet.value(it) })

        // K2, under 30 trips: the count the screen prints and its line, no rate at all.
        val gathering = AskFacts.of(sources(ready = false))
        val k2 = TuPresentation.of(tu.k2(), PreferredMetric.IPK, RateBasis.NET) as TuPresentation.Gathering
        assertEquals(k2.line.strong, gathering.value("tu.viajes"))
        assertTrue(k2.line.text in gathering.missing)
        assertTrue(gathering.facts.none { it.id.startsWith("tu.") && it.id !in setOf("tu.viajes", "tu.viajes_minimo") })
    }

    @Test fun `a gross per-hour driver gets the rates in that unit and basis`() {
        val settings = Settings.DEFAULT.copy(preferredMetric = PreferredMetric.IPH, rateBasis = RateBasis.GROSS)
        val sheet = AskFacts.of(sources(settings = settings))
        val ready = TuPresentation.of(tu.k1(), PreferredMetric.IPH, RateBasis.GROSS) as? TuPresentation.Ready
        ready?.apps?.readings?.forEach { assertEquals(it.value, sheet.value("tu.app.${it.key.lowercase()}")) }
        assertEquals("últimas 4 semanas, hasta ayer", sheet.value("tu.periodo"))
        sheet.facts.filter { it.id.startsWith("tu.") && it.id != "tu.periodo" }.forEach { assertTrue(it.label, "por hora, bruto" in it.label) }
        val limits = LimitDraft.from(settings.effectiveThreshold, PreferredMetric.IPH, RateBasis.GROSS)
        assertEquals("${ThresholdEditor.amount(limits.pair.goal, limits.unit)} por hora, bruto", sheet.value("ajustes.meta"))
    }

    @Test fun `IMSS is the month, the amount, each app's figures and what its sentence says`() {
        val sheet = AskFacts.of(sources())
        val m1 = ImssPresentation.of(imss.m1())
        val (uber, didi) = m1.blocks
        assertEquals(m1.title, sheet.value("imss.mes")); assertEquals("\$21,938", sheet.value("imss.monto"))
        assertEquals(listOf(uber.amount, uber.pace, didi.amount, didi.pace, didi.short),
            listOf("imss.uber.lleva", "imss.uber.ritmo", "imss.didi.lleva", "imss.didi.ritmo", "imss.didi.faltaria").map { sheet.value(it) })
        assertEquals(listOf("\$22,200", "\$13,000", "\$9,000"), listOf(uber.pace, didi.pace, didi.short))
        // Each figure is in the sentence the screen prints.
        assertTrue(uber.said!!.text.contains(uber.pace!!)); assertTrue(didi.said!!.text.contains(didi.short!!))
        assertTrue("así lo alcanzas" in sheet.label("imss.uber.ritmo")); assertTrue("así no lo alcanzas" in sheet.label("imss.didi.ritmo"))
        assertEquals(m1.combined!!.strong, sheet.value("imss.entre_apps"))

        val over = AskFacts.of(sources(overAmount = true))
        val m2 = ImssPresentation.of(imss.m2())
        assertEquals(m2.blocks.single().amount, over.value("imss.uber.lleva"))
        assertEquals(m2.need, over.value("imss.uber.pasaste")); assertTrue(m2.blocks.single().said!!.strong.contains(m2.need))
        assertNull(over.value("imss.uber.ritmo"))
    }

    @Test fun `the cost per km and the limits are what Ajustes shows`() {
        val sources = sources()
        val sheet = AskFacts.of(sources)
        val cost = sources.today.today.activeCost!!.inputs.costPerKm!!
        assertEquals(Formatters.formatMxn(cost), sheet.value("costos.por_km"))
        // J1's row: "$2.84 por km · coche $1,500 a la semana".
        val summary = costsSummary(cost, mx.kompara.data.accounting.WeeklyBill(java.math.BigDecimal(1500), emptyMap()))
        assertTrue(summary.startsWith("${sheet.value("costos.por_km")} por km")); assertTrue(summary.endsWith("${sheet.value("costos.gastos_fijos")} a la semana"))
        // J1's limits: "$8.00 · $6.00 por km, neto".
        val j1 = ThresholdEditor.summary(LimitDraft.from(Settings.DEFAULT.effectiveThreshold, Settings.DEFAULT.preferredMetric, Settings.DEFAULT.rateBasis))
        val (goal, minimum) = j1.substringBefore(" por").split(" · ")
        assertEquals("$goal por km, neto", sheet.value("ajustes.meta")); assertEquals("$minimum por km, neto", sheet.value("ajustes.minimo"))
    }

    /** Each period's labels name its own running cost, as its own Cómo se calculó does, never today's. */
    @Test fun `yesterday and last week are labelled with their own fuel, not today's`() {
        val base = sources("L3")
        // Today the driver switched to an electric car; yesterday's and last week's trips ran on gasoline.
        val electric = base.today.today.activeCost!!.let { it.copy(inputs = it.inputs.copy(mode = mx.kompara.data.accounting.RunningCostMode.ELECTRIC)) }
        val sheet = AskFacts.of(base.copy(today = base.today.copy(today = base.today.today.copy(activeCost = electric))))
        for (id in listOf("ayer.ganancia", "ayer.tarifas", "ayer.gasolina", "semana_pasada.ganancia", "semana_pasada.tarifas", "semana_pasada.gasolina")) {
            val label = sheet.label(id)
            assertTrue("$id: $label", "gasolina y desgaste" in label); assertFalse("$id: $label", "energía" in label)
        }
    }

    /** S-025: K2's "Con 30 viajes empezamos a comparar" as a fact, so an answer can say it without writing a figure. */
    @Test fun `the trips Comparar needs are a fact while it gathers`() {
        val gathering = AskFacts.of(sources(ready = false))
        assertEquals("30 viajes", gathering.value("tu.viajes_minimo"))
        val k2 = TuPresentation.of(tu.k2(), PreferredMetric.IPK, RateBasis.NET) as TuPresentation.Gathering
        assertTrue(k2.line.text.startsWith("Con ${gathering.value("tu.viajes_minimo")} empezamos a comparar"))
        // Once Comparar compares, no screen says it any more.
        assertNull(AskFacts.of(sources()).value("tu.viajes_minimo"))
    }

    /** S-025 (b): a reply worded over these facts reads, once checked and filled in, exactly the screens' figures. */
    @Test fun `a checked reply shows exactly what the screens show`() {
        val sheet = AskFacts.of(sources())
        val reply = kotlinx.serialization.json.JsonObject(mapOf("kind" to kotlinx.serialization.json.JsonPrimitive("answer"),
            "answer" to kotlinx.serialization.json.JsonPrimitive("Hoy llevas {hoy.ganancia} en {hoy.viajes}; tu mejor app es {tu.app.mejor}, " +
                "que te deja {tu.app.ventaja} más por km, y te faltan {semana.cuenta_resto} para tus gastos fijos.")))
        val checked = mx.kompara.sync.ask.AskAnswerCheck.check(reply, sheet.facts.map { it.id }.toSet())
            as mx.kompara.sync.ask.AskAnswerCheck.Result.Passed
        val day = ganancias.dayPresentation("L1")
        assertEquals("Hoy llevas ${day.amount} en 6 viajes; tu mejor app es DiDi, que te deja \$1.67 más por km, y te faltan " +
            "${ganancias.week("L5").car!!.rest} para tus gastos fijos.", mx.kompara.sync.ask.AskAnswerCheck.substitute(checked.answer, sheet.facts))
    }

    /** S-025 (c): with no trip ever taken there is nothing to send (AskSourcesTest: offers seen but declined count as none). */
    @Test fun `with no history at all the sheet is empty and says so`() {
        val first = AskFacts.of(sources("L2"))
        assertFalse(first.hasHistory); assertEquals(emptyList<AskFact>(), first.facts); assertEquals(emptyList<String>(), first.missing)
    }
}
