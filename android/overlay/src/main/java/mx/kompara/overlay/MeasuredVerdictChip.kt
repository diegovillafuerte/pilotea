package mx.kompara.overlay

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.clearAndSetSemantics
import mx.kompara.parsers.model.HostGeometry
import mx.kompara.parsers.model.HostRect
import mx.kompara.ui.components.Regla
import mx.kompara.ui.components.ReglaModel
import mx.kompara.ui.components.ReglaPresence
import kotlin.math.min

/**
 * Measure both real plates, including long labels, BEFORE choosing a slot or drawing anything. A-10: both are measured and
 * placed at the driver's font scale first. Only when neither format has a slot there, too wide or too tall, are they
 * measured and placed again as the kit's 1.3× pill, then the 1× pill, so large text draws a smaller chip instead of none
 * and never a smaller one where the driver's own size fits. The plate is drawn at the scale it was placed at. F1: a
 * [limit] is the room the overlay's window actually gave a placed plate; a plate larger than it falls back the same way.
 */
@Composable
internal fun MeasuredVerdictChip(
    state: ReglaModel,
    geometry: HostGeometry,
    viewport: OverlayViewport,
    nowMs: Long,
    saved: OverlayPosition?,
    visible: Boolean,
    reducedMotion: Boolean,
    darkHost: Boolean,
    callbacks: VerdictChipCallbacks,
    modifier: Modifier = Modifier,
    dock: Boolean = false,
    savedDocked: Boolean = false,
    /** The displayed plate's presence, so the host can tell an entered plate from one still at alpha 0. */
    onPresence: (MutableTransitionState<Boolean>) -> Unit = {},
    /** WP-AD: rects the unread notice's mask must never touch (its card); empty for every offer's chip. */
    keepClear: List<HostRect> = emptyList(),
    limit: ChipSize? = null,
    onPlacement: (OverlayPlacement) -> Unit,
) {
    val density = LocalDensity.current
    val scales = listOf(density.fontScale, min(density.fontScale, 1.3f), min(density.fontScale, 1f)).distinct()
    fun at(scale: Float) = if (scale == density.fontScale) density else Density(density.density, scale)
    SubcomposeLayout(modifier) { _ ->
        fun measured(slot: String, scale: Float, compact: Boolean) = subcompose("$slot-$scale") {
            CompositionLocalProvider(LocalDensity provides at(scale)) { Regla(state, Modifier.clearAndSetSemantics {}, compact = compact) }
        }.single().measure(Constraints())
        fun placed(scale: Float): OverlayPlacement {
            val full = measured("measure-full", scale, compact = false)
            val compact = measured("measure-compact", scale, compact = true)
            return OverlayPositioning.place(geometry, geometry.packageName, viewport, nowMs,
                ChipSize(full.width, full.height), ChipSize(compact.width, compact.height), saved, dock, savedDocked,
                keepClear = keepClear)
        }
        fun fits(d: OverlayPlacement) = limit == null || d !is OverlayPlacement.Displayed ||
            d.size.width <= limit.width && d.size.height <= limit.height
        var scale = scales.first()
        var decision = placed(scale)
        for (smaller in scales.drop(1)) {
            if (decision !is OverlayPlacement.Suppressed && fits(decision)) break
            scale = smaller
            decision = placed(smaller)
        }
        if (!fits(decision)) decision = OverlayPlacement.Unsupported("WINDOW_TOO_SMALL")
        val shown = decision as? OverlayPlacement.Displayed
        val plate = shown?.let {
            subcompose("display") {
                // WP-AB: composed visible, the plate is present in its first composition, with no entrance, so the
                // traversal that reveals the overlay's window already draws all of it (on the S25 some windows drew
                // no frame after that one). Later exits, and entries after them, still animate.
                val presence = remember { MutableTransitionState(visible) }
                SideEffect { onPresence(presence) }
                ReglaPresence(visible, reducedMotion, presence) {
                    CompositionLocalProvider(LocalDensity provides at(scale)) {
                        VerdictChipUi(state, callbacks, compact = it.format == PlateFormat.COMPACT, darkHost = darkHost)
                    }
                }
                // A plate composed hidden, or one whose exit has ended, emits no node: nothing to measure or place.
            }.firstOrNull()?.measure(Constraints.fixed(it.size.width, it.size.height))
        }
        // Without a plate the layout is the 1 px of an undisplayed chip. onPlacement still says where the chip would
        // go; the host sees a window that is not the placed size and holds it hidden (OverlayController, PLATE_ABSENT).
        val size = shown?.size?.takeIf { plate != null }
        layout(size?.width ?: 1, size?.height ?: 1) {
            plate?.place(0, 0)
            onPlacement(decision)
        }
    }
}
