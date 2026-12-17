package mx.kompara.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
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
        val window = compose.activity.window.decorView
        val bitmap = compose.runOnIdle {
            Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888).also { window.draw(Canvas(it)) }
        }
        return { above -> Contrast.pixel(bitmap.getPixel(window.width / 2, (bottom - 1 - above).toInt())) }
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
}
