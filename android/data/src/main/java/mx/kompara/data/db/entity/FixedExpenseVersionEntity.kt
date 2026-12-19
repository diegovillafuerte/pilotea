package mx.kompara.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import mx.kompara.data.accounting.*
import java.math.BigDecimal
import java.time.LocalDate

/**
 * S-026: the driver's fixed expenses (rent or financing, insurance, cell phone), dated and append-only like
 * `car_cost_versions`. Raw decimal strings and enum names; a null amount is a dated removal. Phone data only.
 */
@Entity(tableName = "fixed_expense_versions")
data class FixedExpenseVersionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val category: String,
    val effectiveFrom: String,
    val amountMxn: String?,
    val frequency: String?,
    val recordedAt: Long,
    val provider: String? = null,
    val plan: String? = null,
    val coversApps: String? = null,
    val dataGb: String? = null,
    val unlimitedData: Boolean = false,
) {
    fun toDomain() = ExpenseVersion(id, ExpenseCategory.valueOf(category), LocalDate.parse(effectiveFrom), amountMxn?.toBigDecimal(),
        frequency?.let(PaymentFrequency::valueOf), recordedAt, provider, plan?.let(ExpensePlan::valueOf),
        coversApps?.let(AppCoverage::valueOf), dataGb?.toBigDecimal(), unlimitedData)

    companion object {
        fun from(version: ExpenseVersion) = with(version) {
            FixedExpenseVersionEntity(id, category.name, effectiveFrom.toString(), amount?.toPlainString(), frequency?.name, recordedAt,
                provider, plan?.name, coversApps?.name, dataGb?.toPlainString(), unlimitedData)
        }
    }
}
