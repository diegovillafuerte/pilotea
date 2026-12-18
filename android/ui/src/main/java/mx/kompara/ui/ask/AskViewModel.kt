package mx.kompara.ui.ask

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import mx.kompara.data.accounting.PeriodWindow
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.PeriodMoneyRepository
import mx.kompara.metrics.imss.ImssMonthRepository
import mx.kompara.sync.ask.AskClient
import mx.kompara.sync.ask.AskFact
import mx.kompara.sync.ask.AskKind
import mx.kompara.sync.ask.AskOutcome
import mx.kompara.ui.stats.AppClock
import mx.kompara.ui.stats.imssInstant
import mx.kompara.ui.stats.monday
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import javax.inject.Inject

/** What the driver sees under a question. */
enum class AskReplyKind { ANSWER, MISSING_DATA, OUT_OF_SCOPE, NO_HISTORY, NO_CONNECTION, DAILY_LIMIT, UNAVAILABLE, FAILED }

data class AskReply(val kind: AskReplyKind, val text: String)

/** One question of this visit and its reply; [reply] is null while waiting. Held in memory only, never stored. */
data class AskExchange(val question: String, val spoken: Boolean, val reply: AskReply? = null)

/**
 * [consent] is null until the setting is read, and false when it cannot be read. [consentFailed]: "Acepto" could not be
 * saved, so the consent screen stays, with a line to try again. [closed]: the server has Ask switched off (TD-V4-91), so
 * the screen keeps what was said and takes no more questions.
 */
data class AskUiState(val consent: Boolean? = null, val exchanges: List<AskExchange> = emptyList(), val consentFailed: Boolean = false,
    val closed: Boolean = false) {
    val waiting: Boolean get() = exchanges.lastOrNull()?.reply == null && exchanges.isNotEmpty()
}

/** Every line Pregúntale a Kompara writes itself. */
object AskLines {
    const val TITLE = "Pregúntale a Kompara"
    val EXAMPLES = listOf("¿Cómo me fue hoy?", "¿A qué hora es mejor salir mañana?", "¿Me deja más Uber o DiDi?")
    const val WAITING = "Revisando tus números…"
    /** No trip was ever taken: said on the phone, without asking the server, and nothing is invented. */
    const val NO_HISTORY = "Todavía no tengo viajes tuyos. Cuando el semáforo lea las ofertas de tus primeros viajes, te podré contestar."
    /** "Acepto" could not be saved. */
    const val CONSENT_FAILED = "No pudimos guardar tu respuesta. Inténtalo otra vez."
    const val NO_CONNECTION = "No hay conexión. Revisa tu internet y vuelve a preguntar."
    const val DAILY_LIMIT = "Llegaste al límite de hoy. Mañana puedes preguntar otra vez."
    const val UNAVAILABLE = "Por ahora no puedo contestar. Intenta más tarde."
    /** A reply that failed the phone's check, or one that could not be read: nothing of it is shown. */
    const val FAILED = "No pude contestar eso. Prueba a preguntarlo de otra forma."
}

/** The facts of one question, read when it is asked. */
fun interface AskFactSource {
    suspend fun sheet(): AskFactSheet
}

/**
 * The repositories the screens read, each at the instant its screen reads it: Ganancias (today and yesterday, this week and
 * last) and Comparar (the 28 days before today) at the clock's instant, as `AppClock.moments` gives it; IMSS at
 * [imssInstant], the start of the minute, as `ImssViewModel` does. Comparar's figures depend on the day only.
 */
