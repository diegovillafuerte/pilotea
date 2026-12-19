package mx.kompara.ui.onboarding

import android.content.Context
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import mx.kompara.data.service.*
import mx.kompara.data.settings.SettingsRepository
import javax.inject.Inject

enum class OnboardingPage {
    PITCH, DISCLOSURE, ACCESSIBILITY, BATTERY, CAPTURE, DONE,
    /** 0.2.20's sign-in page, retired: kept only so a saved state naming it still deserializes. It restores as [PITCH]. */
    SIGNIN,
}
enum class OnboardingEntry { FIRST_RUN, RECOVERY, BATTERY }

data class PermissionReturnState(val ready: Boolean = false, val missing: Boolean = false) {
    fun returned(granted: Boolean) = PermissionReturnState(ready = granted, missing = !granted)
}

/** The VM owns the OS round trip, including a saved pending hand-off across process recreation. */
@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val funnel: OnboardingFunnel,
    private val reader: ReaderReadinessRepository,
    private val saved: SavedStateHandle,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    init {
        // A saved page this build does not show (0.2.20's SIGNIN, or a value of another type) restores as the first page.
        if (saved.contains("page") && saved.get<Any?>("page").let { it !is OnboardingPage || it == OnboardingPage.SIGNIN })
            saved["page"] = OnboardingPage.PITCH
    }
    val page = saved.getStateFlow("page", OnboardingPage.PITCH)
    // PermissionReturnState is reconstructed from primitive saved values below, never parcelled.
    private val _return = MutableStateFlow(PermissionReturnState(missing = saved["missing"] ?: false))
    val permissionReturn = _return.asStateFlow()
    val readiness = reader.state
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private var confirmation: Job? = null
    private var resumed = false
    private var completing = false
    /** [finish]'s completion write, while it runs. */
    private var completion: Job? = null
    private val _loaded = MutableStateFlow(false)
    val loaded = _loaded.asStateFlow()
    private var initialized = false
    private val _savingConsent = MutableStateFlow<Boolean?>(null)
    /** The answer to the disclosure being saved (true for "Acepto"), or null: while set, both actions wait for it. */
    val savingConsent = _savingConsent.asStateFlow()
    private val entry get() = saved.get<OnboardingEntry>("entry") ?: OnboardingEntry.FIRST_RUN

    init {
        viewModelScope.launch {
            combine(ScreenReaderState.running, ScreenReaderState.silentLaneActive) { running, silent -> running || silent }
                .collect { active ->
                    if (active && resumed && page.value == OnboardingPage.CAPTURE && ReaderDeviceEnvironment.permissionGranted(context)) afterPermission()
                }
        }
    }
    fun start(entry: OnboardingEntry) {
        if (initialized) return
        initialized = true
        if (saved.contains("entry")) { _loaded.value = true; refresh(); return }
        saved["entry"] = entry
        viewModelScope.launch {
            // TD-V4-110: an answer that cannot be read is asked again, never skipped, and is neither given nor refused.
            val consent = try { settings.settings.first().readerDisclosureAccepted } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            go(when (entry) {
                OnboardingEntry.FIRST_RUN -> OnboardingPage.PITCH
                // A "No acepto" in this process wins over the stored yes, also when its save failed: the disclosure is asked
                // again, or the reader would stay closed with no way back to it (Codex).
                OnboardingEntry.RECOVERY -> if (consent == true && reader.state.value.disclosureAccepted != false)
                    OnboardingPage.ACCESSIBILITY else OnboardingPage.DISCLOSURE
                OnboardingEntry.BATTERY -> OnboardingPage.BATTERY
            })
            _loaded.value = true
            refresh()
        }
    }
    private fun go(next: OnboardingPage) {
        saved["page"] = next
        _error.value = null
        val step = when (next) {
            OnboardingPage.PITCH -> OnboardingStep.PITCH
            OnboardingPage.DISCLOSURE -> OnboardingStep.DISCLOSURE
            OnboardingPage.ACCESSIBILITY -> OnboardingStep.ACCESSIBILITY
            OnboardingPage.BATTERY -> OnboardingStep.OEM
            else -> null
        }
        if (step != null) viewModelScope.launch { funnel.record(step) }
    }
    fun begin() = go(OnboardingPage.DISCLOSURE)
    fun consent(accepted: Boolean) {
        if (_savingConsent.value != null) return
        _savingConsent.value = accepted
        // S1: Android keeps its permission after "No acepto"; the reader closes now, before the answer is stored, and
        // drops the frames on their way. A yes opens it once stored, here too: after a failed save of a no, the stored
        // yes does not change, so ReaderReadinessMonitor sees nothing new.
        if (!accepted) reader.disclosure(false)
        viewModelScope.launch {
            try {
                settings.setReaderDisclosureAccepted(accepted)
                if (accepted) reader.disclosure(true)
                funnel.record(if (accepted) OnboardingStep.DISCLOSURE_ACCEPTED else OnboardingStep.DISCLOSURE_DECLINED)
                // TD-V4-102: after a saved "No acepto" both actions wait for the completion write too; its failure shows
                // finish's own error.
                if (accepted) { go(OnboardingPage.ACCESSIBILITY); refresh() } else { finish(); completion?.join() }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _error.value = "No pudimos guardar tu respuesta. Inténtalo otra vez."
            } finally { _savingConsent.value = null }
        }
    }
    fun openSettings() {
        val battery = page.value == OnboardingPage.BATTERY
        saved["pending"] = if (battery) "battery" else "permission"
        val opened = if (battery) BatterySettings.open(context) else AccessibilitySettings.open(context)
        if (!opened) { saved["pending"] = null; _error.value = "No pudimos abrir los ajustes. Inténtalo otra vez." }
    }
    fun beforeCapture() { saved["pending"] = "capture" }
    fun captureLaunchFailed() { saved["pending"] = null; _error.value = "No pudimos abrir el permiso. Inténtalo otra vez." }
    fun onPause() { resumed = false; confirmation?.cancel(); confirmation = null }
    fun onResume() { resumed = true; refresh() }
    private fun refresh() {
        val granted = ReaderDeviceEnvironment.permissionGranted(context)
        val battery = ReaderDeviceEnvironment.batteryRestricted(context)
        reader.observeEnvironment(granted, battery)
        reader.refresh()
        if (!resumed) return
        val pending = saved.get<String>("pending")
        saved["pending"] = null
        // A return that changed nothing stays: finishing would leave the reader to the maker's app freezer. "Ahora no" and back still exit.
        if (page.value == OnboardingPage.BATTERY && pending == "battery") {
            if (battery) _error.value = "Aún falta elegir «Sin restricciones». Puedes intentarlo otra vez." else finish()
            return
        }
        if (page.value == OnboardingPage.CAPTURE) {
            if (!granted) { go(OnboardingPage.ACCESSIBILITY); _return.value = PermissionReturnState(missing = true) }
            else if (ScreenReaderState.running.value || ScreenReaderState.silentLaneActive.value) afterPermission()
            else if (pending == "capture") _error.value = "Aún falta el permiso de pantalla. Puedes intentarlo otra vez."
            return
        }
        if (page.value != OnboardingPage.ACCESSIBILITY) return
        if (pending == "permission" || granted) {
            _return.value = _return.value.returned(granted)
            saved["missing"] = !granted
        }
        if (!granted) { confirmation?.cancel(); confirmation = null; _return.value = _return.value.copy(ready = false); return }
        if (confirmation?.isActive == true) return
        confirmation = viewModelScope.launch {
            delay(PERMISSION_CONFIRMATION_MS)
            // Android may have revoked it again while the confirmation was visible.
            if (resumed && ReaderDeviceEnvironment.permissionGranted(context)) {
                funnel.record(OnboardingStep.ACCESSIBILITY_GRANTED)
                if (needsCaptureConsent(Build.VERSION.SDK_INT, ScreenReaderState.silentLaneFailed.value,
                        ScreenReaderState.silentLaneActive.value, ScreenReaderState.running.value)) go(OnboardingPage.CAPTURE)
                else afterPermission()
            } else { _return.value = PermissionReturnState(missing = true); saved["missing"] = true }
        }
    }
    private fun afterPermission() {
        if (ReaderDeviceEnvironment.batteryRestricted(context)) go(OnboardingPage.BATTERY) else finish()
    }
    fun back() {
        when {
            entry != OnboardingEntry.FIRST_RUN -> finish()
            page.value == OnboardingPage.DISCLOSURE -> go(OnboardingPage.PITCH)
            page.value == OnboardingPage.ACCESSIBILITY -> { confirmation?.cancel(); go(OnboardingPage.DISCLOSURE) }
            else -> finish()
        }
    }
    fun finish() {
        if (completing) return
        completing = true
        confirmation?.cancel()
        completion = viewModelScope.launch {
            try {
                if (entry == OnboardingEntry.FIRST_RUN) { settings.setOnboardingCompleted(true); funnel.record(OnboardingStep.DONE) }
                go(OnboardingPage.DONE)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _error.value = "No pudimos guardar. Inténtalo otra vez."
            } finally { completing = false }
        }
    }
    companion object {
        const val PERMISSION_CONFIRMATION_MS = 800L
        fun needsCaptureConsent(sdk: Int, failed: Boolean, silentActive: Boolean, projectionActive: Boolean) =
            (sdk < 30 || failed) && !silentActive && !projectionActive
    }
}

/** Local use never waits for the network or a session refresh. */
@HiltViewModel
class RootViewModel @Inject constructor(settingsRepository: SettingsRepository) : ViewModel() {
    private val reads = MutableStateFlow(0)
    private val _retrying = MutableStateFlow(false)
    /** A read asked for by [retry] is in progress: the button waits for it, so a second tap never cancels it. */
    val retrying = _retrying.asStateFlow()
    /** Reads the settings again after [RootRoute.UNREADABLE]. */
    fun retry() {
        if (_retrying.value) return
        _retrying.value = true
        reads.value++
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val route = reads.flatMapLatest { routes(settingsRepository.settings).onEach { _retrying.value = false } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RootRoute.LOADING)

    companion object {
        /**
         * One read's routes. A failed read (an unreadable or corrupt file) ends here, before stateIn, as
         * [RootRoute.UNREADABLE]: it would crash the app before any screen. Cancellation is rethrown.
         */
        internal fun routes(settings: Flow<mx.kompara.data.settings.Settings>): Flow<RootRoute> =
            settings.map { RootRouter.route(it.onboardingCompleted, null) }.catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                emit(RootRoute.UNREADABLE)
            }
    }
}
