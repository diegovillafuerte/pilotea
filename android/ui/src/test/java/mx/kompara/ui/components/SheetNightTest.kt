package mx.kompara.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import mx.kompara.ui.fixtures.ImssFixture
import mx.kompara.ui.fixtures.imssFixtureSheet
import mx.kompara.ui.screens.IncentivesContent
import mx.kompara.ui.screens.incentivesTitle
import mx.kompara.ui.theme.Contrast
import mx.kompara.ui.theme.KomparaTheme
import mx.kompara.ui.theme.KomparaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/**
 * The real modal sheet over a page, day and night. By night the sheet was the page's own colour under a 35% scrim
 * (its edge measured 1.04:1, and the dimmed page text was as bright as the sheet's grey text); it needs an edge, its
 * field needs its own, and every text on it 4.5:1. By day nothing changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SheetNightTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var night by mutableStateOf(false)
    /** The activity's window with the sheet's own window (its scrim included) drawn over it, as the screen shows them. */
    private fun render(): Bitmap {
        compose.waitForIdle()
        return compose.runOnIdle {
            val page = compose.activity.window.decorView
            @Suppress("UNCHECKED_CAST")
            val views = ReflectionHelpers.getField<List<View>>(ReflectionHelpers.callStaticMethod<Any>(
                Class.forName("android.view.WindowManagerGlobal"), "getInstance"), "mViews")
            Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888).also { bitmap ->
                val canvas = Canvas(bitmap)
                page.draw(canvas)
                views.filter { it !== page }.forEach { window ->
                    val at = IntArray(2).also(window::getLocationOnScreen)
                    canvas.save(); canvas.translate(at[0].toFloat(), at[1].toFloat()); window.draw(canvas); canvas.restore()
                }
            }
        }
    }
    private fun bounds(text: String): Rect = bounds(compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode())
    private fun bounds(node: SemanticsNode): Rect = node.boundsInWindow.translate(node.positionOnScreen - node.positionInWindow)
    private fun Bitmap.at(x: Float, y: Float) = Contrast.pixel(getPixel(x.toInt(), y.toInt()))

    /**
     * TD-V4-36: "Tu nombre" took its fill and resting edge from the Material scheme, which the night sheet does not raise:
     * the field was the sheet's own colour (1.00:1) under a rule-coloured border (1.04:1) until focused. It now takes the
     * page colour inside the sheet, as the incentives field does. By day its colours do not change.
     */
    @Test fun `by night the name field stands off its sheet, by day it keeps its colours`() {
        compose.setContent { KomparaTheme(darkTheme = night) {
            mx.kompara.ui.screens.AccountContent(mx.kompara.ui.stats.AccountUiState(loaded = true, phone = "5500000000", name = "Ana", sheet = "name"))
        } }
        for (case in listOf(false, true)) {
            compose.runOnIdle { night = case }
            val image = render()
            val title = compose.onAllNodesWithText("Tu nombre", useUnmergedTree = true).fetchSemanticsNodes().map(::bounds).maxBy { it.top }
            val surface = image.at(title.left - 8, title.center.y)
            val box = bounds(compose.onNode(hasContentDescription("Opcional"), useUnmergedTree = true).fetchSemanticsNode())
            val field = image.at(box.left + 8, box.center.y)
            if (!night) {
                assertEquals("day sheet", Color.White, surface)
                assertEquals("day field", mx.kompara.ui.theme.DayColors.paperSecondary, field)
            } else {
                val contrast = Contrast.ratio(field, surface)
                assertTrue("night field against its sheet $contrast", contrast >= 1.2)
            }
        }
    }

    @Test fun `by night the sheet stands off the dimmed page and its field and text stay readable, by day nothing changes`() {
        val sheet = imssFixtureSheet(ImssFixture(ApplicationProvider.getApplicationContext()).m1(), "UBER", "1800")
        compose.setContent { KomparaTheme(darkTheme = night) {
            Box(Modifier.fillMaxSize().background(KomparaTheme.colors.paper)) {
                Column { Text("Página", style = KomparaType.headline) }
                SheetScaffold(incentivesTitle(sheet), {}) { IncentivesContent(sheet, {}, {}, {}) }
            }
        } }
        for (case in listOf(false, true)) {
            compose.runOnIdle { night = case }
            val image = render()
            val title = bounds("Incentivos de Uber")
            val surface = image.at(title.left - 8, title.center.y)
            val page = image.at(image.width - 4f, 4f)
            val field = bounds("Incentivos y bonos").let { image.at(it.left - 6, it.center.y) }
            if (!night) {
                assertEquals("day sheet", Color.White, surface)
                assertEquals("day scrim, 35% black over white", Color(166, 166, 166), page)
            } else {
                val edge = Contrast.ratio(surface, page)
                assertTrue("night sheet edge $edge", edge >= 1.25)
            }
            assertTrue("night=$night the field keeps an edge on the sheet", Contrast.ratio(field, surface) >= 1.1)
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
                // Text drawn on the sheet itself (a button's label sits on its own fill, the field's on the field).
                .fetchSemanticsNodes().filter { node -> node.boundsInWindow.top >= title.top &&
                    bounds(node).let { image.at(it.left - 1, it.top + 1) } == surface }.also { assertTrue(it.size >= 4) }.forEach { node ->
                    val results = mutableListOf<TextLayoutResult>()
                    node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                    results.forEach { r ->
                        val colors = listOf(r.layoutInput.style.color) + r.layoutInput.text.spanStyles.map { it.item.color }
                        colors.filter { it != Color.Unspecified }.forEach { color ->
                            val contrast = Contrast.ratio(color.copy(alpha = 1f), surface)
                            assertTrue("night=$night '${r.layoutInput.text}' $contrast", contrast >= 4.5)
                        }
                    }
                }
        }
    }
}
