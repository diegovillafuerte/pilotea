package mx.kompara.ui.service

import android.os.Build
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import mx.kompara.data.service.ReaderPhase
import mx.kompara.data.service.ReaderReadiness
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.ui.components.StatusGlyph
import mx.kompara.ui.onboarding.OnboardingViewModel

/**
 * S7: onboarding's screen-sharing condition over the live lane flags: this phone reads only while it shares the screen
 * (below Android 11, or after the silent lane failed) and nothing shares it. Ganancias, Ajustes and the Semáforo screen
 * all read this one.
 */
val captureConsentNeeded: Flow<Boolean> = combine(ScreenReaderState.silentLaneFailed, ScreenReaderState.silentLaneActive,
    ScreenReaderState.running) { failed, silent, running -> OnboardingViewModel.needsCaptureConsent(Build.VERSION.SDK_INT, failed, silent, running) }

/** S7: with the permission granted and nothing to read with ([captureConsentNeeded]), the semáforo is off, not prepared. */
fun ReaderReadiness.captureMissing(needsCaptureConsent: Boolean) = needsCaptureConsent && permission == true && !paused

fun ReaderReadiness.statusLabel(captureMissing: Boolean = false): String = if (captureMissing) "Semáforo apagado" else when (phase) {
    ReaderPhase.OFF -> "Semáforo apagado"
    ReaderPhase.PREPARED -> "Semáforo preparado"
    ReaderPhase.WORKING -> "Semáforo funcionando"
    ReaderPhase.ATTENTION -> "Batería con restricciones · aún funciona"
    // A pause can still come from the screen-capture fallback's own stop; the driver turned it off.
    ReaderPhase.PAUSED -> "Semáforo apagado"
}
fun ReaderReadiness.statusGlyph(captureMissing: Boolean = false): StatusGlyph = if (captureMissing) StatusGlyph.OFF else when (phase) {
    ReaderPhase.OFF -> StatusGlyph.OFF
    ReaderPhase.PREPARED -> StatusGlyph.WAITING
    ReaderPhase.WORKING -> StatusGlyph.HEALTHY
    ReaderPhase.ATTENTION -> StatusGlyph.ATTENTION
    ReaderPhase.PAUSED -> StatusGlyph.OFF
}
