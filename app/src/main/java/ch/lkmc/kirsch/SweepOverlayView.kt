package ch.lkmc.kirsch

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Path
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.AnimationUtils
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/**
 * Camera overlay for the scan flow. In framing mode it draws corner guides;
 * during a sweep it draws a four-segment coverage ring in the
 * fingerprint-enrollment pattern: each segment (right, down, left, up) fills
 * as the user's accumulated motion reaches that direction's target.
 *
 * The ring is driven exclusively by measured camera motion reported by the
 * capture controller, and no visual target is ever placed at print corners
 * or any other image position. Nothing shown here reacts to glare or image
 * content. The guidance text below the viewfinder ([MainActivity]) is fixed
 * apart from one prompt to move more slowly, chosen from camera speed and
 * exposure time only.
 */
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
    private val flourishPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val percentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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

    // Ring segment centers in canvas degrees: right, down, left, up. Each
    // segment spans 90 degrees and grows outward from its center.
    private val segmentCenters = floatArrayOf(0f, 90f, 180f, 270f)
    private val segmentGapDegrees = 8f

    private var mode = Mode.HIDDEN
    private var progress = 0f
    private var directions = FloatArray(4)

    // Measured motion arrives in bursts, so the drawn ring chases the
    // reported values with a short exponential ease instead of jumping.
    // This is pure rendering: the underlying progress stays motion-only.
    private var displayedProgress = 0f
    private val displayedDirections = FloatArray(4)
    private var lastFrameMs = 0L
    private var flourishStartMs = 0L

    private companion object {
        const val CHASE_RATE = 11f
        const val SETTLE_EPSILON = 0.003f
        const val FLOURISH_DURATION_MS = 450L
    }

    fun showFraming() {
        mode = Mode.FRAMING
        invalidate()
    }

    fun showSweeping() {
        if (mode != Mode.SWEEPING) {
            progress = 0f
            directions = FloatArray(4)
            displayedProgress = 0f
            displayedDirections.fill(0f)
            lastFrameMs = 0L
            flourishStartMs = 0L
        }
        mode = Mode.SWEEPING
        invalidate()
    }

    fun setSweepProgress(value: Float, directionValues: FloatArray) {
        progress = value.coerceIn(0f, 1f)
        if (directionValues.size == directions.size) {
            directions = directionValues.copyOf()
        }
        if (mode == Mode.SWEEPING) invalidate()
    }

    fun hide() {
        mode = Mode.HIDDEN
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
        val now = AnimationUtils.currentAnimationTimeMillis()
        val deltaSeconds = if (lastFrameMs == 0L) 0f else ((now - lastFrameMs) / 1000f).coerceIn(0f, 0.1f)
        lastFrameMs = now
        val animate = ValueAnimator.areAnimatorsEnabled()
        val blend = if (!animate) 1f else 1f - exp(-deltaSeconds * CHASE_RATE)
        displayedProgress += (progress - displayedProgress) * blend
        for (index in displayedDirections.indices) {
            displayedDirections[index] += (directions[index] - displayedDirections[index]) * blend
        }

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        val centerX = width / 2f
        val centerY = height / 2f
        val radius = min(width, height) * 0.19f
        arcBounds.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
        val segmentSpan = 90f - segmentGapDegrees
        for (index in segmentCenters.indices) {
            val center = segmentCenters[index]
            canvas.drawArc(arcBounds, center - segmentSpan / 2, segmentSpan, false, trackPaint)
            val sweep = segmentSpan * displayedDirections[index].coerceIn(0f, 1f)
            if (sweep > 0f) {
                canvas.drawArc(arcBounds, center - sweep / 2, sweep, false, arcPaint)
            }
        }
        val percent = "${(displayedProgress * 100).toInt()}%"
        percentPaint.textSize = min(30f * density, radius * 0.62f)
        canvas.drawText(percent, centerX, centerY + percentPaint.textSize / 3f, percentPaint)

        // A completed sweep (a genuinely covered one reports exactly 1)
        // gets a brief expanding-ring flourish while the frames persist.
        if (progress >= 1f && flourishStartMs == 0L && displayedProgress > 0.995f) {
            flourishStartMs = now
        }
        var flourishing = false
        if (animate && flourishStartMs != 0L) {
            val phase = ((now - flourishStartMs).toFloat() / FLOURISH_DURATION_MS).coerceIn(0f, 1f)
            if (phase < 1f) {
                flourishing = true
                val ease = 1f - (1f - phase) * (1f - phase)
                flourishPaint.alpha = (140 * (1f - phase)).toInt()
                canvas.drawCircle(centerX, centerY, radius + 16f * density * ease, flourishPaint)
            }
        }

        val settling = abs(progress - displayedProgress) > SETTLE_EPSILON ||
            displayedDirections.indices.any { abs(directions[it] - displayedDirections[it]) > SETTLE_EPSILON }
        if (settling || flourishing) postInvalidateOnAnimation()
    }
}
