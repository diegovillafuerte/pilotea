package mx.kompara.ui.onboarding

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.data.settings.SettingsSerialization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A settings file that cannot be read is a start-up error with a retry, never default settings. runTest fails on an
 * exception that escapes a coroutine, so each case also proves nothing escaped the root's (0.3.1 crashed here).
 */
class RootViewModelTest {
    internal class Store : DataStore<Preferences> {
        var failure: Throwable? = null
        var reads = 0
        /** While set, a read waits for it: a read in progress. */
        var gate: CompletableDeferred<Unit>? = null
        val prefs = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = flow { reads++; gate?.await(); failure?.let { throw it }; emitAll(prefs) }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(prefs.value).also { prefs.value = it }
    }

    private fun observe(failure: Throwable, onboarded: Boolean = true, check: suspend (RootViewModel, Store) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val store = Store().apply {
            this.failure = failure
            prefs.value = preferencesOf(booleanPreferencesKey(SettingsSerialization.KEY_ONBOARDING_COMPLETED) to onboarded)
        }
        val vm = RootViewModel(SettingsRepository(store))
        try {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.route.collect {} }
            check(vm, store)
        } finally { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun `an unreadable settings file is a start-up error and a retry continues into the tabs`() = observe(IOException("unreadable")) { vm, store ->
        assertEquals(RootRoute.UNREADABLE, vm.route.value)
        store.failure = null
        vm.retry()
        assertEquals(RootRoute.MAIN, vm.route.value)
    }

    @Test fun `a retry continues into onboarding when the settings say it is not done`() = observe(IOException("unreadable"), onboarded = false) { vm, store ->
        assertEquals(RootRoute.UNREADABLE, vm.route.value)
        store.failure = null
        vm.retry()
        assertEquals(RootRoute.ONBOARDING, vm.route.value)
    }

    @Test fun `a retry that fails again reads again and stays on the error`() = observe(IOException("unreadable")) { vm, store ->
        assertEquals(1, store.reads)
        vm.retry()
        assertEquals(2, store.reads)
        assertEquals(RootRoute.UNREADABLE, vm.route.value)
        assertFalse(vm.retrying.value)
    }

    @Test fun `a retry in progress says so, and a second tap does not cancel it`() = observe(IOException("unreadable")) { vm, store ->
        assertFalse(vm.retrying.value)
        val held = CompletableDeferred<Unit>().also { store.gate = it }
        vm.retry()
        assertTrue(vm.retrying.value)
        assertEquals(RootRoute.UNREADABLE, vm.route.value)
        vm.retry()
        assertEquals("the second tap neither cancels the read nor starts another", 2, store.reads)
        store.failure = null
        held.complete(Unit)
        assertEquals(RootRoute.MAIN, vm.route.value)
        assertFalse(vm.retrying.value)
    }

    @Test fun `a corrupt file is the same start-up error, never onboarding`() =
        observe(CorruptionException("Unable to parse preferences proto.")) { vm, _ ->
            assertEquals(RootRoute.UNREADABLE, vm.route.value)
        }

    @Test fun `cancellation is never shown as a failed read`() = observe(CancellationException("cancelled")) { vm, _ ->
        assertEquals(RootRoute.LOADING, vm.route.value)
    }

    /** A read's own flow: rethrown, the cancellation reaches the collector; swallowed, the flow would end with no route. */
    @Test fun `a read's cancellation is rethrown, not swallowed`() = runTest {
        val thrown = runCatching { RootViewModel.routes(flow { throw CancellationException("cancelled") }).toList() }.exceptionOrNull()
        assertTrue("$thrown", thrown is CancellationException && thrown.message == "cancelled")
    }
}
