package mx.kompara.ui.nav

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import mx.kompara.ui.contract.v4.V4Snapshot
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S-025 (e): Pregúntale a Kompara's icon sits beside the gear on the three tab roots, only while the server says it is on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
class AskEntryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var nav: NavHostController
    private var enabled by mutableStateOf(false)
    private var font by mutableFloatStateOf(1f)
    private var width by mutableIntStateOf(393)

    private fun shell() = compose.setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
            KomparaTheme {
                Box(Modifier.width(width.dp).height(852.dp)) {
                    nav = rememberNavController()
                    KomparaShell(nav, askEnabled = enabled) {
                        composable("ganancias") { Text("Pantalla Ganancias") }
                        composable("comparar") { Text("Pantalla Comparar") }
                        composable("imss") { Text("Pantalla IMSS") }
                        composable("ajustes") { Text("Pantalla Ajustes") }
                        composable(KomparaDestination.ASK_ROUTE) { Text("Pantalla Pregúntale") }
                    }
                }
            }
        }
    }
    private fun route() = compose.runOnIdle { nav.currentDestination?.route }
    private fun tab(label: String) = compose.onNode(isSelectable() and hasText(label))

    @Test fun `no icon until the server says it is on`() {
        shell()
        for (label in listOf("Ganancias", "Comparar", "IMSS")) {
            tab(label).performClick()
            compose.onNodeWithContentDescription("Ajustes").assertExists()
            compose.onNodeWithContentDescription("Pregúntale a Kompara").assertDoesNotExist()
        }
    }

    @Test fun `on, it is on every tab root, opens the screen over its root, and back returns there`() {
        enabled = true
        shell()
        for (label in listOf("Ganancias", "Comparar", "IMSS")) {
            tab(label).performClick()
            compose.onNodeWithContentDescription("Pregúntale a Kompara").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        compose.onNodeWithContentDescription("Pregúntale a Kompara").performClick()
        assertEquals("ask", route())
        // A drill-in: its title and the back arrow, no bar, no icon.
        compose.onNodeWithText("Pregúntale a Kompara").assertExists()
        compose.onNodeWithContentDescription("Pregúntale a Kompara").assertDoesNotExist()
        compose.onAllNodes(isSelectable()).assertCountEquals(0)
        compose.onNodeWithContentDescription("Volver").performClick()
        assertEquals("imss", route())
        // Ajustes, a drill-in too, has no icon either.
        compose.onNodeWithContentDescription("Ajustes").performClick()
        compose.onNodeWithContentDescription("Pregúntale a Kompara").assertDoesNotExist()
        // Switched off on the server, it leaves the roots.
        compose.onNodeWithContentDescription("Volver").performClick()
        compose.runOnIdle { enabled = false }
        compose.onNodeWithContentDescription("Pregúntale a Kompara").assertDoesNotExist()
    }

    @Test fun `the root keeps its title whole beside both icons at 2x on 320 dp`() {
        enabled = true; font = 2f; width = 320
        shell()
        for (label in listOf("Ganancias", "Comparar", "IMSS")) {
            tab(label).performClick()
            V4Snapshot.assertNothingClipped(compose, "shell_$label")
            val title = compose.onAllNodesWithText(label).fetchSemanticsNodes().minBy { it.boundsInRoot.top }
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            title.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
            assertEquals("$label stays on one line", 1, layout.single().lineCount)
            val icon = compose.onNodeWithContentDescription("Pregúntale a Kompara").fetchSemanticsNode().boundsInRoot
            assertTrue(icon.right <= compose.onNodeWithContentDescription("Ajustes").fetchSemanticsNode().boundsInRoot.left)
        }
    }
}
