package mx.kompara.ui.onboarding

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import mx.kompara.data.service.*
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.data.settings.retryReadFailures
import mx.kompara.ui.R
import mx.kompara.ui.notifications.*
import javax.inject.Inject
import javax.inject.Singleton

/** One incident owner for accessibility and both capture lanes. Polling retries Android denial
 * without consuming the incident or inventing another outage timestamp. */
@Singleton
class ServiceWatchdog @Inject constructor(
    @ApplicationContext private val context: Context,
    private val serviceStatus: ServiceStatusProvider,
    private val settingsRepository: SettingsRepository,
    private val readiness: ReaderReadinessRepository,
    private val channels: NoticeChannels,
    private val poster: NoticePoster,
) {
    private val machine = WatchdogStateMachine()
    private var started = false
    private val mutable = MutableStateFlow(WatchdogState.IDLE)
    val bannerState: StateFlow<WatchdogState> = mutable.asStateFlow()

    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        flow {
            channels.migrate()
            while (true) { emit(Unit); delay(5_000) }
        }.combine(settingsRepository.settings) { _, prefs -> prefs }
            // A settings file that cannot be read (this read, or the channel migration's writes) is read again with a
            // back-off. Nothing is sampled meanwhile, so no outage is announced or taken down.
            .retryReadFailures()
            .combine(serviceStatus.readiness) { prefs, reader -> prefs to reader }
            .onEach { (prefs, reader) ->
                val shouldNotify = machine.onSample(prefs.onboardingCompleted, reader)
                mutable.value = machine.state
                // S1: after "No acepto" nothing is read, so a later permission loss or service drop is no outage.
                if (!prefs.onboardingCompleted || !prefs.readerAlertsEnabled || reader.paused || reader.incident == null ||
                    reader.disclosureAccepted == false || !prefs.readerDisclosureAccepted) {
                    poster.cancelReader()
                    // ...and an outage recorded while refused is settled now, never announced at a later "Acepto".
                    if (reader.disclosureAccepted == false) reader.incident?.takeIf { !it.notified }?.let(readiness::markNotified)
                } else if (reader.disclosureAccepted == true && (shouldNotify || poster.hasLegacyReader())) reader.alertIncident?.let { incident ->
                    // Codex 3, finding 5: only a yes, stored and live, announces an outage; while the stored answer is still
                    // being published (a cold start) nothing is posted or taken down. Permission, binding and the answers may
                    // have changed while preferences were loading: all are read again right before posting.
                    // A read that waits on a file that cannot be read is followed by the live checks again.
                    fun stale() = readiness.state.value.alertIncident != incident || readiness.state.value.disclosureAccepted != true
                    if (stale() || !settingsRepository.settings.retryReadFailures().first().readerDisclosureAccepted || stale()) return@let
                    val body = if (incident.cause == ReaderIncidentCause.PERMISSION_LOST) R.string.notice_permission_lost
                        else R.string.notice_capture_stopped
                    if (poster.post(NoticeTarget(NoticeKind.READER), context.getString(R.string.notice_reader_title),
                            context.getString(body), incident.firstSeenAt)) readiness.markNotified(incident)
                }
            }.launchIn(scope)
    }
    companion object { const val CHANNEL_ID = NoticeChannels.READER }
}
