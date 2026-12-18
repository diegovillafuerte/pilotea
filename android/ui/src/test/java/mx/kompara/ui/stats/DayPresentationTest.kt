package mx.kompara.ui.stats

import androidx.test.core.app.ApplicationProvider
import mx.kompara.data.accounting.PeriodAccounting
import mx.kompara.data.accounting.RunningCostMode
import mx.kompara.data.db.entity.OfferPresentationEntity
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.ui.fixtures.DayFixture
import mx.kompara.ui.fixtures.GananciasFixture
import mx.kompara.ui.screens.offerReadingReport
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Plan 4.5 Hoy, a past day, the offer sheet (L7) and Cómo se calculó (L8), on the kit's figures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DayPresentationTest {
    private val fixture get() = GananciasFixture(ApplicationProvider.getApplicationContext())
    private val v3 get() = DayFixture(ApplicationProvider.getApplicationContext())
    private fun DayPresentation.at(time: String) = rows.first { clock(it) == time }.offerId
    private fun DayPresentation.row(time: String) = rows.first { clock(it) == time }
    private fun visible(text: String?) = text?.replace(' ', ' ')?.replace("⁠", "")

    @Test fun `L1 Hoy names each offer's app and outcome with the rate in the driver's unit and basis`() {
        val day = fixture.dayPresentation("L1")
        assertEquals("Hoy llevas", day.label); assertEquals("$762", day.amount)
        assertEquals("6 viajes · 4 h 50 min\nYa restamos gasolina y desgaste", visible(day.quietLine))
        assertTrue(day.calculable)
        assertEquals("Ofertas de hoy", day.section); assertEquals(11, day.rows.size); assertEquals("por km, neto", day.column)
        assertEquals(listOf("14:32", "12:25", "12:10", "11:48", "11:20", "10:41", "10:02", "9:51", "9:24", "8:40", "8:15"), day.rows.map(day::clock))
        assertEquals(listOf("Uber", "DiDi", "Uber", "Uber"), day.rows.take(4).map { appName(it.platform) })
        assertEquals(listOf("14:32 · En curso", "12:25 · Se fue sin tomar", "12:10 · Se fue sin tomar", "11:48 · Sin lectura", "11:20 · La tomaste"),
            day.rows.take(5).map(day::detail))
        assertEquals(listOf("$9.49/km", "$6.39/km", "$2.20/km", null, "$9.81/km", "$9.41/km"), day.rows.take(6).map(day::rate))
        // Offers not taken are dimmed; the unread one too.
        assertEquals(listOf(false, true, true, true, false, false), day.rows.take(6).map(day::dim))
    }

    @Test fun `a row is the record of what the semaforo said, in the unit and basis it was judged in`() {
        // A2: the column names the current choice; a row keeps the rate beside its frozen mark and says its own basis when it differs.
        val day = fixture.dayPresentation("L1")
        val gross = DayPresentation(day.snapshot, day.settings.copy(rateBasis = RateBasis.GROSS))
        assertEquals("por km, bruto", gross.column); assertEquals("$9.49/km neto", gross.rate(gross.row("14:32")))
        val hour = DayPresentation(day.snapshot, day.settings.copy(preferredMetric = PreferredMetric.IPH))
        assertEquals("por hora, neto", hour.column); assertEquals("$9.49/km", hour.rate(hour.row("14:32"))); assertNull(hour.rate(hour.row("11:48")))
        val grossHour = DayPresentation(day.snapshot, day.settings.copy(preferredMetric = PreferredMetric.IPH, rateBasis = RateBasis.GROSS))
        assertEquals("por hora, bruto", grossHour.column); assertEquals("$9.49/km neto", grossHour.rate(grossHour.row("14:32")))
        // A $148, 12 km, 60 min offer judged red against a $150/h mínimo stays "$148/h" beside its red mark once the driver is per km.
        val raw = day.snapshot.offers.first { it.id == day.at("14:32") }
        val red = raw.copy(verdict = "RED", durationMin = 60.0, evaluation = raw.evaluation!!.copy(unit = "IPH", goal = "200", minimum = "150", perHour = "114"))
        val redDay = DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) red else it }), day.settings)
        assertEquals(mx.kompara.ui.components.OfferMarkState.BELOW, redDay.row("14:32").mark)
        assertEquals("por km, neto", redDay.column); assertEquals("$114/h", redDay.rate(redDay.row("14:32")))
        // judged in bruto, shown under neto: the word follows the rate
        val bruto = raw.copy(evaluation = raw.evaluation!!.copy(rateBasis = RateBasis.GROSS.name, goal = "11", minimum = "9"))
        val brutoDay = DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) bruto else it }), day.settings)
        assertEquals("$12.33/km bruto", brutoDay.rate(brutoDay.row("14:32")))
        // Peso totals never change with the choice.
        assertEquals(day.amount, gross.amount); assertEquals(day.amount, grossHour.amount)
    }

    /** B-11: beside its frozen mark, a rate under a limit never prints the limit; the sheet says the same figure. */
    @Test fun `a row's rate under a limit prints under it`() {
        val day = fixture.dayPresentation("L1")
        val raw = day.snapshot.offers.first { it.id == day.at("14:32") }
        val red = raw.copy(verdict = "RED", evaluation = raw.evaluation!!.copy(perKm = "5.999", goal = "8", minimum = "6"))
        val redDay = DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) red else it }), day.settings)
        assertEquals("$5.99/km", redDay.rate(redDay.row("14:32")))
        assertEquals("$5.99 por km neto · abajo de tu mínimo de $6.00", redDay.offer(raw.id)!!.why)
        val yellow = raw.copy(verdict = "YELLOW", evaluation = raw.evaluation!!.copy(unit = "IPH", perHour = "199.8", goal = "200", minimum = "150"))
        val hourDay = DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) yellow else it }), day.settings)
        assertEquals("$199/h", hourDay.rate(hourDay.row("14:32")))
    }

    /** M1: a row's figure stays inside the band of its mark; where whole pesos would leave it, the figure keeps its cents. */
    @Test fun `a row's rate prints inside its band, with cents when whole pesos would leave it`() {
        val day = fixture.dayPresentation("L1")
        val raw = day.snapshot.offers.first { it.id == day.at("14:32") }
        fun with(row: mx.kompara.data.db.entity.OfferEntity) = DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) row else it }), day.settings)
        // A row saved with the old division residue: yellow on the $67.50 minimum, once printed $67.
        val residue = with(raw.copy(verdict = "YELLOW", evaluation = raw.evaluation!!.copy(unit = "IPH",
            perHour = "67.49999999999999999999999999999999", goal = "90", minimum = "67.5")))
        assertEquals("$67.50/h", residue.rate(residue.row("14:32")))
        // Screens LOW: $157.65 in 30 min is $315.30 an hour in bruto, green over a $315.25 goal, once printed $315.
        val green = with(raw.copy(verdict = "GREEN", fareMxn = 157.65, durationMin = 30.0, evaluation = raw.evaluation!!.copy(unit = "IPH",
            rateBasis = RateBasis.GROSS.name, goal = "315.25", minimum = "250")))
        assertEquals("$315.30/h bruto", green.rate(green.row("14:32")))
        assertEquals("$315.30 por hora bruto", green.offer(raw.id)!!.rate)
        assertTrue(green.offer(raw.id)!!.why.startsWith("$315.30 por hora bruto · arriba de tu meta de $315.25"))
    }

    @Test fun `no figure subtracts the car`() {
        val day = fixture.dayPresentation("L1")
        assertTrue(day.money.carConfigured)
        assertEquals("$548", mx.kompara.ui.format.Formatters.formatMxnWhole(day.money.periodResult!!))
        assertEquals("$762", day.amount)
        assertEquals("$762", day.calculation.rows.last().value)
    }

    @Test fun `L6 a past day is Hoy's layout with the date and Ganaste`() {
        val day = fixture.dayPresentation("L6")
        assertFalse(day.isToday)
        assertEquals("Lunes 19 oct", day.title); assertEquals("Ganaste", day.label); assertEquals("$1,240", day.amount)
        assertEquals("9 viajes · 8 h 10 min\nYa restamos gasolina y desgaste", visible(day.quietLine))
        assertEquals("Ofertas del día", day.section); assertEquals(14, day.rows.size)
        assertEquals(listOf("$11.40/km", "$11.04/km", "$7.16/km", "$9.49/km", "$6.39/km", "$2.20/km", null), day.rows.take(7).map(day::rate))
        assertEquals("DiDi", appName(day.row("12:25").platform)); assertEquals("12:25 · Se fue sin tomar", day.detail(day.row("12:25")))
        val calculation = day.calculation
        assertEquals("Cómo se calculó · lunes 19 oct", calculation.title)
        assertEquals(listOf("$1,590", "−$350", "$1,240"), calculation.rows.map { it.value })
        assertEquals("Ganaste", calculation.rows.last().label)
    }

    @Test fun `L8 two lines a total and the one sentence about estimates`() {
        val calculation = fixture.dayPresentation("L1").calculation
        assertEquals("Cómo se calculó · hoy", calculation.title)
        assertEquals(listOf("6 viajes", "Gasolina y desgaste", "Hoy llevas"), calculation.rows.map { it.label })
        assertEquals(listOf("$979", "−$217", "$762"), calculation.rows.map { it.value })
        assertEquals(listOf("Las tarifas de tus ofertas", "76.3 km × $2.84", null), calculation.rows.map { visible(it.detail) })
        assertEquals(listOf("Es un estimado. El pago final lo confirma tu app de viajes."), calculation.notes)
    }

    @Test fun `a period spanning two costs shows its km without the multiplier`() {
        val money = fixture.dayPresentation("L1").money
        val other = money.contributions.first().runningCostVersion!!.copy(id = 9)
        val mixed = money.copy(contributions = money.contributions.mapIndexed { i, it -> if (i == 0) it.copy(runningCostVersion = other) else it })
        assertEquals("76.3 km", visible(periodCalculation(mixed, "hoy", "Hoy llevas").rows[1].detail))
        val electric = money.copy(contributions = money.contributions.map { it.copy(runningCostVersion = it.runningCostVersion!!.copy(
            inputs = it.runningCostVersion!!.inputs.copy(mode = RunningCostMode.ELECTRIC))) })
        assertEquals("Energía y desgaste", periodCalculation(electric, "hoy", "Hoy llevas").rows[1].label)
        val missing = money.copy(contributions = money.contributions.mapIndexed { i, it -> if (i == 0) it.copy(record = it.record.copy(km = null)) else it })
        assertEquals("Faltan kilómetros", periodCalculation(missing, "hoy", "Hoy llevas").rows[1].detail)
    }

    @Test fun `L7 one offer in the basis and unit it was judged in`() {
        val day = fixture.dayPresentation("L1")
        val offer = day.offer(day.at("14:32"))!!
        assertEquals("14:32 · Uber · en curso", offer.title)
        assertEquals("Te deja", offer.label); assertEquals("$114", offer.amount)
        assertEquals("$9.49 por km neto", offer.rate); assertEquals("$9.49 por km neto · arriba de tu meta de $8.00", offer.why)
        assertEquals("Tarifa", offer.fare.label); assertEquals("$148", offer.fare.value); assertNull(offer.fare.detail)
        assertEquals("Gasolina y desgaste", offer.running.label); assertEquals("−$34", offer.running.value)
        assertEquals("12.0 km × $2.84", visible(offer.running.detail))
        assertEquals(listOf("Por hora, neto", "$285", "24 min"), offer.other!!.let { listOf(it.label, it.value, it.detail) })
        assertNotNull(offer.cancellableTripId)
        val finished = day.offer(day.at("11:20"))!!
        assertEquals("Te dejó", finished.label); assertEquals("$133", finished.amount)
        assertEquals("$9.81 por km neto · arriba de tu meta de $8.00", finished.why)
        assertEquals(listOf("Por hora, neto", "$308", "26 min"), finished.other!!.let { listOf(it.label, it.value, it.detail) })
        val didi = day.offer(day.at("12:25"))!!
        assertEquals("12:25 · DiDi · se fue sin tomar", didi.title); assertEquals("Te habría dejado", didi.label)
        assertEquals("$6.39 por km neto · entre tu mínimo de $6.00 y tu meta de $8.00", didi.why)
        assertNull(didi.other); assertNull(didi.cancellableTripId)
        val late = fixture.dayPresentation("L6")
        assertEquals("$2.20 por km neto · abajo de tu mínimo de $6.00", late.offer(late.at("12:10"))!!.why)
        assertEquals("$7.16 por km neto · entre tu mínimo de $6.00 y tu meta de $8.00", late.offer(late.at("14:50"))!!.why)
        // The sheet keeps the row's own judgement when the driver later shows bruto, and says it was then (B8).
        val gross = DayPresentation(day.snapshot, day.settings.copy(rateBasis = RateBasis.GROSS))
        assertEquals(offer.why + " a esa hora", gross.offer(day.at("14:32"))!!.why)
    }

    /**
     * F9 (emulator, 2026-12-17), then the final review's screens lens: the offer sheet let its running cost take the
     * rounding ($185 − $23 = $162) while Cómo se calculó rounded each figure and said so ($185 − $24 and $162, "El total se
     * calcula antes de redondear cada cifra."). One convention now, Cómo se calculó's: on a one-trip day ($185.40 over
     * 8.3 km at $2.8417, $161.81 left) both show the same −$24, and both say why the whole pesos do not add up.
     */
    @Test fun `a one-trip day's offer sheet and Cómo se calculó show the same running cost`() {
        val f = fixture
        val day = f.dayPresentation("L1")
        val raw = day.snapshot.offers.first { it.id == day.at("14:32") }
        val trip = day.snapshot.trips.first { it.offerId == raw.id }.copy(grossMxn = 185.40, distanceKm = 8.3)
        val perKm = day.snapshot.runningCosts.first { it.id == raw.evaluation!!.costVersionId }.inputs.costPerKm!!
        val left = java.math.BigDecimal("185.40").subtract(perKm.multiply(java.math.BigDecimal("8.3")))
        val offer = raw.copy(fareMxn = 185.40, distanceKm = 8.3, evaluation = raw.evaluation!!.copy(contribution = left.toPlainString()))
        val window = day.money.window
        val money = PeriodAccounting.calculate(window, mx.kompara.data.rollup.capturedIncomeRecords(listOf(trip), listOf(offer),
            window.asOf.toEpochMilli(), window.zone), f.fixture.schedule,
            day.snapshot.shifts.map { mx.kompara.data.accounting.TimeInterval(it.startedAt, it.endedAt) })
        val one = DayPresentation(day.snapshot.copy(money = money, offers = listOf(offer), trips = listOf(trip)), day.settings)
        assertEquals(1, one.money.trips)
        val sheet = one.offer(offer.id)!!
        val calculation = one.calculation
        assertEquals(listOf("$185", "−$24", "$162"), calculation.rows.map { it.value })
        assertEquals(listOf("$185", "−$24", "$162"), listOf(sheet.fare.value, sheet.running.value, sheet.amount))
        assertEquals("the exact multiplication stays under it", "8.3 km × $2.84", visible(sheet.running.detail))
        assertTrue(calculation.notes.toString(), ROUNDING_NOTE in calculation.notes)
        assertEquals(ROUNDING_NOTE, sheet.note)
    }

    @Test fun `a row judged in bruto or per hour explains itself in that basis and unit`() {
        val day = fixture.dayPresentation("L1")
        val raw = day.snapshot.offers.first { it.id == day.at("14:32") }
        fun judged(evaluation: mx.kompara.data.db.entity.OfferEvaluation) =
            DayPresentation(day.snapshot.copy(offers = day.snapshot.offers.map { if (it.id == raw.id) it.copy(evaluation = evaluation) else it }), day.settings).offer(raw.id)!!
        val gross = judged(raw.evaluation!!.copy(rateBasis = RateBasis.GROSS.name, goal = "11", minimum = "9"))
        assertEquals("$12.33 por km bruto · arriba de tu meta de $11.00 a esa hora", gross.why)
        assertEquals(listOf("Por hora, bruto", "$370"), gross.other!!.let { listOf(it.label, it.value) })
        val hourly = judged(raw.evaluation!!.copy(unit = "IPH", goal = "200", minimum = "150"))
        assertEquals("$285 por hora neto · arriba de tu meta de $200 a esa hora", hourly.why)
        assertEquals(listOf("Por km, neto", "$9.49", "12.0 km"), hourly.other!!.let { listOf(it.label, it.value, visible(it.detail)) })
    }

    @Test fun `editing a limit later marks only the named one and never rewrites the offer`() {
        val day = fixture.dayPresentation("L6")
        val changed = DayPresentation(day.snapshot, day.settings.copy(threshold = day.settings.effectiveThreshold.copy(redPerKmMxn = 6.5)))
        assertEquals(day.offer(day.at("11:20"))!!.why, changed.offer(day.at("11:20"))!!.why)
        assertEquals("$2.20 por km neto · abajo de tu mínimo de $6.00 a esa hora", changed.offer(day.at("12:10"))!!.why)
        assertEquals(day.offer(day.at("12:10"))!!.amount, changed.offer(day.at("12:10"))!!.amount)
    }

    @Test fun `unread legacy and suppressed offers keep 0_2_20's wording without borrowing money`() {
        val day = fixture.dayPresentation("L1")
        val unread = day.offer(day.at("11:48"))!!
        assertEquals("11:48 · Uber · sin lectura", unread.title)
        assertEquals("No pudimos leer la tarifa", unread.why); assertNull(unread.rate)
        assertNull(unread.amount); assertNull(unread.other); assertEquals("—", unread.fare.value)
        val raw = day.snapshot.offers.first { it.id == day.at("11:20") }
        val legacy = DayPresentation(day.snapshot.copy(offers = listOf(raw.copy(evaluation = null, inputProvenance = "LEGACY_UNSPECIFIED"))), day.settings).offer(raw.id)!!
        assertEquals("No conservamos tus límites de ese día", legacy.why)
        assertNull(legacy.amount); assertNull(legacy.other); assertEquals("—", legacy.fare.value)
        val suppressed = v3.day(suppressed = true)
        val row = suppressed.rows.first { suppressed.clock(it) == "12:10" }
        assertEquals("Sin semáforo: no cupo en la pantalla (navegación)", suppressed.offer(row.offerId)!!.suppression)
        val unsupported = DayPresentation(suppressed.snapshot.copy(presentations = listOf(OfferPresentationEntity("fixture-12:10", "UNSUPPORTED", row.seenAt, "UNVALIDATED_GEOMETRY"))), suppressed.settings)
        assertNull(unsupported.offer(row.offerId)!!.suppression)
    }

    @Test fun `days without trips say so and open no calculation`() {
        val morning = fixture.dayPresentation("empty")
        assertEquals("Hoy llevas", morning.label); assertEquals("$0", morning.amount)
        assertEquals("Aún no hay viajes hoy", morning.quietLine); assertFalse(morning.calculable); assertTrue(morning.rows.isEmpty())
        val day = fixture.dayPresentation("L6")
        val empty = PeriodAccounting.calculate(day.money.window, emptyList(), fixture.fixture.schedule)
        val past = DayPresentation(day.snapshot.copy(money = empty, offers = emptyList(), trips = emptyList()), day.settings)
        assertEquals("Ganaste", past.label); assertEquals("$0", past.amount); assertEquals("No registramos ofertas este día", past.quietLine)
        val offersOnly = DayPresentation(day.snapshot.copy(money = empty, trips = emptyList(), offers = day.snapshot.offers.filter { !it.accepted }), day.settings)
        assertEquals("No tomaste ofertas este día", offersOnly.quietLine)
        val unknown = DayPresentation(day.snapshot.copy(money = day.money.copy(tripContribution = null)), day.settings)
        assertNull(unknown.amount); assertEquals("9 viajes\nFaltan datos para calcular lo que ganaste", unknown.quietLine)
    }

    @Test fun `a report carries only the offer's derived reading`() {
        val day = fixture.dayPresentation("L1")
        val report = offerReadingReport(day.offer(day.at("11:20"))!!, day.date.toString())
        assertTrue(report.contains("2026-10-19")); assertTrue(report.contains("11:20")); assertTrue(report.contains("Te dejó $133"))
        assertTrue(report.contains("Por hora, neto: $308"))
        assertFalse(report.contains("$762")); assertFalse(report.contains("fixture-")); assertFalse(report.contains("$172"))
    }
}
