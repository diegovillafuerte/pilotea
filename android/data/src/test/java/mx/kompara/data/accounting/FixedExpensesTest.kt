package mx.kompara.data.accounting

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/** S-026: one weekly bill on a date, the earlier weekly amount plus each fixed expense's weekly equivalent. */
class FixedExpensesTest {
    private val day = LocalDate.parse("2026-12-14")
    private fun entry(id: Long, category: ExpenseCategory, from: LocalDate, amount: String?, every: PaymentFrequency?) =
        ExpenseVersion(id, category, from, amount?.let(::BigDecimal), every, 0)
    private fun weekly(amount: String, perYear: Int) = BigDecimal(amount).multiply(BigDecimal(perYear)).divide(BigDecimal(52), MONEY_CONTEXT)
    private fun same(expected: BigDecimal, actual: BigDecimal?) = assertEquals("$expected vs $actual", 0, expected.compareTo(actual))

    @Test fun `the weekly equivalent is amount times payments per year over 52 and stays exact`() {
        same(BigDecimal(300), entry(1, ExpenseCategory.RENT, day, "300", PaymentFrequency.WEEK).weekly)
        same(weekly("600", 24), entry(1, ExpenseCategory.RENT, day, "600", PaymentFrequency.FORTNIGHT).weekly)
        same(weekly("1200", 12), entry(1, ExpenseCategory.RENT, day, "1200", PaymentFrequency.MONTH).weekly)
        same(weekly("14400", 1), entry(1, ExpenseCategory.RENT, day, "14400", PaymentFrequency.YEAR).weekly)
        // $299 a month is exactly $69 a week; $9,600 a year is 184.615384… and is not rounded until shown.
        same(BigDecimal(69), entry(1, ExpenseCategory.PHONE, day, "299", PaymentFrequency.MONTH).weekly)
        val insurance = entry(1, ExpenseCategory.INSURANCE, day, "9600", PaymentFrequency.YEAR).weekly!!
        assertEquals(34, insurance.precision()); same(BigDecimal(9600), insurance.multiply(BigDecimal(52)).round(java.math.MathContext(30)))
        assertNull(entry(1, ExpenseCategory.RENT, day, null, null).weekly)
    }

    @Test fun `add edit and remove each expense and the bill is always the sum`() {
        for (category in ExpenseCategory.entries) {
            val rows = mutableListOf<ExpenseVersion>()
            fun bill(date: LocalDate) = CostSchedule(emptyList(), expenses = rows).billAt(date)
            assertFalse(bill(day).configured); same(BigDecimal.ZERO, bill(day).total)
            rows += entry(1, category, day, "1200", PaymentFrequency.MONTH) // add
            same(weekly("1200", 12), bill(day).total); assertEquals(mapOf(category to weekly("1200", 12)), bill(day).expenses)
            assertFalse("Nothing before its date", bill(day.minusDays(1)).configured)
            rows += entry(2, category, day, "500", PaymentFrequency.WEEK) // edited the same day: the later row
            same(BigDecimal(500), bill(day).total)
            rows += entry(3, category, day.plusDays(7), null, null) // removed a week later: a dated row
            same(BigDecimal(500), bill(day.plusDays(6)).total)
            assertFalse(bill(day.plusDays(7)).configured); same(BigDecimal.ZERO, bill(day.plusDays(7)).total)
        }
        // All three and the earlier amount, each on its own date.
        val schedule = CostSchedule(emptyList(), listOf(CarCostVersion(1, day.minusDays(30), BigDecimal(1500), 0)), listOf(
            entry(1, ExpenseCategory.RENT, day, "600", PaymentFrequency.FORTNIGHT),
            entry(2, ExpenseCategory.INSURANCE, day.plusDays(1), "9600", PaymentFrequency.YEAR),
            entry(3, ExpenseCategory.PHONE, day.plusDays(2), "299", PaymentFrequency.MONTH)))
        same(BigDecimal(1500), schedule.billAt(day.minusDays(1)).total)
        same(BigDecimal(1500).add(weekly("600", 24)), schedule.billAt(day).total)
        same(BigDecimal(1500).add(weekly("600", 24)).add(weekly("9600", 1)), schedule.billAt(day.plusDays(1)).total)
        same(BigDecimal(1500).add(weekly("600", 24)).add(weekly("9600", 1)).add(BigDecimal(69)), schedule.billAt(day.plusDays(2)).total)
    }

    @Test fun `the earlier weekly amount alone is the bill it was, and a phone entry adds to it`() {
        val car = listOf(CarCostVersion(1, day.minusDays(30), BigDecimal("1500.13"), 0), CarCostVersion(2, day.plusDays(3), null, 0))
        val before = CostSchedule(emptyList(), car)
        for (date in listOf(day.minusDays(31), day.minusDays(30), day, day.plusDays(3))) {
            assertEquals(before.carAt(date)?.weeklyMxn, before.billAt(date).earlier)
            // Identical, scale included: the old per-day charge divided this same BigDecimal.
            if (before.carAt(date)?.weeklyMxn != null) assertEquals(before.carAt(date)!!.weeklyMxn, before.billAt(date).total)
            assertEquals(before.carAt(date)?.weeklyMxn != null, before.billAt(date).configured)
        }
        val withPhone = CostSchedule(emptyList(), car, listOf(entry(1, ExpenseCategory.PHONE, day, "299", PaymentFrequency.MONTH)))
        same(BigDecimal("1569.13"), withPhone.billAt(day).total)
        same(BigDecimal("69"), withPhone.billAt(day.plusDays(3)).total) // the earlier amount removed, the phone stays
        // An explicit zero is set (and named), and adds nothing.
        val zero = CostSchedule(emptyList(), listOf(CarCostVersion(1, day, BigDecimal.ZERO, 0)))
        assertTrue(zero.billAt(day).configured); same(BigDecimal.ZERO, zero.billAt(day).total)
    }

