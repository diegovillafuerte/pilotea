package mx.kompara.ui.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.ui.theme.KomparaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * While the answer to the disclosure is being saved (a slow, nearly full phone), both actions are disabled and the
 * tapped one says "Guardando…": a correction tapped meanwhile is never dropped unseen. What a saved or failed answer
 * means is unchanged. The actions sit after the whole disclosure (C-06), so each is scrolled into view first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisclosureSavingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Writes wait while [held] is pending and fail while [fail] is set. */
    private class Store : DataStore<Preferences> {
        var held: CompletableDeferred<Unit>? = null
        var fail = false
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            held?.await()
            if (fail) throw IOException("disk full")
            return transform(data.value).also { data.value = it }
        }
    }

    private val settingsStore = Store()
    private val settings = SettingsRepository(settingsStore)
    /** The funnel's own store: its counts can wait and fail on their own. */
    private val counts = Store()
    private val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
        override fun load() = ReaderMemory()
        override fun save(memory: ReaderMemory) {}
    }, Clock.fixed(Instant.parse("2026-12-18T15:00:00Z"), ZoneId.of("America/Mexico_City")))
    private lateinit var vm: OnboardingViewModel
    @After fun cleanup() { if (::vm.isInitialized) vm.viewModelScope.cancel() }

    private fun disclosure() {
        vm = OnboardingViewModel(settings, DataStoreOnboardingFunnel(counts), reader, SavedStateHandle(), compose.activity)
        compose.setContent { KomparaTheme { OnboardingNavGraph({}, viewModel = vm, entry = OnboardingEntry.FIRST_RUN) } }
        compose.onNodeWithText("Empezar").performClick()
        compose.onNodeWithText("Lo que hace Kompara").assertIsDisplayed()
    }
    private fun stored() = runBlocking { settings.settings.first() }

    @Test fun `while Acepto is being saved both actions are disabled, so No acepto cannot be tapped`() {
        disclosure()
        val held = CompletableDeferred<Unit>().also { settingsStore.held = it }
        compose.onNodeWithText("Acepto").performScrollTo().performClick()
        compose.onNodeWithText("Guardando…").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("No acepto").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { held.complete(Unit) }
        compose.onNodeWithText("Enciende Kompara en Accesibilidad").assertIsDisplayed()
        assertTrue(stored().readerDisclosureAccepted)
        assertEquals(true, reader.state.value.disclosureAccepted)
    }

    @Test fun `while the count after Acepto waits and then fails, both actions stay disabled, then it goes on`() {
        disclosure()
        val counting = CompletableDeferred<Unit>().also { counts.held = it }
        counts.fail = true
        compose.onNodeWithText("Acepto").performScrollTo().performClick()
        compose.onNodeWithText("Guardando…").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("No acepto").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { counting.complete(Unit) }
        compose.onNodeWithText("Enciende Kompara en Accesibilidad").assertIsDisplayed()
        assertTrue(stored().readerDisclosureAccepted)
    }

    @Test fun `while No acepto is being saved Acepto is disabled, and the first run then ends as before`() {
        disclosure()
        val held = CompletableDeferred<Unit>().also { settingsStore.held = it }
        compose.onNodeWithText("No acepto").performScrollTo().performClick()
        compose.onNodeWithText("Guardando…").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Acepto").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        assertEquals("closed at the tap, as before", false, reader.state.value.disclosureAccepted)
        compose.runOnIdle { held.complete(Unit) }
        compose.waitForIdle()
        assertEquals(OnboardingPage.DONE, vm.page.value)
        assertFalse(stored().readerDisclosureAccepted)
        assertTrue(stored().onboardingCompleted)
    }

    @Test fun `a failed save of Acepto enables both again with the error, and opens nothing`() {
        disclosure()
        settingsStore.fail = true
        compose.onNodeWithText("Acepto").performScrollTo().performClick()
        compose.onNodeWithText("No pudimos guardar tu respuesta. Inténtalo otra vez.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Acepto").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("No acepto").performScrollTo().assertIsEnabled()
        assertEquals(OnboardingPage.DISCLOSURE, vm.page.value)
        assertNotEquals(true, reader.state.value.disclosureAccepted)
    }
}
