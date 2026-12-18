package mx.kompara.ui.onboarding

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import mx.kompara.ui.paywall.DataStoreGateFunnel
import mx.kompara.ui.paywall.GateEvent
import mx.kompara.ui.paywall.GateSurface
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** The funnels' counts are bookkeeping: a write that fails (a full phone) is dropped; cancellation still ends the caller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FunnelWriteFailureTest {
    private class Full(private val failure: Throwable) : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw failure
    }

    @Test fun `an onboarding count that cannot be saved is dropped`() = runTest {
        DataStoreOnboardingFunnel(Full(IOException("disk full"))).record(OnboardingStep.DISCLOSURE)
    }

    @Test fun `a paywall count that cannot be saved is dropped`() = runTest {
        DataStoreGateFunnel(Full(IOException("disk full"))).record(GateSurface.entries.first(), GateEvent.PAYWALL_OPENED)
    }

    @Test fun `cancellation is not dropped`() = runTest {
        val onboarding = runCatching { DataStoreOnboardingFunnel(Full(CancellationException("gone"))).record(OnboardingStep.DONE) }
        assertTrue("${onboarding.exceptionOrNull()}", onboarding.exceptionOrNull() is CancellationException)
        val gate = runCatching { DataStoreGateFunnel(Full(CancellationException("gone"))).record(GateSurface.entries.first(), GateEvent.PAYWALL_OPENED) }
        assertTrue("${gate.exceptionOrNull()}", gate.exceptionOrNull() is CancellationException)
    }
}
