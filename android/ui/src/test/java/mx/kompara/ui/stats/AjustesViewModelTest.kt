package mx.kompara.ui.stats

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.lifecycle.*
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import mx.kompara.data.accounting.*
import mx.kompara.data.db.KomparaDatabase
import mx.kompara.data.service.*
import mx.kompara.data.settings.*
import mx.kompara.sync.auth.AuthRepository
import mx.kompara.sync.api.ApiClient
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AjustesViewModelTest {
    @Before fun before() = Dispatchers.setMain(Dispatchers.Unconfined)
    @After fun after() = Dispatchers.resetMain()
    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    @Test fun `the six rows observe saved costs car limits basis account and real readiness without reopening`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { throw java.io.IOException("offline") })
        val store = ViewModelStore()
        var collecting: Job? = null
        var vmJob: Job? = null
        try {
            val zone = ZoneId.of("America/Mexico_City")
            val now = LocalDate.parse("2026-10-19").atTime(7, 30).atZone(zone).toInstant()
            val running = CostProfileRepository(db.costProfileDao()); val car = CarCostRepository(db.carCostDao())
            val expenses = FixedExpenseRepository(db.fixedExpenseDao())
            running.saveRunningCosts(RunningCostInputs.TYPICAL, now.toEpochMilli(), now.toEpochMilli(), CostConfirmation.TYPICAL)
            val prefs = SettingsRepository(Memory())
            val auth = AuthRepository(Memory(), ApiClient(http, "https://test.invalid", { null }, { "test" }), kotlinx.serialization.json.Json, devBypassEnabled = false)
            val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
                override fun load() = ReaderMemory()
                override fun save(memory: ReaderMemory) {}
            }, Clock.fixed(now, zone))
            reader.observeEnvironment(false, false)
            val vm = AjustesViewModel(prefs, running, car, expenses, reader, auth, AppClock { now.toEpochMilli() }, zone)
            store.put("vm", vm); vmJob = vm.viewModelScope.coroutineContext[Job]
            collecting = launch { vm.state.collect() }
            suspend fun await(predicate: (AjustesState) -> Boolean) = withTimeout(10000) { vm.state.filterNotNull().first(predicate) }
            val first = await { it.firstPermission }
            assertEquals("Entrar con WhatsApp", first.account)
            assertEquals("$2.84 por km", first.costs)
            assertEquals("$8.00 · $6.00 por km, neto", first.limits)
            prefs.setCity(mx.kompara.data.model.City.CDMX)
            assertEquals("Entrar con WhatsApp · CDMX y Edomex", await { it.account.endsWith("Edomex") }.account)
            running.saveRunningCosts(RunningCostInputs(RunningCostMode.DIRECT, directPerKm = BigDecimal("3.75")), now.toEpochMilli(), now.toEpochMilli())
            assertEquals("$3.75 por km", await { it.costs.startsWith("$3.75") }.costs)
            car.save(BigDecimal("1500"), now.atZone(zone).toLocalDate(), now.toEpochMilli())
            assertEquals("$3.75 por km · coche $1,500 a la semana", await { it.costs.contains("coche") }.costs)
            prefs.saveLimits(PlatformThreshold.DEFAULT.copy(redPerKmMxn = 6.5), PreferredMetric.IPK)
            assertEquals("$8.00 · $6.50 por km, neto", await { it.limits.contains("6.50") }.limits)
            reader.observeEnvironment(true, false)
            assertEquals("Preparado · permiso listo", await { it.reader.startsWith("Preparado") }.reader)
            // A car removed from today is no longer in force.
            car.remove(now.atZone(zone).toLocalDate(), now.toEpochMilli())
            assertEquals("$3.75 por km", await { !it.costs.contains("coche") }.costs)
            // S-026: the row names what the bill holds, through the same bill as Semana.
            expenses.save(ExpenseVersion(0, ExpenseCategory.PHONE, now.atZone(zone).toLocalDate(), BigDecimal(299), PaymentFrequency.MONTH, 0))
            assertEquals("$3.75 por km · celular $69 a la semana", await { it.costs.contains("celular") }.costs)
            expenses.save(ExpenseVersion(0, ExpenseCategory.RENT, now.atZone(zone).toLocalDate(), BigDecimal(1400), PaymentFrequency.WEEK, 0))
            assertEquals("$3.75 por km · coche y celular $1,469 a la semana", await { it.costs.contains("coche y") }.costs)
        } finally { collecting?.cancelAndJoin(); store.clear(); vmJob?.join(); http.close(); db.close() }
    }

    /**
     * S7: on a phone that reads only while it shares the screen (below Android 11, or after the silent lane failed), with
     * Accessibility granted and nothing sharing it, Ganancias says "Semáforo apagado · falta otro permiso". Ajustes says
     * the same, not "Preparado · permiso listo".
     */
    @Test fun `with screen sharing needed and missing the reader row says off like Ganancias`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { throw java.io.IOException("offline") })
        val store = ViewModelStore()
        var collecting: Job? = null
        var vmJob: Job? = null
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(true)
        try {
            val zone = ZoneId.of("America/Mexico_City")
            val now = LocalDate.parse("2026-10-19").atTime(7, 30).atZone(zone).toInstant()
            val auth = AuthRepository(Memory(), ApiClient(http, "https://test.invalid", { null }, { "test" }), kotlinx.serialization.json.Json, devBypassEnabled = false)
            val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
                override fun load() = ReaderMemory()
                override fun save(memory: ReaderMemory) {}
            }, Clock.fixed(now, zone))
            reader.observeEnvironment(true, false); reader.bound(); reader.disclosure(true)
            val vm = AjustesViewModel(SettingsRepository(Memory()), CostProfileRepository(db.costProfileDao()), CarCostRepository(db.carCostDao()),
                FixedExpenseRepository(db.fixedExpenseDao()), reader, auth, AppClock { now.toEpochMilli() }, zone)
            store.put("vm", vm); vmJob = vm.viewModelScope.coroutineContext[Job]
            collecting = launch { vm.state.collect() }
            val row = withTimeout(10000) { vm.state.filterNotNull().first() }
            assertEquals("Apagado · falta otro permiso", row.reader)
            assertEquals(mx.kompara.ui.components.StatusGlyph.OFF, row.glyph)
            ScreenReaderState.setRunning(true)
            assertEquals("Preparado · permiso listo", withTimeout(10000) { vm.state.filterNotNull().first { it.reader.startsWith("Preparado") } }.reader)
        } finally {
            collecting?.cancelAndJoin(); store.clear(); vmJob?.join(); http.close(); db.close()
            ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneFailed(false)
        }
    }

    @Test fun `the limits row says its unit and basis in every combination`() {
        val km = PlatformThreshold(8.0, 200.0, 6.0, 150.0)
        assertEquals("$8.00 · $6.00 por km, neto", ThresholdEditor.summary(LimitDraft.from(km, PreferredMetric.IPK, RateBasis.NET)))
        assertEquals("$200 · $150 por hora, neto", ThresholdEditor.summary(LimitDraft.from(km, PreferredMetric.IPH, RateBasis.NET)))
        val gross = PlatformThreshold(11.0, 280.0, 9.0, 230.0)
        assertEquals("$11.00 · $9.00 por km, bruto", ThresholdEditor.summary(LimitDraft.from(gross, PreferredMetric.IPK, RateBasis.GROSS)))
        assertEquals("$280 · $230 por hora, bruto", ThresholdEditor.summary(LimitDraft.from(gross, PreferredMetric.IPH, RateBasis.GROSS)))
        assertEquals("$315.25 · $150 por hora, neto", ThresholdEditor.summary(LimitDraft.from(km.copy(minPerHourMxn = 315.25), PreferredMetric.IPH)))
        // Bills built through billAt from real entries; every expected string is written out.
        val day = LocalDate.parse("2026-12-14")
        fun schedule(earlier: String?, vararg entries: Triple<ExpenseCategory, String, PaymentFrequency>) = CostSchedule(emptyList(),
            listOfNotNull(earlier?.let { CarCostVersion(1, day, BigDecimal(it), 0) }),
            entries.mapIndexed { i, (category, amount, every) -> ExpenseVersion(i + 1L, category, day, BigDecimal(amount), every, 0) })
        assertEquals("$2.84 por km", costsSummary(BigDecimal("2.8417"), null))
        assertEquals("Sin confirmar · coche $1,500 a la semana", costsSummary(null, schedule("1500").billAt(day)))
        assertEquals("$2.84 por km", costsSummary(BigDecimal("2.8417"), schedule(null).billAt(day)))
        assertEquals("$2.84 por km · coche $0 a la semana", costsSummary(BigDecimal("2.8417"), schedule("0").billAt(day)))
        assertEquals("$2.84 por km · coche $400 a la semana", costsSummary(BigDecimal("2.8417"), schedule(null,
            Triple(ExpenseCategory.INSURANCE, "7800", PaymentFrequency.YEAR), Triple(ExpenseCategory.RENT, "250", PaymentFrequency.WEEK)).billAt(day)))
        assertEquals("$2.84 por km · celular $69 a la semana", costsSummary(BigDecimal("2.8417"),
            schedule(null, Triple(ExpenseCategory.PHONE, "299", PaymentFrequency.MONTH)).billAt(day)))
        // Codex: $9,950 a year + $200 a month is $237.50 a week, shown $238 (divided entry by entry it was 237.4999…, $237).
        val halfPeso = schedule(null, Triple(ExpenseCategory.INSURANCE, "9950", PaymentFrequency.YEAR), Triple(ExpenseCategory.PHONE, "200", PaymentFrequency.MONTH))
        assertEquals("Sin confirmar · coche y celular $238 a la semana", costsSummary(null, halfPeso.billAt(day)))
        assertEquals("En total: $238 a la semana", fixedCostRows(halfPeso, day, earlierPresent = false).total)
        assertEquals("$2.84 por km · coche y celular $1,737 a la semana", costsSummary(BigDecimal("2.8417"), schedule("1500",
            Triple(ExpenseCategory.INSURANCE, "9950", PaymentFrequency.YEAR), Triple(ExpenseCategory.PHONE, "199.50", PaymentFrequency.MONTH)).billAt(day)))
        assertEquals("+52 55 1234 5678 · CDMX y Edomex", accountSummary("+525512345678", mx.kompara.data.model.City.CDMX))
        assertEquals("Entrar con WhatsApp", accountSummary(null, null))
    }
}