class RepositoryAskFacts @Inject constructor(
    private val money: PeriodMoneyRepository,
    private val imss: ImssMonthRepository,
    private val settings: SettingsRepository,
    private val clock: AppClock,
    private val zone: ZoneId,
) : AskFactSource {
    override suspend fun sheet(): AskFactSheet {
        val now = Instant.ofEpochMilli(clock.nowMs())
        if (!money.hasTakenTrip(now)) return AskFactSheet.NO_HISTORY
        val monday = now.atZone(zone).toLocalDate().monday()
        val imssAt = imssInstant(now)
        return AskFacts.of(AskSources(true, money.observeToday(now, zone).first(),
            money.weekSnapshot(PeriodWindow(monday, monday.plusDays(6), now, zone)),
            money.weekSnapshot(PeriodWindow(monday.minusWeeks(1), monday.minusDays(1), now, zone)),
            money.observeSlices(now, zone).first(),
            imss.snapshot(YearMonth.from(imssAt.atZone(zone)), imssAt, zone),
            settings.settings.first()))
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AskUiModule {
    @Binds abstract fun bindFacts(source: RepositoryAskFacts): AskFactSource
    @Binds abstract fun bindSpeaker(speaker: TtsSpeaker): AskSpeaker
}

/**
 * Pregúntale a Kompara (S-025). No question leaves the phone before the driver's "Acepto", read from storage when asked;
 * a store that cannot be read counts as no consent, and an "Acepto" that cannot be saved leaves the consent screen up.
 * With no trip ever taken the phone answers itself. A spoken question's reply is read aloud while the screen is shown; a
 * typed one is not. This visit's questions and replies live here only: nothing is stored, logged or counted.
 */
@HiltViewModel
class AskViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val facts: AskFactSource,
    private val client: AskClient,
    private val speaker: AskSpeaker,
) : ViewModel() {
    private val exchanges = MutableStateFlow<List<AskExchange>>(emptyList())
    private val consentFailed = MutableStateFlow(false)
    private val closed = MutableStateFlow(false)
    /** Bumped by a saved "Acepto": a read that failed ended its collection, and the next one starts here. */
    private val reads = MutableStateFlow(0)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val consent = reads.flatMapLatest {
        settings.settings.map { it.askConsentAccepted }.catch { e ->
            if (e is CancellationException) throw e
            emit(false)
        }
    }.distinctUntilChanged()
    val state: StateFlow<AskUiState> = combine(consent, exchanges, consentFailed, closed, ::AskUiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AskUiState())
    private var busy = false
    private var shown = true

    fun accept() {
        consentFailed.value = false
        viewModelScope.launch {
            try { settings.setAskConsent(true); reads.value++ }
            catch (e: CancellationException) { throw e } catch (_: Exception) { consentFailed.value = true }
        }
    }

    /** Read from storage at the moment of asking; unreadable is no. */
    private suspend fun consented(): Boolean = try { settings.settings.first().askConsentAccepted }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    fun ask(text: String, spoken: Boolean) {
        val question = text.trim().take(AskFact.MAX_QUESTION)
        if (question.isEmpty() || busy || closed.value) return
        busy = true
        speaker.stop()
        viewModelScope.launch {
            try {
                if (!consented()) return@launch
                val index = exchanges.value.size
                exchanges.update { it + AskExchange(question, spoken) }
                val reply = reply(question)
                exchanges.update { list -> list.mapIndexed { i, exchange -> if (i == index) exchange.copy(reply = reply) else exchange } }
                if (spoken && shown) speaker.speak(reply.text)
            } finally {
                busy = false
            }
        }
    }

    private suspend fun reply(question: String): AskReply {
        val sheet = try { facts.sheet() } catch (e: CancellationException) { throw e } catch (_: Exception) {
            return AskReply(AskReplyKind.FAILED, AskLines.FAILED)
        }
        if (!sheet.hasHistory) return AskReply(AskReplyKind.NO_HISTORY, AskLines.NO_HISTORY)
        return when (val outcome = client.ask(question, sheet.facts, sheet.missing)) {
            is AskOutcome.Answered -> AskReply(when (outcome.kind) {
                AskKind.ANSWER -> AskReplyKind.ANSWER
                AskKind.MISSING_DATA -> AskReplyKind.MISSING_DATA
                AskKind.OUT_OF_SCOPE -> AskReplyKind.OUT_OF_SCOPE
            }, outcome.text)
            AskOutcome.Rejected -> AskReply(AskReplyKind.FAILED, AskLines.FAILED)
            AskOutcome.DailyLimit -> AskReply(AskReplyKind.DAILY_LIMIT, AskLines.DAILY_LIMIT)
            AskOutcome.Unavailable -> AskReply(AskReplyKind.UNAVAILABLE, AskLines.UNAVAILABLE)
            // TD-V4-91: switched off on the server: said once, then no more questions on this screen.
            AskOutcome.SwitchedOff -> AskReply(AskReplyKind.UNAVAILABLE, AskLines.UNAVAILABLE).also { closed.value = true }
            AskOutcome.NoConnection -> AskReply(AskReplyKind.NO_CONNECTION, AskLines.NO_CONNECTION)
        }
    }

    /** The screen is on (or off) the display: speech stops when the driver leaves it. */
    fun shown(visible: Boolean) { shown = visible; if (!visible) speaker.stop() }

    fun stopSpeaking() = speaker.stop()

    override fun onCleared() { speaker.shutdown() }
}

/**
 * The shell's entry icon: shown only while `GET /v1/config/app` said `askEnabled` (off until it has been read). The shell
 * collects this for every driver, Ask on or off, so a config store that cannot be read hides the icon and crashes nothing.
 */
@HiltViewModel
class AskEntryViewModel @Inject constructor(private val config: mx.kompara.sync.config.PaywallConfigRepository) : ViewModel() {
    val enabled: StateFlow<Boolean> = config.askEnabled.catch { e ->
        if (e is CancellationException) throw e
        emit(false)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * TD-V4-91: the app came to the foreground: read the config again under its own TTL, so switching Ask off reaches a
     * phone whose process stayed alive, and a resume within the TTL makes no request. A failure keeps the last answer.
     */
    fun foreground() {
        viewModelScope.launch {
            try { config.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
}
