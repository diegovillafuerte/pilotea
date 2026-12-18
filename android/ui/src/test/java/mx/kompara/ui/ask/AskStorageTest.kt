package mx.kompara.ui.ask

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * S-025: a store that cannot be read or written fails closed (no consent, no icon) and never crashes. runTest fails a test
 * on any exception that escapes a coroutine, the view models' own included.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskStorageTest {
    /** A preferences store whose reads and writes fail while [readFails] / [writeFails] say so; a read fails the moment it is set. */
    private class Store(readFails: Boolean = false, private val writeFails: Boolean = false, initial: Preferences = emptyPreferences()) :
        DataStore<Preferences> {
        val state = MutableStateFlow(initial)
        val readFails = MutableStateFlow(readFails)
        override val data: Flow<Preferences> = combine(state, this.readFails) { prefs, fails -> if (fails) throw IOException("unreadable") else prefs }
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

    /** A read that failed once is not the last word: once storage is back, "Acepto" lands on the question screen. */
    @Test fun `after a failed read, a saved Acepto opens the questions`() = runTest {
        val store = Store(readFails = true)
        val vm = AskViewModel(SettingsRepository(store), { sheet }, client, speaker)
        backgroundScope.launch { vm.state.collect {} }
        advanceUntilIdle()
        assertEquals(false, vm.state.value.consent)
        store.readFails.value = false
        vm.accept()
        advanceUntilIdle()
        assertEquals(true, vm.state.value.consent); assertFalse(vm.state.value.consentFailed)
        vm.ask("¿Cómo me fue hoy?", spoken = false)
        advanceUntilIdle()
        assertEquals(listOf("¿Cómo me fue hoy?"), sent)
    }

    /**
     * TD-V4-91: coming to the foreground reads `GET /v1/config/app` again once its TTL has passed and never more often, so
     * a resume adds no request; a switch-off read then hides the icon.
     */
    @Test fun `coming to the foreground refreshes the config only past its TTL`() = runBlocking {
        var requests = 0
        val http = HttpClient(MockEngine {
            requests++
            respond("""{"paywallEnabled":true,"askEnabled":false}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
        var now = 0L
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
            override fun instant(): Instant = Instant.ofEpochMilli(now)
        }
        val store = Store(initial = preferencesOf(booleanPreferencesKey("ask_enabled") to true))
        val vm = AskEntryViewModel(PaywallConfigRepository(store, ApiClient(http, "http://test.local", { null }, { "device" }), clock))
        val enabled = launch(Dispatchers.Unconfined) { vm.enabled.collect {} }
        try {
            withTimeout(10_000) { vm.enabled.first { it } } // the cached "on"
            vm.foreground()
            withTimeout(10_000) { store.state.first { it[booleanPreferencesKey("ask_enabled")] == false } }
            withTimeout(10_000) { vm.enabled.first { !it } } // the server said off: the icon goes
            assertEquals(1, requests)
            now = PaywallConfigRepository.TTL_MS - 1
            repeat(3) { vm.foreground() }
            delay(200)
            assertEquals("within the TTL a resume makes no request", 1, requests)
            now = PaywallConfigRepository.TTL_MS
            vm.foreground()
            withTimeout(10_000) { while (requests < 2) delay(10) }
            delay(200)
            assertEquals(2, requests)
        } finally { enabled.cancel() }
    }

    @Test fun `coming to the foreground with a config store that cannot be read crashes nothing`() = runTest {
        val api = ApiClient(HttpClient(MockEngine { error("not called") }), "http://test.local", { null }, { "device" })
        val vm = AskEntryViewModel(PaywallConfigRepository(Store(readFails = true), api, Clock.systemUTC()))
        backgroundScope.launch { vm.enabled.collect {} }
        vm.foreground()
        advanceUntilIdle()
        assertFalse(vm.enabled.value)
    }

    /** The shell collects this for every driver, Ask on or off: it must never be what crashes the app. */
    @Test fun `a config store that stops being readable hides the icon and cannot crash the shell`() = runTest {
        val api = ApiClient(HttpClient(MockEngine { error("not called") }), "http://test.local", { null }, { "device" })
        val store = Store(initial = preferencesOf(booleanPreferencesKey("ask_enabled") to true))
        val vm = AskEntryViewModel(PaywallConfigRepository(store, api, Clock.systemUTC()))
        backgroundScope.launch { vm.enabled.collect {} }
        advanceUntilIdle()
        assertTrue("the server said it is on", vm.enabled.value)
        store.readFails.value = true
        advanceUntilIdle()
        assertFalse(vm.enabled.value)
    }
}
