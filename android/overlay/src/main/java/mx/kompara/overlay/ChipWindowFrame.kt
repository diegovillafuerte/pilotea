package mx.kompara.overlay

import android.content.Context
import android.widget.FrameLayout

/**
 * F1: the chip window's root, holding the ComposeView. Android measures a WRAP_CONTENT window first at most
 * `config_prefDialogWidth` wide (320 dp on phones) and widens it only for a root that reports
 * MEASURED_STATE_TOO_SMALL. A ComposeView never reports it: it accepts the 320 dp, WindowManager gives the window that
 * width, and a wider plate (338 dp at twice the text size) was laid out narrower than it was placed, so the chip never
 * settled. This frame measures the chip at its own size, which MeasuredVerdictChip chose, and says when the window
 * offered less, so the window is given the plate's size.
 */
internal class ChipWindowFrame(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val chip = getChildAt(0) ?: return super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        chip.measure(unbounded, unbounded)
        setMeasuredDimension(resolveSizeAndState(chip.measuredWidth, widthMeasureSpec, 0),
            resolveSizeAndState(chip.measuredHeight, heightMeasureSpec, 0))
    }
}
