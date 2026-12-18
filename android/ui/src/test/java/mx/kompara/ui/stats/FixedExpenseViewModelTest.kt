package mx.kompara.ui.stats

import androidx.lifecycle.*
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import mx.kompara.data.accounting.*
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.settings.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.*

/** S-026, B-093: the three fixed-expense sheets on a real database. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FixedExpenseViewModelTest {
    @Before fun before() = Dispatchers.setMain(Dispatchers.Unconfined)
    @After fun after() = Dispatchers.resetMain()

    private class Harness : AutoCloseable {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        val car = CarCostRepository(db.carCostDao())
        var failSave = false
        var failRead = false
        val expenses = FixedExpenseRepository(object : mx.kompara.data.db.dao.FixedExpenseDao by db.fixedExpenseDao() {
            override suspend fun insert(version: mx.kompara.data.db.entity.FixedExpenseVersionEntity): Long {
                if (failSave) throw java.io.IOException("disk full")
                return db.fixedExpenseDao().insert(version)
            }
            override suspend fun versions(): List<mx.kompara.data.db.entity.FixedExpenseVersionEntity> {
                if (failRead) throw java.io.IOException("read failed")
                return db.fixedExpenseDao().versions()
            }
        })
        val zone: ZoneId = ZoneId.of("America/Mexico_City")
        var now: Instant = LocalDate.parse("2026-12-14").atTime(7, 30).atZone(zone).toInstant()
        val today: LocalDate get() = now.atZone(zone).toLocalDate()
        private val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()
        fun vm(handle: SavedStateHandle = SavedStateHandle()) = FixedExpenseViewModel(expenses, car, AppClock { now.toEpochMilli() }, zone, handle)
            .also { store.put(jobs.size.toString(), it); jobs += it.viewModelScope.coroutineContext[Job]!! }
        suspend fun bill(date: LocalDate = today) = CostSchedule(emptyList(), car.get(), expenses.get()).billAt(date)
        override fun close() { store.clear(); runBlocking { jobs.forEach { it.join() } }; db.close() }
    }

    private suspend fun FixedExpenseViewModel.opened() = withTimeout(10000) { state.first { it.open } }
    private suspend fun FixedExpenseViewModel.closed() = withTimeout(10000) { state.first { !it.open } }

    @Test fun `each expense adds with an amount and a frequency alone, edits and removes, and the bill is their sum`() = runBlocking {
        Harness().use { h ->
            val vm = h.vm()
            // $1,300, $2,600 and $299 a month are $300, $600 and $69 a week: $300, $900, $969.
            for ((category, amount, total) in listOf(Triple(ExpenseCategory.RENT, "1,300", "300"),
                    Triple(ExpenseCategory.INSURANCE, "2600", "900"), Triple(ExpenseCategory.PHONE, "299", "969"))) {
                vm.open(category); assertFalse(vm.opened().canRemove)
                vm.amount(amount); vm.frequency(PaymentFrequency.MONTH)
                vm.save(); vm.closed()
                val saved = h.expenses.get().last()
                assertEquals(category, saved.category); assertEquals(h.today, saved.effectiveFrom)
                assertNull(saved.provider); assertNull(saved.plan); assertNull(saved.coversApps); assertNull(saved.dataGb)
                assertEquals(0, BigDecimal(total).compareTo(h.bill().total))
            }
            // Edit: the sheet opens with what is saved; the new row wins from today. $325 a quincena is $150 a week: $1,050.
            vm.open(ExpenseCategory.PHONE)
            val phone = vm.opened(); assertEquals("299", phone.amount); assertEquals(PaymentFrequency.MONTH, phone.frequency); assertTrue(phone.canRemove)
            vm.amount("325"); vm.frequency(PaymentFrequency.FORTNIGHT); vm.save(); vm.closed()
            assertEquals(0, BigDecimal("1050").compareTo(h.bill().total))
            // Remove tomorrow: today keeps its bill, a dated row stops it from tomorrow ($1,050 − $300).
            h.now = h.now.plus(Duration.ofDays(1))
            vm.open(ExpenseCategory.RENT); vm.opened(); vm.confirmRemove(true); vm.save(remove = true); vm.closed()
            assertEquals(0, BigDecimal("1050").compareTo(h.bill(h.today.minusDays(1)).total))
            assertEquals(0, BigDecimal("750").compareTo(h.bill().total))
            assertNull(h.expenses.get().last().amount)
            assertEquals(4 + 1, h.expenses.get().size) // three adds, one edit, one removal: nothing rewritten
            vm.open(ExpenseCategory.RENT); assertFalse(vm.opened().canRemove); assertEquals("", vm.state.value.amount)
        }
    }

    @Test fun `the amount and the frequency are required, provider and plan never block`() = runBlocking {
        Harness().use { h ->
            val vm = h.vm(); vm.open(ExpenseCategory.PHONE); vm.opened()
            vm.save(); assertEquals("Revisa este número", vm.state.value.error)
            vm.amount("0"); vm.save(); assertEquals("Revisa este número", vm.state.value.error)
            vm.amount("349.90"); vm.save(); assertEquals("Elige cada cuánto lo pagas", vm.state.value.error)
            assertTrue(h.expenses.get().isEmpty())
            // An unreadable data figure and a very long name do not stop the save.
            vm.frequency(PaymentFrequency.MONTH); vm.dataGb("1.2.3"); vm.provider("Telcel ".repeat(10))
            assertEquals(ExpenseVersion.PROVIDER_MAX, vm.state.value.provider.length)
            vm.save(); vm.closed()
            val saved = h.expenses.get().single()
            assertEquals(BigDecimal("349.90"), saved.amount); assertNull(saved.dataGb); assertEquals("Telcel Telcel Telcel Telcel Telcel Telce", saved.provider)
        }
    }

    @Test fun `the plan is optional, can be cleared, and only what belongs to the category is kept`() = runBlocking {
        Harness().use { h ->
            val vm = h.vm(); vm.open(ExpenseCategory.INSURANCE); vm.opened()
            vm.amount("800"); vm.frequency(PaymentFrequency.MONTH); vm.provider("  Qualitas ")
            vm.plan(ExpensePlan.LIMITED); vm.plan(ExpensePlan.COMPREHENSIVE); vm.coversApps(AppCoverage.NO); vm.coversApps(AppCoverage.NO)
            assertNull(vm.state.value.coversApps) // chosen again: cleared
            vm.save(); vm.closed()
            h.expenses.get().single().let { assertEquals("Qualitas", it.provider); assertEquals(ExpensePlan.COMPREHENSIVE, it.plan); assertNull(it.coversApps) }
            vm.open(ExpenseCategory.PHONE); vm.opened()
            vm.amount("200"); vm.frequency(PaymentFrequency.MONTH); vm.plan(ExpensePlan.PREPAID); vm.dataGb("5")
            vm.unlimited(); assertEquals("", vm.state.value.dataGb); assertTrue(vm.state.value.unlimitedData)
            vm.save(); vm.closed()
            h.expenses.get().last().let { assertTrue(it.unlimitedData); assertNull(it.dataGb); assertEquals(ExpensePlan.PREPAID, it.plan) }
            vm.open(ExpenseCategory.PHONE); vm.opened(); vm.dataGb("2,5"); assertFalse(vm.state.value.unlimitedData); vm.save(); vm.closed()
            assertEquals(BigDecimal("2.5"), h.expenses.get().last().dataGb)
        }
    }

    /** Codex review: "5 GB + 2 GB" was filtered to 52 and saved as 52 GB; "-5" became 5. The whole input is one figure or none. */
    @Test fun `the phone's data is kept only when the whole input is one clean figure, and never blocks the save`() = runBlocking {
        Harness().use { h ->
            val vm = h.vm()
            for ((typed, expected) in listOf("5 GB + 2 GB" to null, "-5" to null, " 5 " to BigDecimal("5"), "1.5" to BigDecimal("1.5"),
                    "2,5" to BigDecimal("2.5"), "0" to BigDecimal("0"), "5 GB" to null, "1.2.3" to null, "" to null)) {
                vm.open(ExpenseCategory.PHONE); vm.opened()
                vm.amount("299"); vm.frequency(PaymentFrequency.MONTH); vm.dataGb(typed)
                assertEquals(typed, vm.state.value.dataGb) // shown as typed
                vm.save(); vm.closed()
                val saved = h.expenses.get().last()
                assertEquals("\"$typed\"", expected, saved.dataGb); assertEquals(BigDecimal("299"), saved.amount)
            }
            assertEquals(9, h.expenses.get().size)
        }
        assertNull(dataGbDecimal("5 GB + 2 GB")); assertNull(dataGbDecimal("-5")); assertEquals(BigDecimal("52"), dataGbDecimal("52"))
    }

    @Test fun `a draft survives process death and a fresh sheet starts from what is saved`() = runBlocking {
        Harness().use { h ->
            val handle = SavedStateHandle(); val vm = h.vm(handle)
            vm.open(ExpenseCategory.RENT); vm.opened()
            vm.amount("700"); vm.frequency(PaymentFrequency.WEEK); vm.provider("Juan"); vm.plan(ExpensePlan.FINANCING)
            val restoredHandle = SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) })
            val restored = h.vm(restoredHandle)
            val state = restored.opened()
            assertEquals(ExpenseCategory.RENT, state.category); assertEquals("700", state.amount); assertEquals(PaymentFrequency.WEEK, state.frequency)
            assertEquals("Juan", state.provider); assertEquals(ExpensePlan.FINANCING, state.plan)
            restored.plan(ExpensePlan.FINANCING) // cleared, and the clearing survives too
            val again = h.vm(SavedStateHandle(restoredHandle.keys().associateWith { restoredHandle.get<Any?>(it) })).opened()
            assertNull(again.plan); assertEquals("700", again.amount)
            restored.dismiss(); assertFalse(restored.state.value.open)
            restored.open(ExpenseCategory.RENT); assertEquals("", restored.opened().amount)
        }
    }

    @Test fun `rent and insurance say the earlier weekly amount still counts, the phone does not`() = runBlocking {
        Harness().use { h ->
            h.car.save(BigDecimal(1500), h.today.minusDays(30), 0)
            val vm = h.vm()
            for (category in ExpenseCategory.entries) {
                vm.open(category)
                assertEquals(category.name, if (category.car) BigDecimal(1500) else null, vm.opened().earlier)
                vm.dismiss()
            }
            h.car.remove(h.today, 1)
            vm.open(ExpenseCategory.RENT); assertNull(vm.opened().earlier)
        }
    }

    /**
     * TD-V4-79: an open sheet follows the day: its notice, Quitar and the removal dialog's date, never the draft. The rent
     * was removed from tomorrow (a dated row), so at midnight Quitar goes; the car amount set from tomorrow brings the notice.
     */
    @Test fun `an open sheet follows the day across midnight and keeps its draft`() = runBlocking {
        Harness().use { h ->
            h.now = h.today.atTime(23, 59, 59).atZone(h.zone).toInstant()
            val first = h.today
            h.car.save(BigDecimal(1500), first.plusDays(1), 0)
            h.expenses.save(ExpenseVersion(0, ExpenseCategory.RENT, first, BigDecimal(700), PaymentFrequency.WEEK, 0))
            h.expenses.remove(ExpenseCategory.RENT, first.plusDays(1), 1)
            val vm = h.vm(); vm.open(ExpenseCategory.RENT)
            val before = vm.opened()
            assertNull(before.earlier); assertTrue(before.canRemove); assertEquals(first, before.today)
            vm.amount("800"); vm.provider("Juan")
            h.now = h.now.plusSeconds(2)
            val after = withTimeout(10000) { vm.state.first { it.today != first } }
            assertEquals(first.plusDays(1), after.today)
            assertEquals(BigDecimal(1500), after.earlier) // the car amount set from today now counts, so the notice shows
            assertFalse("removed from today: nothing left to remove", after.canRemove)
            assertEquals("800", after.amount); assertEquals("Juan", after.provider); assertEquals(PaymentFrequency.WEEK, after.frequency)
            vm.confirmRemove(true); assertEquals(first.plusDays(1), vm.state.value.today)
        }
    }

    /** Codex: a midnight re-read that fails keeps the sheet as it is (draft, notice, Quitar) and only adds the error. */
    @Test fun `a failed midnight re-read keeps the open sheet and adds the error`() = runBlocking {
        Harness().use { h ->
            h.now = h.today.atTime(23, 59, 59).atZone(h.zone).toInstant()
            val first = h.today
            h.car.save(BigDecimal(1500), first.minusDays(7), 0)
            h.expenses.save(ExpenseVersion(0, ExpenseCategory.RENT, first, BigDecimal(700), PaymentFrequency.WEEK, 0))
            val vm = h.vm(); vm.open(ExpenseCategory.RENT); vm.opened()
            vm.amount("800"); vm.frequency(PaymentFrequency.MONTH)
            h.failRead = true; h.now = h.now.plusSeconds(2)
            val failed = withTimeout(10000) { vm.state.first { it.error != null } }
            assertEquals("No pudimos cargar este gasto. Inténtalo otra vez.", failed.error)
            assertEquals(ExpenseCategory.RENT, failed.category); assertEquals("800", failed.amount)
            assertEquals(PaymentFrequency.MONTH, failed.frequency); assertEquals(BigDecimal(1500), failed.earlier); assertTrue(failed.canRemove)
            // Reintentar opens it again with the draft.
            h.failRead = false; vm.open(ExpenseCategory.RENT)
            val again = withTimeout(10000) { vm.state.first { it.error == null && it.today != first } }
            assertEquals("800", again.amount); assertEquals(PaymentFrequency.MONTH, again.frequency)
        }
    }

    @Test fun `a failed save keeps the sheet and its draft`() = runBlocking {
        Harness().use { h ->
            val vm = h.vm(); vm.open(ExpenseCategory.PHONE); vm.opened()
            vm.amount("299"); vm.frequency(PaymentFrequency.MONTH); h.failSave = true; vm.save()
            withTimeout(10000) { vm.state.first { it.error != null } }
            assertTrue(vm.state.value.open); assertEquals("299", vm.state.value.amount); assertFalse(vm.state.value.saving)
            assertEquals("No pudimos guardar este gasto. Inténtalo otra vez.", vm.state.value.error)
            h.failSave = false; vm.save(); vm.closed()
            assertEquals(1, h.expenses.get().size)
        }
    }
}
