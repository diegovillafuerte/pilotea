package mx.kompara.data.accounting

import java.math.BigDecimal
import java.time.LocalDate

/** The driver's fixed expenses (S-026), one entry each. [car]: part of the car, not the phone, in the bill's name. */
enum class ExpenseCategory(val car: Boolean) { RENT(true), INSURANCE(true), PHONE(false) }

/** How often an expense is paid, by payments per year. */
enum class PaymentFrequency(val perYear: Int) { WEEK(52), FORTNIGHT(24), MONTH(12), YEAR(1) }

/** The type of plan, each kind belonging to one category; optional, stored so entries compare between drivers later. */
enum class ExpensePlan(val category: ExpenseCategory) {
    RENTAL(ExpenseCategory.RENT), FINANCING(ExpenseCategory.RENT),
    COMPREHENSIVE(ExpenseCategory.INSURANCE), LIMITED(ExpenseCategory.INSURANCE), LIABILITY(ExpenseCategory.INSURANCE),
    PREPAID(ExpenseCategory.PHONE), MONTHLY(ExpenseCategory.PHONE),
}

/** Whether an insurance covers driving for apps, as the driver knows it. */
enum class AppCoverage { YES, NO, UNKNOWN }

/**
 * One dated entry of one expense, append-only like [CarCostVersion]: the latest row on or before a date is in force.
 * Null [amount] (and [frequency]) is a dated removal. Provider and plan are optional and never change the bill.
 */
data class ExpenseVersion(
    val id: Long,
    val category: ExpenseCategory,
    val effectiveFrom: LocalDate,
    val amount: BigDecimal?,
    val frequency: PaymentFrequency?,
    val recordedAt: Long,
    val provider: String? = null,
    val plan: ExpensePlan? = null,
    /** Insurance only. */
    val coversApps: AppCoverage? = null,
    /** Phone only: the plan's data in GB, or [unlimitedData]. */
    val dataGb: BigDecimal? = null,
    val unlimitedData: Boolean = false,
) {
    init {
        require((amount == null) == (frequency == null)) { "An entry has both an amount and a frequency, or neither" }
        require(amount == null || amount.signum() > 0)
        require(plan == null || plan.category == category)
        require(coversApps == null || category == ExpenseCategory.INSURANCE)
        require(dataGb == null && !unlimitedData || category == ExpenseCategory.PHONE)
        require(dataGb == null || dataGb.signum() >= 0 && !unlimitedData)
        require(provider == null || provider.isNotBlank() && provider.length <= PROVIDER_MAX)
    }

    /**
     * amount × payments per year, exact (no rounding). Never divided on its own: [WeeklyBill] adds the entries' yearly
     * amounts and divides once by 52, so $9,950 a year + $200 a month is $237.50 a week, not 237.4999…
     */
    val yearly: BigDecimal? get() = amount?.multiply(BigDecimal(frequency!!.perYear))

    companion object {
        const val PROVIDER_MAX = 40
    }
}

/** What the weekly bill holds, for its name: only car expenses, only the phone, or both. */
enum class BillHolds { CAR, PHONE, CAR_AND_PHONE }

/**
 * The weekly bill on one date ([CostSchedule.billAt]): the earlier weekly amount in force ("Renta, crédito o seguro",
 * zero included), unchanged, plus the expenses' yearly amounts ([ExpenseVersion.yearly]) added exactly and divided
 * once by 52 in [MONEY_CONTEXT]. Rounded only when shown; nothing here changes a rate or a verdict.
 */
data class WeeklyBill(val earlier: BigDecimal?, val yearly: Map<ExpenseCategory, BigDecimal>) {
    val total: BigDecimal get() = if (yearly.isEmpty()) earlier ?: BigDecimal.ZERO
        else yearly.values.fold(BigDecimal.ZERO, BigDecimal::add).divide(WEEKS_PER_YEAR, MONEY_CONTEXT)
            .let { weekly -> earlier?.add(weekly) ?: weekly }

    /** Something is set on that date: the earlier amount (an explicit zero counts) or an expense. */
    val configured: Boolean get() = earlier != null || yearly.isNotEmpty()

    /** By what is set: the earlier amount, rent and insurance are the car's; null when nothing is. */
    val holds: BillHolds? get() {
        val car = earlier != null || yearly.keys.any { it.car }
        val phone = yearly.keys.any { !it.car }
        return when { car && phone -> BillHolds.CAR_AND_PHONE; car -> BillHolds.CAR; phone -> BillHolds.PHONE; else -> null }
    }

    private companion object { val WEEKS_PER_YEAR = BigDecimal(52) }
}
