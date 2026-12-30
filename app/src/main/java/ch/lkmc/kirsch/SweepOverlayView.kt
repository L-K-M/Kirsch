package ch.lkmc.kirsch

import android.content.Context
import android.graphics.Path
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import ch.lkmc.kirsch.capture.SweepPolicy
import kotlin.math.min

/** The center count includes the first view. Each arc marks a captured side. */
class SweepOverlayView(context: Context) : View(context) {
    enum class Mode { HIDDEN, FRAMING, SWEEPING }

    private val density = resources.displayMetrics.density
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val scrimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val targetPaint = Paint(arcPaint).apply { alpha = 0x80 }
    private val targetMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.paper)
        alpha = 0xB3
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.paper)
        textSize = 26f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val guides = Path()
    private val halo = Paint(guidePaint).apply {
        strokeWidth = 5f * density
        color = 0x70000000
    }
    private val arcBounds = RectF()
    private val markerBounds = RectF()

    // Ring segment centers in canvas degrees: right, down, left, up. Each
    // segment spans 90 degrees less the gap between segments.
    private val segmentCenters = floatArrayOf(0f, 90f, 180f, 270f)
    private val segmentGapDegrees = 8f
    private val targetMarkerSpanDegrees = 26f

    private var mode = Mode.HIDDEN
    private var shots = 0
    private var guidance = SweepPolicy.Guidance.HOLD

    fun showFraming() {
        mode = Mode.FRAMING
        contentDescription = null
        invalidate()
    }

    fun showSweeping(
        keptFrames: Int,
        guidance: SweepPolicy.Guidance = SweepPolicy.Guidance.HOLD,
        prompt: String? = null,
    ) {
        val description = prompt?.let {
            resources.getString(R.string.sweep_progress_description, keptFrames, SweepPolicy.SHOT_COUNT, it)
        }
        if (mode == Mode.SWEEPING && shots == keptFrames && this.guidance == guidance &&
            contentDescription == description
        ) return
        shots = keptFrames
        this.guidance = guidance
        mode = Mode.SWEEPING
        contentDescription = description
        invalidate()
    }

    fun hide() {
        mode = Mode.HIDDEN
        contentDescription = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        when (mode) {
            Mode.HIDDEN -> Unit
            Mode.FRAMING -> drawFraming(canvas)
            Mode.SWEEPING -> drawSweeping(canvas)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        guides.rewind()
        val inset = min(w, h) * 0.08f
        val arm = min(34f * density, min(w, h) * 0.16f)
        val bend = arm * 0.42f
        for (dx in listOf(-1, 1)) for (dy in listOf(-1, 1)) {
            val x = if (dx == 1) inset else w - inset
            val y = if (dy == 1) inset else h - inset
            guides.moveTo(x + arm * dx, y)
            guides.lineTo(x + bend * dx, y)
            guides.quadTo(x, y, x, y + bend * dy)
            guides.lineTo(x, y + arm * dy)
        }
    }

    private fun drawFraming(canvas: Canvas) {
        canvas.drawPath(guides, halo)
        canvas.drawPath(guides, guidePaint)
    }

    private fun drawSweeping(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        val centerX = width / 2f
        val centerY = height / 2f
        val radius = min(width, height) * 0.19f
        arcBounds.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
        val segmentSpan = 90f - segmentGapDegrees
        val target = when (guidance) {
            SweepPolicy.Guidance.RIGHT -> 0
            SweepPolicy.Guidance.DOWN -> 1
            SweepPolicy.Guidance.LEFT -> 2
            SweepPolicy.Guidance.UP -> 3
            else -> null
        }
        for (index in segmentCenters.indices) {
            val center = segmentCenters[index]
            val paint = when {
                index < shots - 1 -> arcPaint
                index == target -> targetPaint
                else -> trackPaint
            }
            canvas.drawArc(arcBounds, center - segmentSpan / 2, segmentSpan, false, paint)
        }
        if (target != null) {
            val markerRadius = radius + 14f * density
            markerBounds.set(
                centerX - markerRadius,
                centerY - markerRadius,
                centerX + markerRadius,
                centerY + markerRadius,
            )
            val center = segmentCenters[target]
            canvas.drawArc(
                markerBounds,
                center - targetMarkerSpanDegrees / 2,
                targetMarkerSpanDegrees,
                false,
                targetMarkerPaint,
            )
        }
        val count = resources.getString(R.string.shot_count, shots, SweepPolicy.SHOT_COUNT)
        countPaint.textSize = min(30f * density, radius * 0.55f)
        canvas.drawText(count, centerX, centerY + countPaint.textSize / 3f, countPaint)
    }
}
