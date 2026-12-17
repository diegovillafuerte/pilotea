package mx.kompara.overlay

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Placeable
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
 * Measure both real plates, including long labels, BEFORE choosing a slot or drawing anything. A-10: each plate is the
 * largest that fits the widest slot of its three sizes, the driver's font scale, the kit's 1.3× pill and the 1× pill, so
 * large text on a narrow phone draws a smaller chip instead of none; the plate is drawn at the size it was measured at.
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
    onPlacement: (OverlayPlacement) -> Unit,
) {
    val density = LocalDensity.current
    val scales = listOf(density.fontScale, min(density.fontScale, 1.3f), min(density.fontScale, 1f)).distinct()
    fun at(scale: Float) = if (scale == density.fontScale) density else Density(density.density, scale)
    SubcomposeLayout(modifier) { _ ->
        val widest = OverlayPositioning.widestPlate(viewport)
        fun fitted(slot: String, compact: Boolean): Pair<Placeable, Float> {
            var plate: Pair<Placeable, Float>? = null
            for (scale in scales) {
                plate = subcompose("$slot-$scale") { CompositionLocalProvider(LocalDensity provides at(scale)) {
                    Regla(state, Modifier.clearAndSetSemantics {}, compact = compact)
                } }.single().measure(Constraints()) to scale
                if (plate.first.width <= widest) break
            }
            return requireNotNull(plate)
        }
        val (full, fullScale) = fitted("measure-full", compact = false)
        val (compact, compactScale) = fitted("measure-compact", compact = true)
        val decision = OverlayPositioning.place(geometry, geometry.packageName, viewport, nowMs,
            ChipSize(full.width, full.height), ChipSize(compact.width, compact.height), saved, dock, savedDocked,
            keepClear = keepClear)
        val shown = decision as? OverlayPlacement.Displayed
        val plate = shown?.let {
            subcompose("display") {
                // WP-AB: composed visible, the plate is present in its first composition, with no entrance, so the
                // traversal that reveals the overlay's window already draws all of it (on the S25 some windows drew
                // no frame after that one). Later exits, and entries after them, still animate.
                val presence = remember { MutableTransitionState(visible) }
                SideEffect { onPresence(presence) }
                ReglaPresence(visible, reducedMotion, presence) {
                    CompositionLocalProvider(LocalDensity provides at(if (it.format == PlateFormat.COMPACT) compactScale else fullScale)) {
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
