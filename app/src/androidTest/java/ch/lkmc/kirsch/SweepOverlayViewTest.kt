package ch.lkmc.kirsch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.test.InstrumentationTestCase
import android.view.View
import ch.lkmc.kirsch.capture.SweepPolicy

@Suppress("DEPRECATION")
class SweepOverlayViewTest : InstrumentationTestCase() {
    private fun render(guidance: SweepPolicy.Guidance): Bitmap {
        val view = SweepOverlayView(instrumentation.targetContext)
        val size = 400
        view.measure(
            View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, size, size)
        view.showSweeping(1, guidance, "Move the phone")
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    fun testTargetSideIsHighlightedAndFollowsGuidance() {
        val left = render(SweepPolicy.Guidance.LEFT)
        val right = render(SweepPolicy.Guidance.RIGHT)
        val radius = (400 * 0.19f).toInt()
        val center = 200
        val leftSide = center - radius
        val rightSide = center + radius
        try {
            val leftTarget = left.getPixel(leftSide, center)
            val leftTrack = left.getPixel(rightSide, center)
            assertTrue("The requested side should differ from the idle track", leftTarget != leftTrack)
            assertEquals(leftTarget, right.getPixel(rightSide, center))
            assertEquals(leftTrack, right.getPixel(leftSide, center))
        } finally {
            left.recycle()
            right.recycle()
        }
    }

    fun testContentDescriptionCarriesCountAndPrompt() {
        val view = SweepOverlayView(instrumentation.targetContext)
        view.showSweeping(2, SweepPolicy.Guidance.LEFT, "Move the phone left")
        assertEquals(
            instrumentation.targetContext.getString(
                R.string.sweep_progress_description,
                2,
                SweepPolicy.SHOT_COUNT,
                "Move the phone left",
            ),
            view.contentDescription.toString(),
        )
    }
}
