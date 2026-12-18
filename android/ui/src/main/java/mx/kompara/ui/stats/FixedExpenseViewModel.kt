package mx.kompara.ui.stats

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import mx.kompara.data.accounting.*
import mx.kompara.data.settings.CarCostRepository
import mx.kompara.data.settings.FixedExpenseRepository
import java.math.BigDecimal
import java.time.*
import javax.inject.Inject

/** The phone's data in GB: the whole trimmed input as one non-negative decimal ("5", "1.5", "2,5"), else null. */
fun dataGbDecimal(text: String): BigDecimal? =
    text.trim().takeIf { it.matches(Regex("[0-9]+([.,][0-9]+)?")) }?.replace(',', '.')?.toBigDecimal()

/** One fixed-expense sheet (S-026). Closed while [category] is null. */
data class ExpenseSheetState(
    val category: ExpenseCategory? = null,
    val amount: String = "",
    val frequency: PaymentFrequency? = null,
    val provider: String = "",
    val plan: ExpensePlan? = null,
    val coversApps: AppCoverage? = null,
    val dataGb: String = "",
    val unlimitedData: Boolean = false,
    /** Rent and insurance only: the earlier weekly amount in force today, which still counts. */
    val earlier: BigDecimal? = null,
    val today: LocalDate = LocalDate.now(),
    val canRemove: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val confirmRemove: Boolean = false,
) {
    val open: Boolean get() = category != null
}

/**
 * The amount and how often it is paid are all a save needs; provider and plan never block it. A save takes effect today
 * and appends a row, as does Quitar (a dated removal), so past weeks keep their bill. The draft survives process death.
 */
