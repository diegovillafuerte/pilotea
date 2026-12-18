package mx.kompara.ui.stats

import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import mx.kompara.data.service.*
import mx.kompara.ui.components.StatusGlyph
import mx.kompara.ui.fixtures.DayFixture
import mx.kompara.ui.screens.LectorViewModel
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LectorViewModelTest {
    @Before fun before() { Dispatchers.setMain(Dispatchers.Unconfined); ScreenReaderState.setSilentLaneFailed(false); ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false) }
    @After fun after() { Dispatchers.resetMain(); ScreenReaderState.setSilentLaneFailed(false); ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false) }
    @Test fun `live readiness and the capture fallback share real sources and a stored pause turns back on`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val f = DayFixture(context); val day = f.day()
        fun at(time: String) = day.date.atTime(LocalTime.parse(time)).atZone(f.fixture.zone).toInstant().toEpochMilli()
        val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
            private var value = ReaderMemory()
            override fun load() = value
            override fun save(memory: ReaderMemory) { value = memory }
        }, Clock.fixed(day.money.window.asOf, f.fixture.zone))
        reader.observeEnvironment(true, false); reader.supportedApps(setOf(ReaderReadinessReducer.UBER, ReaderReadinessReducer.DIDI)); reader.bound(); reader.captureRunning(true)
        reader.disclosure(true)
        ScreenReaderState.setRunning(true)
        reader.readOffer(ReaderReadinessReducer.UBER, "live", at("14:32"), reader.captureToken())
        val vm = LectorViewModel(reader, WeekClock(f.fixture.zone), mx.kompara.data.settings.SettingsRepository(object :
            androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) ->
                androidx.datastore.preferences.core.Preferences) = transform(data.value).also { data.value = it }
        }))
        val store = ViewModelStore(); store.put("reader", vm)
        val collect = launch { vm.state.collect() }
        suspend fun await(predicate: (SemaforoState) -> Boolean = { true }) = withTimeout(10_000) { vm.state.filterNotNull().first(predicate) }
        try {
            assertEquals("Semáforo funcionando", await().title)
            assertNull(await().primary)
            assertEquals("Leyó tu última oferta · 14:32", await().apps.first().detail)
            // S7: the silent lane failed and nothing shares the screen: off, with Ganancias' cause and button.
            ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneFailed(true)
            val capture = await { it.primary == SemaforoAction.CAPTURE }
            assertEquals("Semáforo apagado", capture.title); assertEquals(StatusGlyph.OFF, capture.glyph)
            assertEquals("Este teléfono necesita otro permiso", capture.detail)
            ScreenReaderState.setRunning(true)
            assertEquals("Semáforo funcionando", await { it.primary == null }.title)
            ScreenReaderState.setRunning(false)
            assertEquals(SemaforoAction.CAPTURE, await { it.primary == SemaforoAction.CAPTURE }.primary)
            reader.observeEnvironment(false, false)
            assertEquals("Sin permiso, no leemos ofertas", await { it.primary == SemaforoAction.PERMISSION }.apps.first().detail)
            // The screen-capture fallback's own stop stores a pause; "Encender el semáforo" clears it.
            reader.observeEnvironment(true, false); reader.pauseUntilTomorrow()
            assertEquals("Detuviste el semáforo", await { it.primary == SemaforoAction.RESUME }.detail)
            vm.resume()
            assertNotEquals(SemaforoAction.RESUME, await { it.primary != SemaforoAction.RESUME }.primary)
            assertFalse(reader.state.value.paused)
        } finally { collect.cancelAndJoin(); val job = vm.viewModelScope.coroutineContext[Job]!!; store.clear(); job.join() }
    }

    /**
     * S7: the Semáforo screen, Ajustes and Ganancias share onboarding's screen-sharing condition. On Android 11+ the silent
     * lane is the reader until it fails; before the service binds nothing runs yet, and there is no screen sharing to ask
     * for: prepared, as Ganancias says. Once the lane failed with nothing sharing the screen, all three say off.
     */
    @Test fun `the Semáforo screen asks to share the screen exactly when Ganancias and Ajustes do`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val f = DayFixture(context); val day = f.day()
        val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
            private var value = ReaderMemory()
            override fun load() = value
            override fun save(memory: ReaderMemory) { value = memory }
        }, Clock.fixed(day.money.window.asOf, f.fixture.zone))
        reader.observeEnvironment(true, false); reader.supportedApps(setOf(ReaderReadinessReducer.UBER)); reader.disclosure(true)
        val vm = LectorViewModel(reader, WeekClock(f.fixture.zone), mx.kompara.data.settings.SettingsRepository(object :
            androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) ->
                androidx.datastore.preferences.core.Preferences) = transform(data.value).also { data.value = it }
        }))
        val store = ViewModelStore(); store.put("reader", vm)
        val collect = launch { vm.state.collect() }
        suspend fun await(predicate: (SemaforoState) -> Boolean = { true }) = withTimeout(10_000) { vm.state.filterNotNull().first(predicate) }
        try {
            val prepared = await { it.title == "Semáforo preparado" }
            assertNull(prepared.primary); assertEquals("Tu primera oferta lo confirma", prepared.detail)
            assertEquals("Preparado · permiso listo", settingsReaderText(reader.state.value))
            ScreenReaderState.setSilentLaneFailed(true)
            val off = await { it.primary == SemaforoAction.CAPTURE }
            assertEquals("Semáforo apagado", off.title); assertEquals(StatusGlyph.OFF, off.glyph)
        } finally { collect.cancelAndJoin(); val job = vm.viewModelScope.coroutineContext[Job]!!; store.clear(); job.join() }
    }

    private fun lector(settings: mx.kompara.data.settings.SettingsRepository) = LectorViewModel(ReaderReadinessRepository(object : ReaderMemoryStore {
        override fun load() = ReaderMemory()
        override fun save(memory: ReaderMemory) {}
    }, Clock.systemUTC()), WeekClock(ZoneId.of("America/Mexico_City")), settings)
    private val alertsOff = androidx.datastore.preferences.core.preferencesOf(
        androidx.datastore.preferences.core.booleanPreferencesKey("reader_alerts_enabled") to false)

    /** TD-V4-98: the notices row keeps what it showed through a failed write and a failed read, and comes back on its own. */
    @Test fun `the notices row keeps what it showed through a failed write and read and recovers`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val file = FailingReads(alertsOff); val settings = mx.kompara.data.settings.SettingsRepository(file)
        val vm = lector(settings)
        try {
            backgroundScope.launch { vm.noticesOff.collect() }
            runCurrent()
            assertTrue(vm.noticesOff.value)
            file.failWriteThenReads(settings)
            advanceTimeBy(10_000)
            assertTrue("keeps what it showed", vm.noticesOff.value)
            file.readsAgain(androidx.datastore.preferences.core.emptyPreferences())
            advanceTimeBy(30_000)
            assertFalse(vm.noticesOff.value)
        } finally { vm.viewModelScope.cancel() }
    }

    /** Passes before and after the retry: with a file that reads, the row's values arrive as before, from one read, at once. */
    @Test fun `with a file that reads, the notices row shows the same values as before`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val file = FailingReads(); val settings = mx.kompara.data.settings.SettingsRepository(file)
        val vm = lector(settings)
        try {
            val seen = mutableListOf<Boolean>()
            backgroundScope.launch { vm.noticesOff.collect { seen += it } }
            runCurrent()
            settings.setReaderAlertsEnabled(false); runCurrent()
            settings.setShareWeeklyReminderEnabled(false); runCurrent()
            settings.setReaderAlertsEnabled(true); runCurrent()
            settings.setShareWeeklyReminderEnabled(true); runCurrent()
            assertEquals(listOf(false, true, false), seen)
            assertEquals(1, file.reads)
            assertEquals(0L, currentTime)
        } finally { vm.viewModelScope.cancel() }
    }

    /**
     * DataStore publishes a failed read to every collector, the root's too: a screen keeps what it showed and recovers
     * alone, but the root shows its start-up error over it, and only "Reintentar" brings the app back.
     */
    @Test fun `a failure every collector sees puts the root's Reintentar over screens that recover alone`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val onboarded = androidx.datastore.preferences.core.booleanPreferencesKey(mx.kompara.data.settings.SettingsSerialization.KEY_ONBOARDING_COMPLETED)
        val file = FailingReads(androidx.datastore.preferences.core.preferencesOf(onboarded to true,
            androidx.datastore.preferences.core.booleanPreferencesKey("reader_alerts_enabled") to false))
        val settings = mx.kompara.data.settings.SettingsRepository(file)
        val root = mx.kompara.ui.onboarding.RootViewModel(settings); val lector = lector(settings)
        try {
            backgroundScope.launch { root.route.collect() }; backgroundScope.launch { lector.noticesOff.collect() }
            runCurrent()
            assertEquals(mx.kompara.ui.onboarding.RootRoute.MAIN, root.route.value); assertTrue(lector.noticesOff.value)
            file.failWriteThenReads(settings)
            advanceTimeBy(10_000)
            assertEquals(mx.kompara.ui.onboarding.RootRoute.UNREADABLE, root.route.value)
            assertTrue("the screen keeps what it showed", lector.noticesOff.value)
            file.readsAgain(androidx.datastore.preferences.core.preferencesOf(onboarded to true))
            advanceTimeBy(30_001)
            assertFalse("the screen recovered alone", lector.noticesOff.value)
            assertEquals("the root waits for Reintentar", mx.kompara.ui.onboarding.RootRoute.UNREADABLE, root.route.value)
            root.retry(); runCurrent()
            assertEquals(mx.kompara.ui.onboarding.RootRoute.MAIN, root.route.value)
        } finally { root.viewModelScope.cancel(); lector.viewModelScope.cancel() }
    }
}