    @Test fun `what the bill holds names it`() {
        val car = listOf(CarCostVersion(1, day, BigDecimal(1500), 0))
        fun holds(car: List<CarCostVersion>, vararg categories: ExpenseCategory) = CostSchedule(emptyList(), car,
            categories.mapIndexed { i, it -> entry(i + 1L, it, day, "100", PaymentFrequency.WEEK) }).billAt(day).holds
        assertNull(holds(emptyList()))
        assertEquals(BillHolds.CAR, holds(car))
        assertEquals(BillHolds.CAR, holds(emptyList(), ExpenseCategory.RENT))
        assertEquals(BillHolds.CAR, holds(emptyList(), ExpenseCategory.INSURANCE, ExpenseCategory.RENT))
        assertEquals(BillHolds.PHONE, holds(emptyList(), ExpenseCategory.PHONE))
        assertEquals(BillHolds.CAR_AND_PHONE, holds(car, ExpenseCategory.PHONE))
        assertEquals(BillHolds.CAR_AND_PHONE, holds(emptyList(), ExpenseCategory.INSURANCE, ExpenseCategory.PHONE))
        // A removed earlier amount is not held.
        assertEquals(BillHolds.PHONE, holds(car + CarCostVersion(2, day, null, 0), ExpenseCategory.PHONE))
    }

    @Test fun `an entry needs only an amount and a frequency`() {
        val bare = ExpenseVersion(1, ExpenseCategory.INSURANCE, day, BigDecimal(800), PaymentFrequency.MONTH, 0)
        assertNull(bare.provider); assertNull(bare.plan); assertNull(bare.coversApps)
        for (invalid in listOf<() -> Unit>(
            { ExpenseVersion(1, ExpenseCategory.RENT, day, BigDecimal(800), null, 0) },
            { ExpenseVersion(1, ExpenseCategory.RENT, day, BigDecimal.ZERO, PaymentFrequency.WEEK, 0) },
            { ExpenseVersion(1, ExpenseCategory.RENT, day, BigDecimal(800), PaymentFrequency.WEEK, 0, plan = ExpensePlan.PREPAID) },
            { ExpenseVersion(1, ExpenseCategory.PHONE, day, BigDecimal(800), PaymentFrequency.WEEK, 0, coversApps = AppCoverage.YES) },
            { ExpenseVersion(1, ExpenseCategory.RENT, day, BigDecimal(800), PaymentFrequency.WEEK, 0, unlimitedData = true) },
        )) assertThrows(IllegalArgumentException::class.java) { invalid() }
    }

    @Test fun `no rate or contribution changes with any expense, only the older surfaces' per-day bill`() {
        val zone = ZoneId.of("America/Mexico_City")
        val running = RunningCostVersion(1, day.minusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli(), 0,
            RunningCostInputs.TYPICAL, CostConfirmation.CONFIRMED)
        val car = listOf(CarCostVersion(1, day.minusMonths(1), BigDecimal(1500), 0))
        val records = listOf("UBER", "DIDI").mapIndexed { i, app -> IncomeRecord("$i", app, Coverage(day, day), MoneySource.CAPTURED_ESTIMATE,
            BigDecimal("148"), BigDecimal("12"), 1, day.atTime(14, 32).atZone(zone).toInstant().toEpochMilli(), BigDecimal("24")) }
        val window = PeriodWindow(day, day, day.atTime(20, 0).atZone(zone).toInstant(), zone)
        val plain = PeriodAccounting.calculate(window, records, CostSchedule(listOf(running), car))
        val withExpenses = PeriodAccounting.calculate(window, records, CostSchedule(listOf(running), car, ExpenseCategory.entries.mapIndexed { i, it ->
            entry(i + 1L, it, day.minusDays(1), "1000", PaymentFrequency.MONTH) }))
        assertEquals(plain.contributions, withExpenses.contributions)
        assertEquals(plain.byApp, withExpenses.byApp)
        assertEquals(plain.tripContribution, withExpenses.tripContribution)
        assertEquals(plain.contributions.map { it.ratePerKm to it.ratePerHour }, withExpenses.contributions.map { it.ratePerKm to it.ratePerHour })
        // The per-day bill (old ledger, share card, fiscal PDF) is the bill on that day ÷ 7, through billAt.
        same(BigDecimal(1500).divide(BigDecimal(7), MONEY_CONTEXT), plain.carCost)
        same(BigDecimal(1500).add(weekly("1000", 12).multiply(BigDecimal(3))).divide(BigDecimal(7), MONEY_CONTEXT), withExpenses.carCost)
        assertEquals(listOf(day), withExpenses.carCharges.map { it.date })
    }
}
