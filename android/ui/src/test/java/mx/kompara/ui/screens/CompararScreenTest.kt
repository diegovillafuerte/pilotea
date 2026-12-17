package mx.kompara.ui.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import mx.kompara.data.settings.PreferredMetric
import mx.kompara.data.settings.RateBasis
import mx.kompara.ui.components.RootBottomBar
import mx.kompara.ui.contract.FrameContract
import mx.kompara.ui.contract.v4.V4Contract
import mx.kompara.ui.contract.v4.V4Snapshot
import mx.kompara.ui.fixtures.TuFixture
import mx.kompara.ui.fixtures.compareFixtureState
import mx.kompara.ui.nav.NavigationHeader
import mx.kompara.ui.stats.*
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Comparar's kit frames K1 and K2 and Tu ciudad's one honest state, under the shell's header and bar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompararScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fixture get() = TuFixture(ApplicationProvider.getApplicationContext())
    private val ciudad = listOf("Tu ciudad todavía no abre", "Cuando haya suficientes conductores de CDMX, aquí verás en qué lugar estás " +
        "entre ellos: en total, por app, por día y por hora.")

    @Composable private fun Host(state: CompararUiState, onTab: (CompararTab) -> Unit = {}, onRetry: () -> Unit = {}) {
        Scaffold(topBar = { NavigationHeader("Comparar", null, {}) }, bottomBar = { RootBottomBar(1, {}) }) { padding ->
            CompararContent(state, onTab, onRetry, Modifier.padding(padding).consumeWindowInsets(padding))
        }
    }

    /** C-11: the days' and hours' ordinary bars carry the comparison: at least 3:1 against the page, day and night. */
    @Test fun `K1's ordinary bars are readable against the page`() {
        var dark by mutableStateOf(false)
        compose.setContent { KomparaTheme(darkTheme = dark) { Box(Modifier.width(393.dp).height(852.dp)) { Host(compareFixtureState(fixture, "K1")) } } }
        val ready = compareFixtureState(fixture, "K1").tu as TuPresentation.Ready
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            compose.waitForIdle()
            val paper = (if (night) mx.kompara.ui.theme.NightColors else mx.kompara.ui.theme.DayColors).paper
            val bitmap = compose.runOnIdle { V4Snapshot.capture(compose.activity, 393) }
            for (question in listOf(ready.days, ready.hours)) {
                val box = compose.onNodeWithContentDescription(question.description).fetchSemanticsNode().boundsInRoot
                val count = question.bars.size
                val slot = (box.width - 9f * (count - 1)) / count
                // The axis line: from the chart's foot, the first drawn pixel in the gap after the first bar (paper elsewhere).
                val gap = (box.left + slot + 4.5f).toInt()
                val axis = (box.bottom.toInt() - 1 downTo box.top.toInt()).first { bitmap.getPixel(gap, it) != bitmap.getPixel(gap, box.bottom.toInt() - 1) }
                question.bars.forEachIndexed { i, bar ->
                    val x = (box.left + (slot + 9f) * i + slot / 2).toInt()
                    val contrast = mx.kompara.ui.theme.Contrast.ratio(mx.kompara.ui.theme.Contrast.pixel(bitmap.getPixel(x, axis - 1)), paper)
                    assertTrue("night=$night ${bar.label} contrast $contrast", bar.fraction == null || contrast >= 3.0)
                }
            }
        }
    }

    @Test fun `K1 K2 and Tu ciudad match their reviewed v4 baselines day night and large type`() {
        var frame by mutableStateOf("K1")
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                KomparaTheme(darkTheme = dark) { Box(Modifier.width(width.dp).height(852.dp)) { Host(compareFixtureState(fixture, frame)) } }
            }
        }
        for (id in listOf("K1", "K2", "ciudad")) {
            for ((night, scale, size) in listOf(Triple(false, 1f, 393), Triple(true, 1f, 393), Triple(false, 1.3f, 393), Triple(true, 2f, 320))) {
                compose.runOnIdle { frame = id; dark = night; font = scale; width = size }
                compose.waitForIdle()
                if (id == "ciudad") ciudad.forEach { assertTrue("missing $it", FrameContract.normalize(it) in FrameContract.visibleText(compose)) }
                else V4Contract.assertFrame(compose, id)
                val name = V4Snapshot.name("comparar", id, night, size, scale)
                V4Snapshot.assertNothingClipped(compose, name)
                V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, size) })
            }
        }
    }

    @Test fun `the two text tabs select Tú and Tu ciudad`() {
        var state by mutableStateOf(compareFixtureState(fixture, "K1"))
        val chosen = mutableListOf<CompararTab>()
        compose.setContent { KomparaTheme { Host(state, { chosen += it; state = state.copy(tab = it) }) } }
        compose.onNode(isSelectable() and hasText("Tú")).assertIsSelected()
        compose.onNode(isSelectable() and hasText("Tu ciudad")).assertIsNotSelected().performClick()
        assertEquals(listOf(CompararTab.CIUDAD), chosen)
        compose.onNodeWithText(ciudad[0]).assertExists()
        compose.onNodeWithText("¿Uber o DiDi?").assertDoesNotExist()
        compose.onNode(isSelectable() and hasText("Tú")).performClick()
        compose.onNodeWithText("¿Uber o DiDi?").assertExists()
    }

    @Test fun `first days never claim the semaforo is on`() {
        compose.setContent { KomparaTheme { Host(compareFixtureState(fixture, "K2")) } }
        compose.onNodeWithText("Mientras tanto, el semáforo compara cada oferta con tu meta.").assertExists()
        compose.onNodeWithText("ya compara", substring = true).assertDoesNotExist()
    }

    @Test fun `an unknown city says de tu ciudad and nothing on Tu ciudad sends data`() {
        compose.setContent { KomparaTheme { Host(CompararUiState(CompararTab.CIUDAD)) } }
        compose.onNodeWithText("Cuando haya suficientes conductores de tu ciudad", substring = true).assertExists()
        compose.onAllNodes(hasClickAction() and !isSelectable()).assertCountEquals(1) // only the header's gear
    }

    @Test fun `the charts read their groups aloud and follow the chosen basis and unit`() {
        val bruto = TuPresentation.of(fixture.k1(), PreferredMetric.IPK, RateBasis.GROSS)
        compose.setContent { KomparaTheme { Host(CompararUiState(tu = bruto)) } }
        compose.onNodeWithText("Tus viajes · últimas 4 semanas, hasta ayer · por km, bruto").assertExists()
        compose.onNodeWithText("DiDi te paga \$1.66 más por km.").assertExists()
        compose.onNodeWithContentDescription("DiDi \$13.46, Uber \$11.80").assertExists()
        compose.onNodeWithContentDescription("sábado \$15.50", substring = true).assertExists()
    }

    @Test fun `loading and error keep the tabs and retry`() {
        var state by mutableStateOf(CompararUiState())
        var retries = 0
        compose.setContent { KomparaTheme { Host(state, onRetry = { retries++ }) } }
        compose.onNodeWithContentDescription("Cargando").assertExists()
        compose.runOnIdle { state = CompararUiState(error = true) }
        compose.onNodeWithText("No pudimos abrir tus viajes").assertExists()
        compose.onNodeWithText("Reintentar").performClick()
        assertEquals(1, retries)
        compose.onNode(isSelectable() and hasText("Tu ciudad")).assertExists()
    }
}
