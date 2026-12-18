package mx.kompara.capture

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mx.kompara.data.db.dao.OfferPresentationDao
import mx.kompara.data.db.entity.OfferPresentationEntity
import mx.kompara.data.service.*
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.data.settings.SettingsSerialization
import mx.kompara.parsers.spec.ActiveSpecProvider
import mx.kompara.parsers.spec.LoadedSpecs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock

/**
 * S1: the monitor is what feeds the stored answer to the disclosure into the shared capture gate. With Android's
 * permission granted and the service bound, the gate opens only on a stored yes (or 0.1.x's history of one), stays
 * closed while the answer loads, and closes again on a stored no.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderReadinessMonitorTest {
    /** Preferences that have not loaded until [loaded] holds a value. */
    private class Store : DataStore<Preferences> {
        val loaded = MutableStateFlow<Preferences?>(null)
        override val data = loaded.filterNotNull()
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(loaded.value ?: emptyPreferences()).also { loaded.value = it }
    }

    @Test fun `the gate opens only on the stored yes and stays closed until it loads`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ComponentName(context, KomparaAccessibilityService::class.java).flattenToString())
        val readiness = ReaderReadinessRepository(object : ReaderMemoryStore {
            override fun load() = ReaderMemory()
            override fun save(memory: ReaderMemory) {}
        }, Clock.systemDefaultZone())
        val store = Store()
        val monitor = ReaderReadinessMonitor(context, readiness, object : ActiveSpecProvider {
            override val specs = emptyFlow<LoadedSpecs>()
        }, object : OfferPresentationDao {
            override fun observeSuppressedCount(from: Long, until: Long) = flowOf(0)
            override suspend fun record(presentation: OfferPresentationEntity) {}
            override suspend fun forSession(sessionId: String): OfferPresentationEntity? = null
            override suspend fun seenBetween(from: Long, until: Long) = emptyList<OfferPresentationEntity>()
        }, SettingsRepository(store))
        readiness.bound()
        monitor.start(backgroundScope); runCurrent()
        assertTrue(readiness.state.value.permission == true && readiness.state.value.bound)
        assertFalse("closed while the stored answer loads", readiness.canRead())

        val answer = booleanPreferencesKey("reader_disclosure_v3")
        store.loaded.value = preferencesOf(answer to true); runCurrent()
        assertTrue("a stored yes opens it", readiness.canRead())
        store.loaded.value = preferencesOf(answer to false); runCurrent()
        assertFalse("a stored no closes it", readiness.canRead())

        // A first run finished on 0.1.x stored no answer, only its funnel counters.
        val completed = booleanPreferencesKey(SettingsSerialization.KEY_ONBOARDING_COMPLETED)
        val accepted = intPreferencesKey(SettingsSerialization.KEY_LEGACY_DISCLOSURE_ACCEPTED)
        val declined = intPreferencesKey(SettingsSerialization.KEY_LEGACY_DISCLOSURE_DECLINED)
        store.loaded.value = preferencesOf(completed to true, accepted to 1); runCurrent()
        assertTrue("0.1.x's yes keeps reading without a new question", readiness.canRead())
        store.loaded.value = preferencesOf(completed to true, accepted to 1, declined to 1); runCurrent()
        assertFalse("0.1.x's \"No acepto\" before finishing never reads", readiness.canRead())
    }

    /** A settings file that fails to read while [failure] is set; each collection is one read, at its virtual time. */
    private class FailingStore(private val now: () -> Long) : DataStore<Preferences> {
        var failure: Throwable? = null
        val reads = mutableListOf<Long>()
        val prefs = MutableStateFlow(preferencesOf(booleanPreferencesKey("reader_disclosure_v3") to true))
        override val data = flow { reads += now(); failure?.let { throw it }; emitAll(prefs) }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(prefs.value).also { prefs.value = it }
    }

    /** Android's permission granted and the service bound: only the stored answer decides. */
    private fun bound(): Pair<Context, ReaderReadinessRepository> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ComponentName(context, KomparaAccessibilityService::class.java).flattenToString())
        val readiness = ReaderReadinessRepository(object : ReaderMemoryStore {
            override fun load() = ReaderMemory()
            override fun save(memory: ReaderMemory) {}
        }, Clock.systemDefaultZone())
        readiness.bound()
        return context to readiness
    }

    private fun monitor(context: Context, readiness: ReaderReadinessRepository, store: DataStore<Preferences>) =
        ReaderReadinessMonitor(context, readiness, object : ActiveSpecProvider {
            override val specs = emptyFlow<LoadedSpecs>()
        }, object : OfferPresentationDao {
            override fun observeSuppressedCount(from: Long, until: Long) = flowOf(0)
            override suspend fun record(presentation: OfferPresentationEntity) {}
            override suspend fun forSession(sessionId: String): OfferPresentationEntity? = null
            override suspend fun seenBetween(from: Long, until: Long) = emptyList<OfferPresentationEntity>()
        }, SettingsRepository(store))

    @Test fun `a failed first read is read again and the stored yes opens the reader, without a restart`() = runTest {
        val (context, readiness) = bound()
        val store = FailingStore { testScheduler.currentTime }.apply { failure = java.io.IOException("unreadable") }
        monitor(context, readiness, store).start(backgroundScope); runCurrent()
        assertNull("unknown while the file cannot be read", readiness.state.value.disclosureAccepted)
        assertFalse(readiness.canRead())
        advanceTimeBy(1_001)
        assertNull(readiness.state.value.disclosureAccepted)
        assertFalse(readiness.canRead())
        store.failure = null
        advanceTimeBy(2_000)
        assertEquals(listOf(0L, 1_000L, 3_000L), store.reads)
        assertEquals(true, readiness.state.value.disclosureAccepted)
        assertTrue("the stored yes opens it once the file reads", readiness.canRead())
        store.prefs.value = preferencesOf(booleanPreferencesKey("reader_disclosure_v3") to false); runCurrent()
        assertFalse("and it keeps following the stored answer", readiness.canRead())
    }

    @Test fun `a file that keeps failing keeps the reader closed and is not read in a spin`() = runTest {
        val (context, readiness) = bound()
        val store = FailingStore { testScheduler.currentTime }.apply { failure = java.io.IOException("unreadable") }
        monitor(context, readiness, store).start(backgroundScope)
        advanceTimeBy(61_001)
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 61_000L), store.reads)
        assertNull(readiness.state.value.disclosureAccepted)
        assertFalse(readiness.canRead())
    }

    @Test fun `stopping the monitor's scope ends the retries`() = runTest {
        val (context, readiness) = bound()
        val store = FailingStore { testScheduler.currentTime }.apply { failure = java.io.IOException("unreadable") }
        val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job]))
        monitor(context, readiness, store).start(scope)
        advanceTimeBy(3_500)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        advanceTimeBy(600_000)
        assertEquals(listOf(0L, 1_000L, 3_000L), store.reads)
        assertFalse(readiness.canRead())
    }

    /** Passes before and after the retry: with a file that reads, the same answers in the same order, one read, no wait. */
    @Test fun `with a file that reads, the answers arrive as before`() = runTest {
        val (context, readiness) = bound()
        val store = FailingStore { testScheduler.currentTime }
        val answers = mutableListOf<Boolean?>()
        backgroundScope.launch { readiness.state.map { it.disclosureAccepted }.distinctUntilChanged().collect { answers += it } }
        monitor(context, readiness, store).start(backgroundScope); runCurrent()
        for (answer in listOf(false, true, true, false)) {
            store.prefs.value = preferencesOf(booleanPreferencesKey("reader_disclosure_v3") to answer); runCurrent()
        }
        assertEquals(listOf(null, true, false, true, false), answers)
        assertEquals(listOf(0L), store.reads)
        assertEquals(0L, testScheduler.currentTime)
    }
}
