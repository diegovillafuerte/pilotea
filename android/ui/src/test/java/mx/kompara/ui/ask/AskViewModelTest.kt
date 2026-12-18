package mx.kompara.ui.ask

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.sync.ask.AskClient
import mx.kompara.sync.ask.AskFact
import mx.kompara.sync.ask.AskKind
import mx.kompara.sync.ask.AskOutcome
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * S-025: (c) no history, no request; (d) no question before consent, and a withdrawal asks again; (f) a spoken question is
 * answered aloud, a typed one is not; (g) each outcome is its state; (h) nothing but the consent is stored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskViewModelTest {
    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    private class Speaker : AskSpeaker {
        val spoken = mutableListOf<String>(); var stops = 0; var shutdowns = 0
        override fun speak(text: String) { spoken += text }
        override fun stop() { stops++ }
        override fun shutdown() { shutdowns++ }
    }

    private val store = Memory()
    private val settings = SettingsRepository(store)
    private val facts = listOf(AskFact("hoy.ganancia", "Hoy llevas", "$762"), AskFact("hoy.viajes", "Hoy: viajes que tomaste", "6 viajes"))
    private var sheet = AskFactSheet(facts, listOf("Ayer: No registramos ofertas este día"), hasHistory = true)
    private var sheets = 0
    private val sent = mutableListOf<Triple<String, List<AskFact>, List<String>>>()
    private var outcome: suspend () -> AskOutcome = { AskOutcome.Answered(AskKind.ANSWER, "Hoy llevas $762 en 6 viajes.") }
    private val speaker = Speaker()
    private val jobs = mutableListOf<Job>()

    @Before fun main() { Dispatchers.setMain(Dispatchers.Unconfined) }
    @After fun reset() { jobs.forEach { it.cancel() }; Dispatchers.resetMain() }

    private fun model() = AskViewModel(settings, { sheets++; sheet }, AskClient { question, facts, missing ->
        sent += Triple(question, facts, missing); outcome()
    }, speaker).also { vm -> jobs += CoroutineScope(Dispatchers.Unconfined).launch { vm.state.collect {} } }

    private fun accept() = runBlocking { settings.setAskConsent(true) }

    @Test fun `no question leaves the phone before consent, and withdrawing it asks again`() {
        val vm = model()
        assertEquals(false, vm.state.value.consent)
        vm.ask("¿Cómo me fue hoy?", spoken = false)
        assertEquals(0, sheets); assertEquals(emptyList<Any>(), sent); assertEquals(emptyList<AskExchange>(), vm.state.value.exchanges)

        vm.accept()
        assertEquals(true, vm.state.value.consent)
        vm.ask("  ¿Cómo me fue hoy?  ", spoken = false)
        assertEquals(Triple("¿Cómo me fue hoy?", facts, listOf("Ayer: No registramos ofertas este día")), sent.single())
        assertEquals(AskReply(AskReplyKind.ANSWER, "Hoy llevas $762 en 6 viajes."), vm.state.value.exchanges.single().reply)

        // Tus datos' "Retirar": the screen shows the consent again, and nothing more is sent.
        runBlocking { settings.setAskConsent(false) }
        assertEquals(false, vm.state.value.consent)
        vm.ask("¿Y ayer?", spoken = false)
        assertEquals(1, sent.size)
    }

    @Test fun `with no trip ever read the phone answers itself and asks nothing`() {
        accept(); sheet = AskFactSheet.NO_HISTORY
        val vm = model()
        vm.ask("¿Cómo me fue hoy?", spoken = true)
        assertEquals(emptyList<Any>(), sent)
        assertEquals(AskReply(AskReplyKind.NO_HISTORY, AskLines.NO_HISTORY), vm.state.value.exchanges.single().reply)
        assertEquals(listOf(AskLines.NO_HISTORY), speaker.spoken)
    }

    @Test fun `a spoken question is answered aloud and a typed one is not`() {
        accept()
        val vm = model()
        vm.ask("¿Cómo me fue hoy?", spoken = false)
        assertEquals(emptyList<String>(), speaker.spoken)
        vm.ask("¿Cómo me fue hoy?", spoken = true)
        assertEquals(listOf("Hoy llevas $762 en 6 viajes."), speaker.spoken)
        // Asking again stops any speech first.
        assertEquals(2, speaker.stops)
        assertEquals(listOf(false, true), vm.state.value.exchanges.map { it.spoken })
    }

    @Test fun `speech stops when the driver leaves the screen and an answer that arrives then is not spoken`() {
        accept()
        val reply = CompletableDeferred<AskOutcome>()
        outcome = { reply.await() }
        val vm = model()
        vm.ask("¿Cómo me fue hoy?", spoken = true)
        assertTrue(vm.state.value.waiting)
        // A second question while one is under way is not taken.
        vm.ask("¿Y ayer?", spoken = true)
        assertEquals(1, sent.size)
        vm.shown(false)
        reply.complete(AskOutcome.Answered(AskKind.ANSWER, "Hoy llevas $762."))
        assertEquals("Hoy llevas $762.", vm.state.value.exchanges.single().reply!!.text)
        assertEquals(emptyList<String>(), speaker.spoken)
        assertTrue(speaker.stops >= 2)
        vm.shown(true)
        vm.ask("¿Y ayer?", spoken = true)
        assertEquals(1, speaker.spoken.size)
    }

    @Test fun `each outcome is its own state`() {
        accept()
        val cases = listOf(
            AskOutcome.Answered(AskKind.ANSWER, "Hoy llevas $762.") to AskReply(AskReplyKind.ANSWER, "Hoy llevas $762."),
            AskOutcome.Answered(AskKind.MISSING_DATA, "Aún no tengo viajes de ayer.") to AskReply(AskReplyKind.MISSING_DATA, "Aún no tengo viajes de ayer."),
            AskOutcome.Answered(AskKind.OUT_OF_SCOPE, mx.kompara.sync.ask.AskAnswerCheck.OUT_OF_SCOPE_ANSWER) to
                AskReply(AskReplyKind.OUT_OF_SCOPE, "Puedo contestarte sobre tus viajes, tus ganancias, tus horas y tus costos, como los registra Kompara."),
            AskOutcome.NoConnection to AskReply(AskReplyKind.NO_CONNECTION, AskLines.NO_CONNECTION),
            AskOutcome.DailyLimit to AskReply(AskReplyKind.DAILY_LIMIT, "Llegaste al límite de hoy. Mañana puedes preguntar otra vez."),
            AskOutcome.Unavailable to AskReply(AskReplyKind.UNAVAILABLE, AskLines.UNAVAILABLE),
            AskOutcome.Rejected to AskReply(AskReplyKind.FAILED, AskLines.FAILED),
        )
        val vm = model()
        for ((given, expected) in cases) {
            outcome = { given }
            vm.ask("¿Cómo me fue hoy?", spoken = false)
            assertEquals(given.toString(), expected, vm.state.value.exchanges.last().reply)
        }
        // Facts that cannot be read are not guessed at.
        val broken = AskViewModel(settings, { error("database") }, AskClient { _, _, _ -> error("not called") }, speaker)
        jobs += CoroutineScope(Dispatchers.Unconfined).launch { broken.state.collect {} }
        broken.ask("¿Cómo me fue hoy?", spoken = false)
        assertEquals(AskReply(AskReplyKind.FAILED, AskLines.FAILED), broken.state.value.exchanges.single().reply)
    }

    /**
     * TD-V4-91: a 404 means Ask was switched off on the server. The open screen says it cannot answer, once, and takes no
     * more questions. No connection and a 503 leave it open.
     */
    @Test fun `switched off on the server, the screen says so once and takes no more questions`() {
        accept()
        val vm = model()
        for (passing in listOf(AskOutcome.NoConnection, AskOutcome.Unavailable)) {
            outcome = { passing }
            vm.ask("¿Cómo me fue hoy?", spoken = false)
            assertFalse(passing.toString(), vm.state.value.closed)
        }
        outcome = { AskOutcome.SwitchedOff }
        vm.ask("¿Cómo me fue hoy?", spoken = true)
        assertEquals(AskReply(AskReplyKind.UNAVAILABLE, AskLines.UNAVAILABLE), vm.state.value.exchanges.last().reply)
        assertTrue(vm.state.value.closed)
        assertEquals(listOf(AskLines.UNAVAILABLE), speaker.spoken)
        vm.ask("¿Y ayer?", spoken = false)
        assertEquals(3, sent.size); assertEquals(3, vm.state.value.exchanges.size)
    }

    /** (h): only "Acepto" is written; this visit's questions and replies live in the view model only. */
    @Test fun `nothing about a question is stored, saved or logged`() {
        // Through a store, as navigation holds it, so leaving the screen clears it.
        val owner = androidx.lifecycle.ViewModelStore()
        val vm = androidx.lifecycle.ViewModelProvider(owner, object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = model() as T
        })[AskViewModel::class.java]
        vm.accept()
        vm.ask("¿Cómo me fue hoy?", spoken = true)
        vm.ask("¿Y la semana?", spoken = false)
        assertEquals(setOf("ask_consent_v1"), store.data.value.asMap().keys.map { it.name }.toSet())
        assertTrue(AskViewModel::class.java.constructors.all { c -> c.parameterTypes.none { it == SavedStateHandle::class.java } })
        owner.clear()
        assertEquals(1, speaker.shutdowns)
        // No log, print or saved state anywhere a question, a fact or an answer passes.
        val sources = listOf(File("src/main/java/mx/kompara/ui/ask"), File("../sync/src/main/java/mx/kompara/sync/ask"))
            .flatMap { it.walkTopDown().filter { f -> f.extension == "kt" }.toList() }
        assertTrue(sources.size >= 6)
        val banned = Regex("""\bLog\.|println|Timber|rememberSaveable|SavedStateHandle|SharedPreferences|openFileOutput|\.edit \{""")
        sources.forEach { assertFalse("${it.name} stores or logs", banned.containsMatchIn(it.readText())) }
        val ask = File("../sync/src/main/java/mx/kompara/sync/api/ApiClient.kt").readText().substringAfter("suspend fun ask(").substringBefore("private fun")
        assertFalse(banned.containsMatchIn(ask))
    }

}
