package mx.kompara.capture

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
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
}