@HiltViewModel
class FixedExpenseViewModel @Inject constructor(
    private val expenses: FixedExpenseRepository,
    private val car: CarCostRepository,
    private val clock: AppClock,
    private val zone: ZoneId,
    private val handle: SavedStateHandle,
) : ViewModel() {
    private val mutable = MutableStateFlow(ExpenseSheetState())
    val state = mutable.asStateFlow()
    /** The open sheet's reading of the day; declared before `init`, which can open a restored sheet. */
    private var sheet: Job? = null
    init { handle.get<String>(OPEN)?.let { open(ExpenseCategory.valueOf(it)) } }

    fun open(category: ExpenseCategory) {
        val restoring = handle.get<String>(OPEN) == category.name
        if (!restoring) DRAFT.forEach { handle.remove<String>(it) }
        handle[OPEN] = category.name
        sheet?.cancel()
        sheet = viewModelScope.launch {
            var loaded = false
            try {
                // TD-V4-79: while open, the notice, Quitar and the removal dialog's date follow the day; the draft never resets.
                clock.moments().map { it.atZone(zone).toLocalDate() }.distinctUntilChanged().collect { today ->
                    val schedule = CostSchedule(emptyList(), car.get(), expenses.get())
                    val saved = schedule.expenseAt(category, today)?.takeIf { it.amount != null }
                    val earlier = schedule.carAt(today)?.weeklyMxn?.takeIf { category.car && it.signum() > 0 }
                    if (loaded) { mutable.update { it.copy(earlier = earlier, today = today, canRemove = saved != null) }; return@collect }
                    fun <T> draft(key: String, kept: T, parse: (String) -> T): T = if (handle.contains(key)) parse(handle.get<String>(key)!!) else kept
                    mutable.value = ExpenseSheetState(category,
                        amount = draft(AMOUNT, saved?.amount?.stripTrailingZeros()?.toPlainString().orEmpty()) { it },
                        frequency = draft(EVERY, saved?.frequency) { PaymentFrequency.valueOf(it) },
                        provider = draft(PROVIDER, saved?.provider.orEmpty()) { it },
                        plan = draft(PLAN, saved?.plan) { it.ifEmpty { null }?.let(ExpensePlan::valueOf) },
                        coversApps = draft(APPS, saved?.coversApps) { it.ifEmpty { null }?.let(AppCoverage::valueOf) },
                        dataGb = draft(GB, saved?.dataGb?.stripTrailingZeros()?.toPlainString().orEmpty()) { it },
                        unlimitedData = draft(UNLIMITED, saved?.unlimitedData ?: false) { it.toBoolean() },
                        earlier = earlier, today = today, canRemove = saved != null)
                    loaded = true
                }
            } catch (e: Exception) { if (e is CancellationException) throw e
                // A re-read at midnight that fails keeps the open sheet as it is and only adds the error (Reintentar opens it again).
                val error = "No pudimos cargar este gasto. Inténtalo otra vez."
                if (loaded) mutable.update { it.copy(error = error) } else mutable.value = ExpenseSheetState(category, error = error) }
        }
    }

    private fun edit(key: String, value: String, change: (ExpenseSheetState) -> ExpenseSheetState) {
        if (state.value.saving || !state.value.open) return
        handle[key] = value
        mutable.value = change(state.value).copy(error = null)
    }
    fun amount(text: String) = edit(AMOUNT, text) { it.copy(amount = text) }
    fun frequency(frequency: PaymentFrequency) = edit(EVERY, frequency.name) { it.copy(frequency = frequency) }
    fun provider(text: String) = text.take(ExpenseVersion.PROVIDER_MAX).let { kept -> edit(PROVIDER, kept) { it.copy(provider = kept) } }
    /** Choosing the chosen plan again clears it: it is optional. */
    fun plan(plan: ExpensePlan) = plan.takeIf { it != state.value.plan }.let { next -> edit(PLAN, next?.name.orEmpty()) { it.copy(plan = next) } }
    fun coversApps(answer: AppCoverage) = answer.takeIf { it != state.value.coversApps }.let { next ->
        edit(APPS, next?.name.orEmpty()) { it.copy(coversApps = next) }
    }
    /** Kept as typed; [dataGbDecimal] reads it whole at save. Filtering here turned "5 GB + 2 GB" into 52 and "-5" into 5. */
    fun dataGb(text: String) {
        edit(GB, text) { it.copy(dataGb = text) }
        if (text.isNotBlank()) edit(UNLIMITED, "false") { it.copy(unlimitedData = false) }
    }
    fun unlimited() {
        val next = !state.value.unlimitedData
        edit(UNLIMITED, next.toString()) { it.copy(unlimitedData = next) }
        if (next) edit(GB, "") { it.copy(dataGb = "") }
    }
    fun dismiss() { if (!state.value.saving) {
        sheet?.cancel()
        handle.remove<String>(OPEN); DRAFT.forEach { handle.remove<String>(it) }
        mutable.value = ExpenseSheetState()
    } }
    fun confirmRemove(show: Boolean) { if (!state.value.saving) mutable.value = state.value.copy(confirmRemove = show) }

    fun save(remove: Boolean = false) {
        val s = state.value
        val category = s.category ?: return
        if (s.saving || (remove && !s.canRemove)) return
        val amount = carCostDecimal(s.amount)?.takeIf { it.signum() > 0 }
        if (!remove && amount == null) { mutable.value = s.copy(error = "Revisa este número"); return }
        if (!remove && s.frequency == null) { mutable.value = s.copy(error = "Elige cada cuánto lo pagas"); return }
        mutable.value = s.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val now = clock.nowMs()
                val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                if (remove) expenses.remove(category, today, now)
                else expenses.save(ExpenseVersion(0, category, today, amount, s.frequency, now,
                    provider = s.provider.trim().ifEmpty { null },
                    plan = s.plan,
                    coversApps = s.coversApps.takeIf { category == ExpenseCategory.INSURANCE },
                    // Anything but one clean figure is dropped, never a reason to refuse the save (rule 4).
                    dataGb = dataGbDecimal(s.dataGb).takeIf { category == ExpenseCategory.PHONE && !s.unlimitedData },
                    unlimitedData = s.unlimitedData && category == ExpenseCategory.PHONE))
                mutable.value = state.value.copy(saving = false); dismiss()
            } catch (e: Exception) { if (e is CancellationException) throw e
                mutable.value = state.value.copy(saving = false, confirmRemove = false, error = "No pudimos guardar este gasto. Inténtalo otra vez.") }
        }
    }

    private companion object {
        const val OPEN = "expenseOpen"
        const val AMOUNT = "expenseAmount"; const val EVERY = "expenseEvery"; const val PROVIDER = "expenseProvider"
        const val PLAN = "expensePlan"; const val APPS = "expenseApps"; const val GB = "expenseGb"; const val UNLIMITED = "expenseUnlimited"
        val DRAFT = listOf(AMOUNT, EVERY, PROVIDER, PLAN, APPS, GB, UNLIMITED)
    }
}
