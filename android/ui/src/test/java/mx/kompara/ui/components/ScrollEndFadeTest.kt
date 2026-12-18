package mx.kompara.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import mx.kompara.ui.onboarding.OnboardingFrame
import mx.kompara.ui.theme.Contrast
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * TD-V4-31: at large text a screen's content can stop exactly at its fixed footer and look finished. While more follows,
 * the scroll's last line of body text fades into the page; a screen without a fixed footer draws as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScrollEndFadeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var page = Color.Unspecified
    private var ink = Color.Unspecified

    /** A block of ink taller than the screen, under a fixed footer or none; the pixel `above` dp over the scroll's edge. */
    private fun render(footer: Boolean): (Int) -> Color {
        compose.setContent { KomparaTheme(darkTheme = false) {
            page = KomparaTheme.colors.paper; ink = KomparaTheme.colors.ink
            ScreenScaffold("Ayuda", footer = if (footer) ({ Text("Escríbenos") }) else null) {
                Box(Modifier.fillMaxWidth().height(2_000.dp).background(KomparaTheme.colors.ink))
            }
        } }
        val bottom = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInWindow.bottom
        return { above -> pixel((bottom - 1 - above).toInt()) }
    }

    /** The window's pixel at [y], halfway across (1 dp = 1 px here). */
    private fun pixel(y: Int): Color = compose.runOnIdle {
        val window = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888).also { window.draw(Canvas(it)) }
        Contrast.pixel(bitmap.getPixel(window.width / 2, y))
    }

    @Test fun `above a fixed footer the content that follows fades into the page`() {
        val edge = render(footer = true)
        val last = edge(0)
        assertTrue("The last row is the page: $last", maxOf(abs(last.red - page.red), abs(last.green - page.green), abs(last.blue - page.blue)) < .03f)
        assertEquals("Above the fade (one 22 sp line) the content is untouched", ink, edge(23))
    }

    @Test fun `without a fixed footer the scroll's edge is unchanged`() {
        val edge = render(footer = false)
        assertEquals(ink, edge(0))
    }

    @Test fun `when only the scroll's own bottom padding is below the edge, the last content is not faded`() {
        var block by mutableStateOf(2_000.dp)
        compose.setContent { KomparaTheme(darkTheme = false) {
            ink = KomparaTheme.colors.ink
            ScreenScaffold("Ayuda", footer = { Text("Escríbenos") }) {
                Box(Modifier.fillMaxWidth().height(block).background(KomparaTheme.colors.ink))
            }
        } }
        val viewport = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInWindow
        // The block ends 10 dp above the edge: 14 of the scroll's 24 dp bottom padding are hidden, and nothing else.
        block = (viewport.height - 10).dp
        assertEquals(ink, pixel(viewport.bottom.toInt() - 11))
    }

    @Test fun `a focused field the scroll keeps at its edge is not faded`() {
        var screen by mutableStateOf(852.dp)
        compose.setContent { KomparaTheme(darkTheme = false) {
            ink = KomparaTheme.colors.ink
            Box(Modifier.height(screen)) {
                ScreenScaffold("Tu meta y tu mínimo", footer = { Text("Guardar") }) {
                    Spacer(Modifier.height(300.dp))
                    BasicTextField("", {}, Modifier.fillMaxWidth().height(48.dp).background(KomparaTheme.colors.ink).testTag("field"))
                    Spacer(Modifier.height(300.dp))
                }
            }
        } }
        compose.onNodeWithTag("field").requestFocus()
        // The keyboard comes up: the scroll's viewport shrinks and keeps the focused field in view, flush with its edge.
        screen = 450.dp
        val viewport = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInWindow
        val field = compose.onNodeWithTag("field").fetchSemanticsNode().boundsInWindow
        assertEquals(viewport.bottom, field.bottom, 1f)
        assertEquals("The field's last row", ink, pixel(field.bottom.toInt() - 1))
    }

    /** The disclosure's footer ("Acepto", "No acepto") scrolls with the content: what reaches the edge is tappable, never faded. */
    @Test fun `where the footer scrolls with the content, the scroll's edge is unchanged`() {
        compose.setContent { KomparaTheme(darkTheme = false) {
            ink = KomparaTheme.colors.ink
            OnboardingFrame(null, footerAfterContent = true, footer = {
                Box(Modifier.fillMaxWidth().height(48.dp).background(KomparaTheme.colors.ink))
            }) { Box(Modifier.fillMaxWidth().height(2_000.dp).background(KomparaTheme.colors.ink)) }
        } }
        val bottom = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInWindow.bottom
        assertEquals(ink, pixel(bottom.toInt() - 1))
    }
}
