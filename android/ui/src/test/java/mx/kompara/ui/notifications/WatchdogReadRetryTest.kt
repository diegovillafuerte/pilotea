package mx.kompara.ui.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.service.ServiceStatusProvider
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.data.settings.SettingsSerialization
import mx.kompara.ui.onboarding.ServiceWatchdog
import mx.kompara.ui.onboarding.WatchdogState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * The watchdog reads the settings at start-up, before any screen. A file that cannot be read is read again with a
 * back-off; until then it samples nothing (no notice posted or taken down), and once the file reads it resumes on its
 * own, without a restart.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchdogReadRetryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val now = Instant.parse("2026-10-20T02:31:00Z").toEpochMilli()

    /** Onboarded with a stored yes; reads and writes fail while [failure] is set; each read is logged at its virtual time. */
    private class FailingStore(private val clock: () -> Long) : DataStore<Preferences> {
        var failure: Throwable? = null
        /** The one read (0 for the first) that fails on its own. */
        var failingRead = -1
        val reads = mutableListOf<Long>()
        val prefs = MutableStateFlow(preferencesOf(booleanPreferencesKey(SettingsSerialization.KEY_ONBOARDING_COMPLETED) to true,
            booleanPreferencesKey("reader_disclosure_v3") to true))
        override val data = flow {
            reads += clock()
            failure?.let { throw it }
            if (reads.size - 1 == failingRead) throw IOException("unreadable once")
            emitAll(prefs)
        }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            failure?.let { throw it }
            return transform(prefs.value).also { prefs.value = it }
        }
    }

    /** A yes given live, and an outage not yet announced. */
    private fun outage() = ReaderReadinessRepository(object : ReaderMemoryStore {
        var value = ReaderMemory()
        override fun load() = value
        override fun save(memory: ReaderMemory) { value = memory }
    }, Clock.fixed(Instant.ofEpochMilli(now), ZoneId.of("America/Mexico_City"))).apply { disclosure(true); bound(); disconnected(false) }

    private fun watchdog(reader: ReaderReadinessRepository, settings: SettingsRepository,
        sampled: kotlinx.coroutines.flow.StateFlow<mx.kompara.data.service.ReaderReadiness> = reader.state) =
        ServiceWatchdog(context, object : ServiceStatusProvider {
            override val connected = MutableStateFlow(false)
            override val readiness = sampled
        }, settings, reader, NoticeChannels(context, settings), NoticePoster(context))

    @Before fun setup() { allowNotices(context) }

    @Test fun `a failed read is read again and the watchdog announces the outage, without a restart`() = runTest {
        val store = FailingStore { testScheduler.currentTime }.apply { failure = IOException("unreadable") }
        val reader = outage()
        val watchdog = watchdog(reader, SettingsRepository(store))
        watchdog.start(backgroundScope); runCurrent()
        advanceTimeBy(1_001)
        assertTrue("nothing announced while the file cannot be read", shadowOf(manager).allNotifications.isEmpty())
        assertEquals(WatchdogState.IDLE, watchdog.bannerState.value)
        assertFalse(reader.state.value.incident!!.notified)
        store.failure = null
        advanceTimeBy(2_000)
        assertEquals(now, shadowOf(manager).allNotifications.single().`when`)
        assertEquals(WatchdogState.DROPPED, watchdog.bannerState.value)
        assertTrue(reader.state.value.incident!!.notified)
    }

    @Test fun `the channel migration's settings writes are tried again once the file reads`() = runTest {
        // A 0.2.x driver who blocked the old reader channel: the migration turns the reader notices off.
        manager.createNotificationChannel(NotificationChannel("ocr_reader_state", "old", NotificationManager.IMPORTANCE_NONE))
        val store = FailingStore { testScheduler.currentTime }.apply { failure = IOException("unreadable") }
        val settings = SettingsRepository(store)
        val watchdog = watchdog(outage(), settings)
        watchdog.start(backgroundScope)
        advanceTimeBy(1_001)
        assertTrue(manager.getNotificationChannel("ocr_reader_state") != null)
        store.failure = null
        advanceTimeBy(2_000)
        assertFalse(settings.settings.first().readerAlertsEnabled)
        assertTrue(manager.getNotificationChannel("ocr_reader_state") == null)
        assertTrue("the driver's choice: no outage notice", shadowOf(manager).allNotifications.isEmpty())
        assertEquals(WatchdogState.DROPPED, watchdog.bannerState.value)
    }

    @Test fun `a file that keeps failing announces nothing and is not read in a spin`() = runTest {
        val store = FailingStore { testScheduler.currentTime }.apply { failure = IOException("unreadable") }
        val watchdog = watchdog(outage(), SettingsRepository(store))
        watchdog.start(backgroundScope)
        advanceTimeBy(61_001)
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 61_000L), store.reads)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertEquals(WatchdogState.IDLE, watchdog.bannerState.value)
    }

    @Test fun `stopping the watchdog's scope ends the retries`() = runTest {
        val store = FailingStore { testScheduler.currentTime }.apply { failure = IOException("unreadable") }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        watchdog(outage(), SettingsRepository(store)).start(scope)
        advanceTimeBy(3_500)
        scope.coroutineContext[Job]!!.cancel()
        advanceTimeBy(600_000)
        assertEquals(listOf(0L, 1_000L, 3_000L), store.reads)
    }

    /** The stored answer is read again right before posting; if that read fails, it is retried and then posts. */
    @Test fun `a failed read right before posting is read again and the notice goes out`() = runTest {
        val store = FailingStore { testScheduler.currentTime }.apply { failingRead = 1 }
        val reader = outage()
        watchdog(reader, SettingsRepository(store)).start(backgroundScope); runCurrent()
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        advanceTimeBy(1_001)
        assertEquals(listOf(0L, 0L, 1_000L), store.reads)
        assertEquals(now, shadowOf(manager).allNotifications.single().`when`)
        assertTrue(reader.state.value.incident!!.notified)
    }

    /**
     * ...and the live answers are checked again after that wait: a "No acepto" given meanwhile posts nothing. The sample
     * stays the one taken before the refusal, so only that check can stop the post (a later sample would take a posted
     * notice down again, after it had already sounded).
     */
    @Test fun `a refusal given while the read before posting waits posts nothing`() = runTest {
        val store = FailingStore { testScheduler.currentTime }.apply { failingRead = 1 }
        val reader = outage()
        watchdog(reader, SettingsRepository(store), sampled = MutableStateFlow(reader.state.value)).start(backgroundScope); runCurrent()
        reader.disclosure(false)
        advanceTimeBy(6_001)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    /** Passes before and after the retry: one read for the samples and one right before posting, at once, one notice. */
    @Test fun `with a file that reads, the watchdog reads and posts as before`() = runTest {
        val store = FailingStore { testScheduler.currentTime }
        val reader = outage()
        val watchdog = watchdog(reader, SettingsRepository(store))
        watchdog.start(backgroundScope); runCurrent()
        assertEquals(now, shadowOf(manager).allNotifications.single().`when`)
        assertEquals(listOf(0L, 0L), store.reads)
        advanceTimeBy(15_001)
        assertEquals(listOf(0L, 0L), store.reads)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals(WatchdogState.DROPPED, watchdog.bannerState.value)
    }
}
