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
    private fun bill(vararg entries: ExpenseVersion, earlier: String? = null) = CostSchedule(emptyList(),
        listOfNotNull(earlier?.let { CarCostVersion(1, day.minusDays(30), BigDecimal(it), 0) }), entries.toList()).billAt(day)
    private fun same(expected: BigDecimal, actual: BigDecimal?) = assertEquals("$expected vs $actual", 0, expected.compareTo(actual))

    @Test fun `one entry's weekly bill is its amount times payments per year over 52`() {
        // $300 a week, $650 a quincena, $1,300 a month and $15,600 a year are each exactly $300 a week.
        for ((amount, every) in listOf("300" to PaymentFrequency.WEEK, "650" to PaymentFrequency.FORTNIGHT,
                "1300" to PaymentFrequency.MONTH, "15600" to PaymentFrequency.YEAR))
            same(BigDecimal("300"), bill(entry(1, ExpenseCategory.RENT, day, amount, every)).total)
        same(BigDecimal("69"), bill(entry(1, ExpenseCategory.PHONE, day, "299", PaymentFrequency.MONTH)).total)
        // Not rounded until shown: $9,600 a year is 184.615384… to MONEY_CONTEXT's 34 digits.
        assertEquals(BigDecimal("184.6153846153846153846153846153846"), bill(entry(1, ExpenseCategory.INSURANCE, day, "9600", PaymentFrequency.YEAR)).total)
        assertEquals(BigDecimal("3588"), entry(1, ExpenseCategory.PHONE, day, "299", PaymentFrequency.MONTH).yearly)
        assertNull(entry(1, ExpenseCategory.RENT, day, null, null).yearly)
    }

    /**
     * Codex review: divided entry by entry and then added, $9,950 a year + $200 a month came to 237.4999…95 (shown $237) and
     * $12,000 a year + $300 a month to 300.00…03 (a week that earned exactly $300 was short by it). The yearly amounts are
     * added first and divided once.
     */
    @Test fun `entries are added a year at a time and divided once, so whole and half pesos stay exact`() {
        val halfPeso = bill(entry(1, ExpenseCategory.INSURANCE, day, "9950", PaymentFrequency.YEAR), entry(2, ExpenseCategory.PHONE, day, "200", PaymentFrequency.MONTH))
        same(BigDecimal("237.50"), halfPeso.total)
        assertEquals(BigDecimal("238"), halfPeso.total.setScale(0, java.math.RoundingMode.HALF_UP))
        val whole = bill(entry(1, ExpenseCategory.INSURANCE, day, "12000", PaymentFrequency.YEAR), entry(2, ExpenseCategory.PHONE, day, "300", PaymentFrequency.MONTH))
        same(BigDecimal("300"), whole.total)
        assertEquals(0, whole.total.subtract(BigDecimal("300")).signum())
        // The earlier weekly amount is added unchanged, after the division.
        same(BigDecimal("1737.50"), bill(entry(1, ExpenseCategory.INSURANCE, day, "9950", PaymentFrequency.YEAR),
            entry(2, ExpenseCategory.PHONE, day, "200", PaymentFrequency.MONTH), earlier = "1500").total)
        assertEquals(BigDecimal("1500.13"), bill(earlier = "1500.13").total)
    }

    @Test fun `add edit and remove each expense and the bill is always the sum`() {
        for (category in ExpenseCategory.entries) {
            val rows = mutableListOf<ExpenseVersion>()
            fun bill(date: LocalDate) = CostSchedule(emptyList(), expenses = rows).billAt(date)
            assertFalse(bill(day).configured); same(BigDecimal.ZERO, bill(day).total)
            rows += entry(1, category, day, "1300", PaymentFrequency.MONTH) // add: $300 a week
            same(BigDecimal("300"), bill(day).total); assertEquals(mapOf(category to BigDecimal("15600")), bill(day).yearly)
            assertFalse("Nothing before its date", bill(day.minusDays(1)).configured)
            rows += entry(2, category, day, "500", PaymentFrequency.WEEK) // edited the same day: the later row
            same(BigDecimal("500"), bill(day).total)
            rows += entry(3, category, day.plusDays(7), null, null) // removed a week later: a dated row
            same(BigDecimal("500"), bill(day.plusDays(6)).total)
            assertFalse(bill(day.plusDays(7)).configured); same(BigDecimal.ZERO, bill(day.plusDays(7)).total)
        }
        // All three and the earlier amount, each on its own date: $1,500, then + $300, + $300, + $69.
        val schedule = CostSchedule(emptyList(), listOf(CarCostVersion(1, day.minusDays(30), BigDecimal(1500), 0)), listOf(
            entry(1, ExpenseCategory.RENT, day, "650", PaymentFrequency.FORTNIGHT),
            entry(2, ExpenseCategory.INSURANCE, day.plusDays(1), "15600", PaymentFrequency.YEAR),
            entry(3, ExpenseCategory.PHONE, day.plusDays(2), "299", PaymentFrequency.MONTH)))
        same(BigDecimal("1500"), schedule.billAt(day.minusDays(1)).total)
        same(BigDecimal("1800"), schedule.billAt(day).total)
        same(BigDecimal("2100"), schedule.billAt(day.plusDays(1)).total)
        same(BigDecimal("2169"), schedule.billAt(day.plusDays(2)).total)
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
            entry(i + 1L, it, day.minusDays(1), "1300", PaymentFrequency.MONTH) })) // $300 a week each
        assertEquals(plain.contributions, withExpenses.contributions)
        assertEquals(plain.byApp, withExpenses.byApp)
        assertEquals(plain.tripContribution, withExpenses.tripContribution)
        assertEquals(plain.contributions.map { it.ratePerKm to it.ratePerHour }, withExpenses.contributions.map { it.ratePerKm to it.ratePerHour })
        // The per-day bill (old ledger, share card, fiscal PDF) is the bill on that day ÷ 7, through billAt.
        assertEquals(BigDecimal("214.29"), plain.carCost.setScale(2, java.math.RoundingMode.HALF_UP)) // 1,500 ÷ 7
        assertEquals(BigDecimal("342.86"), withExpenses.carCost.setScale(2, java.math.RoundingMode.HALF_UP)) // (1,500 + 900) ÷ 7
        assertEquals(listOf(day), withExpenses.carCharges.map { it.date })
    }
}
