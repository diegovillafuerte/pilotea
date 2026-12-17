package mx.kompara.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/** WCAG 2 contrast between two opaque colours: (lighter + 0.05) ÷ (darker + 0.05). */
internal object Contrast {
    fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    /** An ARGB pixel from a captured bitmap as an opaque colour. */
    fun pixel(argb: Int): Color = Color(argb).copy(alpha = 1f)
}
