package mx.kompara.ui.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.ui.nav.KomparaRoot
import mx.kompara.ui.theme.KomparaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** The root draws the start-up error for an unreadable settings file, and its one action reads the file again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupErrorScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = RootViewModelTest.Store().apply { failure = IOException("unreadable") }
    private val vm = RootViewModel(SettingsRepository(store))
    @After fun cleanup() = vm.viewModelScope.cancel()

    @Test fun `the root shows the start-up error and Reintentar reads the settings again`() {
        compose.setContent { KomparaTheme { KomparaRoot(rootViewModel = vm) } }
        compose.onNodeWithText("No pudimos abrir tus ajustes").assertIsDisplayed()
        compose.onNodeWithText("No se borró nada. Inténtalo otra vez.").assertIsDisplayed()
        val before = compose.runOnIdle { store.reads }
        compose.onNodeWithText("Reintentar").performClick()
        compose.runOnIdle { assertEquals(before + 1, store.reads) }
        compose.onNodeWithText("No pudimos abrir tus ajustes").assertIsDisplayed()
    }
}
