package mx.kompara.ui.ask

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.ask.AskClient
import mx.kompara.sync.ask.AskFact
import mx.kompara.sync.ask.AskKind
import mx.kompara.sync.ask.AskOutcome
import mx.kompara.sync.config.PaywallConfigRepository
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.Clock

/**
 * S-025: a store that cannot be read or written fails closed (no consent, no icon) and never crashes. runTest fails a test
 * on any exception that escapes a coroutine, the view models' own included.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskStorageTest {
    private class Store(private val readFails: Boolean = false, private val writeFails: Boolean = false) : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = if (readFails) flow { throw IOException("unreadable") } else state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            if (writeFails) throw IOException("disk full") else transform(state.value).also { state.value = it }
    }
    private val sent = mutableListOf<String>()
    private val client = AskClient { question, _, _ -> sent += question; AskOutcome.Answered(AskKind.ANSWER, "Hoy llevas $762.") }
    private val sheet = AskFactSheet(listOf(AskFact("hoy.ganancia", "Hoy llevas", "$762")), emptyList(), hasHistory = true)
    private val speaker = object : AskSpeaker { override fun speak(text: String) {}; override fun stop() {}; override fun shutdown() {} }

    @Before fun main() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun reset() { Dispatchers.resetMain() }

    @Test fun `settings that cannot be read mean no consent and no request`() = runTest {
        val vm = AskViewModel(SettingsRepository(Store(readFails = true)), { sheet }, client, speaker)
        backgroundScope.launch { vm.state.collect {} }
        advanceUntilIdle()
        assertEquals(false, vm.state.value.consent)
        vm.ask("¿Cómo me fue hoy?", spoken = false)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun `an Acepto that cannot be saved stays on the consent and says so`() = runTest {
        val vm = AskViewModel(SettingsRepository(Store(writeFails = true)), { sheet }, client, speaker)
        backgroundScope.launch { vm.state.collect {} }
        vm.accept()
        advanceUntilIdle()
        assertEquals(false, vm.state.value.consent)
        assertTrue(vm.state.value.consentFailed)
        vm.ask("¿Cómo me fue hoy?", spoken = false)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), sent)
    }

    /** The shell collects this for every driver, Ask on or off: it must never be what crashes the app. */
    @Test fun `a config store that cannot be read hides the icon and cannot crash the shell`() = runTest {
        val api = ApiClient(HttpClient(MockEngine { error("not called") }), "http://test.local", { null }, { "device" })
        val vm = AskEntryViewModel(PaywallConfigRepository(Store(readFails = true), api, Clock.systemUTC()))
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { vm.enabled.collect { seen += it } }
        advanceUntilIdle()
        assertEquals(listOf(false), seen)
    }
}
