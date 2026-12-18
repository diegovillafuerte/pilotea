package mx.kompara.ui.stats

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import mx.kompara.data.accounting.PeriodWindow
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.PeriodMoneyRepository
import mx.kompara.ui.notifications.NotificationAsk
import mx.kompara.ui.service.captureConsentNeeded
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/**
 * The Ganancias tab (plan 4.5): the status line, which body Hoy shows, and Semana. Today's day and its
 * sheets belong to [DayDetailViewModel], which every day (Hoy and a past day) shares.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class GananciasViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val snapshots: TodaySnapshots,
    private val reader: ReaderReadinessRepository,
    private val settings: SettingsRepository,
    repository: PeriodMoneyRepository,
    private val clock: AppClock,
    private val zone: ZoneId,
) : ViewModel() {
    /** 0 Hoy, 1 Semana. A dated week route opens on Semana. */
    val period = savedStateHandle.getStateFlow(PERIOD, if (savedStateHandle.get<String>(ARG_WEEK_START) != null) 1 else 0)
    val weekSheet = savedStateHandle.getStateFlow(WEEK_SHEET, false)
    private val initialWeek = SelectedPeriod.resolve(savedStateHandle[ARG_WEEK_START], Instant.ofEpochMilli(clock.nowMs()).atZone(zone).toLocalDate())
    /**
     * This visit's week: a dated route's (the Monday notice), then the arrows'; null follows the week in progress. Kept
     * for the visit only ([returned]): a stored past week used to open every later visit on a closed week.
     */
    private val chosenWeek = savedStateHandle.getStateFlow<String?>(WEEK_CHOICE, savedStateHandle[ARG_WEEK_START])
    /** When the week was chosen: the notice's when this screen opened, an arrow's when tapped. */
    init { if (!savedStateHandle.contains(CHOSEN_AT)) savedStateHandle[CHOSEN_AT] = clock.nowMs() }

    /** S7: onboarding's screen-sharing condition, so Ganancias never calls a phone with nothing to read with prepared. */
    val uiState: StateFlow<GananciasUiState> = combine(snapshots.state, reader.state, settings.settings.retryDisplayReads(), captureConsentNeeded) { result, readiness, prefs, capture ->
        result.fold({ GananciasStats.of(it, readiness, prefs, capture) }, { GananciasUiState(HoyMode.ERROR) })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GananciasUiState())

    private val weekData: Flow<WeekUiState> = combine(chosenWeek, snapshots.state) { selected, today -> selected to today }
        .flatMapLatest { (selected, today) ->
            val window = today.getOrNull()?.today?.money?.window
                ?: return@flatMapLatest flowOf(WeekUiState(initialWeek, loading = false, error = true))
            val start = SelectedPeriod.resolve(selected, window.start)
            repository.observeWeek(PeriodWindow(start, start.plusDays(6), window.asOf, window.zone))
                .map { WeekUiState(start, loading = false, week = WeekPresentation(it)) }
                .onStart { emit(WeekUiState(start)) }
                .catch { emit(WeekUiState(start, loading = false, error = true)) }
        }
    /** Clock ticks and Room invalidations keep the drawn week; changing the week clears it. */
    val week: StateFlow<WeekUiState> = weekData.scan(WeekUiState(initialWeek)) { previous, next ->
        if (next.loading && previous.weekStart == next.weekStart && previous.week != null) previous else next
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WeekUiState(initialWeek))

    /** The launch notices' permission: asked once per install, after a first run that left the reader on. */
    val askNotifications: StateFlow<Boolean> = combine(settings.settings.retryDisplayReads(), settings.notificationsAsked.retryDisplayReads(), reader.state) { prefs, asked, readiness ->
        NotificationAsk.eligible(prefs.onboardingCompleted, asked, readiness)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    /** The system dialog was answered (granted or declined): it is not asked again. A save that fails (a full phone) leaves it to ask again. */
    fun notificationsAnswered() {
        viewModelScope.launch {
            try { settings.setNotificationsAsked() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
    }

    fun selectPeriod(index: Int) { savedStateHandle[PERIOD] = index }
    /** One week back or forward; never past the current week, which is followed rather than dated. */
    fun step(offset: Long) {
        val state = week.value
        val next = state.weekStart.plusWeeks(offset)
        val current = state.week?.today?.monday()
        if (current?.let { next > it } != true) {
            savedStateHandle[WEEK_CHOICE] = next.takeIf { it != current }?.toString()
            savedStateHandle[CHOSEN_AT] = clock.nowMs()
        }
    }
    /** TD-V4-36: Ganancias (or the notice's week) left the screen: another tab, a day, another app. */
    fun left() { savedStateHandle[LEFT_AT] = clock.nowMs() }
    /**
     * TD-V4-36: back on screen, the chosen week (an arrow's or the Monday notice's) is kept only if it was chosen today and
     * the screen was away less than [KEEP_CHOICE_MS]; otherwise Semana is on the week in progress again. A warm return
     * used to keep it, so Semana could open on a past week days later.
     */
    fun returned() {
        val leftAt = savedStateHandle.remove<Long>(LEFT_AT) ?: return
        val now = clock.nowMs()
        fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val chosenAt = savedStateHandle.get<Long>(CHOSEN_AT) ?: now
        if (now - leftAt >= KEEP_CHOICE_MS || day(chosenAt) != day(now)) savedStateHandle[WEEK_CHOICE] = null
    }
    fun showWeekCalculation(show: Boolean) { savedStateHandle[WEEK_SHEET] = show }
    fun retry() = snapshots.retry()
    /** L3's "Encender el semáforo": clears a stored pause (the screen-capture fallback's own stop). */
    fun resume() = reader.resume()

    companion object {
        const val ARG_WEEK_START = "weekStart"
        private const val PERIOD = "gananciasPeriod"
        private const val WEEK_SHEET = "weekCalculation"
        private const val WEEK_CHOICE = "weekChoice"
        private const val CHOSEN_AT = "weekChosenAt"
        private const val LEFT_AT = "weekLeftAt"
        /** A switch to another app (or tab) and back within this keeps the chosen week. */
        const val KEEP_CHOICE_MS = 5 * 60_000L
    }
}

data class WeekUiState(
    val weekStart: LocalDate,
    val loading: Boolean = true,
    val week: WeekPresentation? = null,
    val error: Boolean = false,
)
