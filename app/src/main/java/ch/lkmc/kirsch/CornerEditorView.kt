package ch.lkmc.kirsch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.hypot
import org.opencv.core.Point

class CornerEditorView(context: Context) : View(context) {
    var onCornersChanged: (() -> Unit)? = null

    private companion object {
        const val GRAB_RADIUS_DP = 48f
        const val LOUPE_CLEARANCE_DP = 96
    }

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 3
    }
    // Contrast against arbitrary photo content comes from a dark halo drawn
    // under each white mark instead of Paint.setShadowLayer: shadow layers on
    // shapes force the whole view into a software layer, which would make
    // every drag frame rasterize the full bitmap on the UI thread.
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3000000.toInt()
        style = Paint.Style.FILL
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.FILL
    }
    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.gold)
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.5f
    }
    private val reticleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 3.5f
    }
    // A solid ring reads heavier than the soft 3dp shadow blur it replaces;
    // 2dp keeps comparable contrast against busy content without bulk.
    private val handleHaloWidth = resources.displayMetrics.density * 2f
    // Allocated once: onDraw runs on every drag frame.
    private val reticlePaints = arrayOf(reticleHaloPaint, reticlePaint)
    private val reticleDirections = arrayOf(1f to 0f, -1f to 0f, 0f to 1f, 0f to -1f)
    private var bitmap: Bitmap? = null
    // Stored corners always refer to the original working image. Draw and
    // drag in the same orientation as the finished scan, without resampling it.
    private val imageToView = Matrix()
    private val viewToImage = Matrix()
    private var quarterTurns = 0
    private val gutter = context.dp(16)
    private val destination = RectF()
    private var activeCorner = -1
    private var selectedCorner = 0
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var grabOffsetX = 0f
    private var grabOffsetY = 0f
    private var magnifier: android.widget.Magnifier? = null
    private var magnifierPending = false
    private var touchX = 0f
    private var touchY = 0f
    private val windowFrame = Rect()
    private val screenLocation = IntArray(2)
    private var points = mutableListOf(
        Point(0.04, 0.04),
        Point(0.96, 0.04),
        Point(0.96, 0.96),
        Point(0.04, 0.96),
    )

    init {
        contentDescription = context.getString(R.string.corner_editor_description)
        minimumHeight = (280 * resources.displayMetrics.density).toInt()
        isFocusable = true
        isFocusableInTouchMode = true
        updateStateDescription()
    }

    fun setImage(value: Bitmap, rotation: Int) {
        quarterTurns = rotation.mod(4)
        bitmap?.takeIf { it !== value }?.recycle()
        bitmap = value
        updateStateDescription()
        requestLayout()
        invalidate()
    }

    fun setNormalizedPoints(value: List<Point>) {
        if (value.size == 4) {
            points = value.map { Point(it.x, it.y) }.toMutableList()
            selectedCorner = selectedCorner.coerceIn(points.indices)
            updateStateDescription()
        }
        invalidate()
    }

    fun normalizedPoints(): List<Point> = points.map { Point(it.x, it.y) }

    fun releaseImage() {
        magnifier?.dismiss()
        bitmap?.recycle()
        bitmap = null
        destination.setEmpty()
        activeCorner = -1
        activePointerId = MotionEvent.INVALID_POINTER_ID
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val source = bitmap
        val desiredHeight = if (source == null || source.width == 0) {
            minimumHeight
        } else {
            val ratio = source.height.toFloat() / source.width
            val aspect = if (quarterTurns % 2 == 0) ratio else 1 / ratio
            val ideal = ((width - 2 * gutter) * aspect).toInt() + 2 * gutter
            val limit = context.dp(resources.configuration.screenHeightDp * 2 / 3)
            ideal.coerceIn(minimumHeight, limit.coerceAtLeast(minimumHeight))
        }
        setMeasuredDimension(width, resolveSize(desiredHeight, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val source = bitmap ?: return
        val swapped = quarterTurns % 2 != 0
        val availableWidth = (if (swapped) height else width) - 2 * gutter
        val availableHeight = (if (swapped) width else height) - 2 * gutter
        val scale = minOf(availableWidth.toFloat() / source.width, availableHeight.toFloat() / source.height)
        if (scale <= 0) return
        val w = source.width * scale
        val h = source.height * scale
        destination.set(0f, 0f, w, h)
        imageToView.setTranslate(-w / 2f, -h / 2f)
        imageToView.postRotate(quarterTurns * 90f)
        imageToView.postTranslate(width / 2f, height / 2f)
        imageToView.invert(viewToImage)
        canvas.save()
        canvas.concat(imageToView)
        canvas.drawBitmap(source, null, destination, imagePaint)
        canvas.restore()
        val displayPoints = points.map(::displayPoint)
        displayPoints.indices.forEach { index ->
            val first = displayPoints[index]
            val second = displayPoints[(index + 1) % displayPoints.size]
            canvas.drawLine(first.first, first.second, second.first, second.second, edgePaint)
        }
        val radius = 12 * resources.displayMetrics.density
        val selectedRadius = 4 * resources.displayMetrics.density
        val focusRadius = radius + handleHaloWidth + resources.displayMetrics.density * 2
        val showSelection = isFocused || isAccessibilityFocused
        displayPoints.forEachIndexed { index, point ->
            if (index == activeCorner) {
                // While dragging, the pixels at the corner must stay visible
                // both on screen and inside the Magnifier (which snapshots
                // this view's rendering): draw an open reticle, not a disc.
                for (paint in reticlePaints) {
                    canvas.drawCircle(point.first, point.second, radius, paint)
                    for ((dx, dy) in reticleDirections) {
                        canvas.drawLine(
                            point.first + dx * radius * 0.45f,
                            point.second + dy * radius * 0.45f,
                            point.first + dx * radius * 0.95f,
                            point.second + dy * radius * 0.95f,
                            paint,
                        )
                    }
                }
            } else {
                canvas.drawCircle(point.first, point.second, radius + handleHaloWidth, handleHaloPaint)
                canvas.drawCircle(point.first, point.second, radius, handlePaint)
                if (isEnabled && index == selectedCorner) {
                    if (isFocused) {
                        canvas.drawCircle(point.first, point.second, focusRadius, focusRingPaint)
                    }
                    if (showSelection) {
                        canvas.drawCircle(point.first, point.second, selectedRadius, selectedPaint)
                    }
                }
            }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        if (!enabled) {
            // A mid-drag disable would otherwise swallow ACTION_UP and leave
            // the magnifier frozen on screen.
            activeCorner = -1
            activePointerId = MotionEvent.INVALID_POINTER_ID
            magnifier?.dismiss()
            invalidate()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isEnabled || bitmap == null) return super.onKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                moveSelected(-CornerAdjustment.STEP, 0.0)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveSelected(CornerAdjustment.STEP, 0.0)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                moveSelected(0.0, -CornerAdjustment.STEP)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                moveSelected(0.0, CornerAdjustment.STEP)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> {
                selectCorner(CornerAdjustment.cycle(selectedCorner, points.size, forward = true))
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (!isEnabled || bitmap == null) return
        info.addAction(action(R.id.corner_edit_next, R.string.corner_action_next))
        info.addAction(action(R.id.corner_edit_previous, R.string.corner_action_previous))
        info.addAction(action(R.id.corner_edit_left, R.string.corner_action_left))
        info.addAction(action(R.id.corner_edit_right, R.string.corner_action_right))
        info.addAction(action(R.id.corner_edit_up, R.string.corner_action_up))
        info.addAction(action(R.id.corner_edit_down, R.string.corner_action_down))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (super.performAccessibilityAction(action, arguments)) {
            invalidate()
            return true
        }
        if (!isEnabled || bitmap == null) return false
        return when (action) {
            R.id.corner_edit_next -> {
                selectCorner(CornerAdjustment.cycle(selectedCorner, points.size, forward = true))
                true
            }
            R.id.corner_edit_previous -> {
                selectCorner(CornerAdjustment.cycle(selectedCorner, points.size, forward = false))
                true
            }
            R.id.corner_edit_left -> {
                moveSelected(-CornerAdjustment.STEP, 0.0)
                true
            }
            R.id.corner_edit_right -> {
                moveSelected(CornerAdjustment.STEP, 0.0)
                true
            }
            R.id.corner_edit_up -> {
                moveSelected(0.0, -CornerAdjustment.STEP)
                true
            }
            R.id.corner_edit_down -> {
                moveSelected(0.0, CornerAdjustment.STEP)
                true
            }
            else -> false
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || bitmap == null) return false
        if (destination.isEmpty) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val nearest = points.indices.minBy { index ->
                    val point = displayPoint(points[index])
                    hypot((event.x - point.first).toDouble(), (event.y - point.second).toDouble())
                }
                val handle = displayPoint(points[nearest])
                val distance = hypot(
                    (event.x - handle.first).toDouble(),
                    (event.y - handle.second).toDouble(),
                )
                // Only a touch near a handle grabs it — a stray tap must not
                // teleport a corner across the image.
                if (distance > GRAB_RADIUS_DP * resources.displayMetrics.density) return false
                activeCorner = nearest
                selectedCorner = nearest
                activePointerId = event.getPointerId(0)
                // Drag preserves the initial finger-to-handle offset so the
                // corner is not buried under the fingertip.
                grabOffsetX = handle.first - event.x
                grabOffsetY = handle.second - event.y
                parent.requestDisallowInterceptTouchEvent(true)
                updateCorner(event.x, event.y)
                scheduleMagnifier(event.x, event.y)
                updateStateDescription()
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> return true
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointerId) finishDrag()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return true
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return true
                val x = event.getX(index)
                val y = event.getY(index)
                updateCorner(x, y)
                scheduleMagnifier(x, y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) updateCorner(event.getX(index), event.getY(index))
                finishDrag()
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                finishDrag()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun action(id: Int, label: Int) =
        AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label))

    private fun selectCorner(index: Int) {
        selectedCorner = index.coerceIn(points.indices)
        invalidate()
        announceCorner()
    }

    private fun moveSelected(screenDx: Double, screenDy: Double): Boolean {
        if (selectedCorner !in points.indices) return false
        val current = points[selectedCorner]
        val (imageDx, imageDy) = CornerAdjustment.screenDeltaToImage(screenDx, screenDy, quarterTurns)
        val (nextX, nextY) = CornerAdjustment.nudge(current.x, current.y, imageDx, imageDy)
        if (current.x == nextX && current.y == nextY) {
            announceCorner()
            return false
        }
        points[selectedCorner] = Point(nextX, nextY)
        onCornersChanged?.invoke()
        invalidate()
        announceCorner()
        return true
    }

    private fun announceCorner() {
        updateStateDescription()
        announceForAccessibility(cornerStateText())
    }

    private fun updateStateDescription() {
        stateDescription = cornerStateText()
    }

    private fun cornerStateText(): String {
        val index = selectedCorner.coerceIn(points.indices)
        val point = points[index]
        val (across, down) = CornerAdjustment.displayed(point.x, point.y, quarterTurns)
        return context.getString(
            R.string.corner_position,
            index + 1,
            CornerAdjustment.percent(across),
            CornerAdjustment.percent(down),
        )
    }

    private fun finishDrag() {
        activeCorner = -1
        activePointerId = MotionEvent.INVALID_POINTER_ID
        magnifier?.dismiss()
        invalidate()
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun scheduleMagnifier(x: Float, y: Float) {
        touchX = x
        touchY = y
        if (magnifierPending) return
        // Magnifier copies the last committed window pixels. Wait until
        // the open reticle has replaced the solid handle under the thumb.
        magnifierPending = true
        invalidate()
        val show = Runnable {
            magnifierPending = false
            if (isAttachedToWindow && activeCorner in points.indices) showMagnifier()
        }
        if (isHardwareAccelerated) viewTreeObserver.registerFrameCommitCallback(show) else post(show)
    }

    private fun showMagnifier() {
        val loupe = magnifier ?: android.widget.Magnifier.Builder(this)
            .setSize(context.dp(132), context.dp(80))
            .setInitialZoom(2.5f)
            .build()
            .also { magnifier = it }
        val handle = displayPoint(points[activeCorner])
        // Offset the window from the actual touch (which can be up to a
        // grab radius from the handle). Keep sampling the exact corner.
        getWindowVisibleDisplayFrame(windowFrame)
        getLocationOnScreen(screenLocation)
        val clearance = context.dp(LOUPE_CLEARANCE_DP).toFloat()
        val (windowX, windowY) = LoupePlacement.center(
            touchX = touchX,
            touchY = touchY,
            visibleLeft = (windowFrame.left - screenLocation[0]).toFloat(),
            visibleTop = (windowFrame.top - screenLocation[1]).toFloat(),
            visibleRight = (windowFrame.right - screenLocation[0]).toFloat(),
            visibleBottom = (windowFrame.bottom - screenLocation[1]).toFloat(),
            width = loupe.width.toFloat(),
            height = loupe.height.toFloat(),
            clearance = clearance,
        )
        loupe.show(handle.first, handle.second, windowX, windowY)
    }

    private fun updateCorner(x: Float, y: Float) {
        if (activeCorner !in points.indices) return
        val source = floatArrayOf(x + grabOffsetX, y + grabOffsetY)
        viewToImage.mapPoints(source)
        val updated = Point(
            (source[0] / destination.width()).toDouble().coerceIn(0.0, 1.0),
            (source[1] / destination.height()).toDouble().coerceIn(0.0, 1.0),
        )
        val previous = points[activeCorner]
        if (previous.x == updated.x && previous.y == updated.y) return
        points[activeCorner] = updated
        onCornersChanged?.invoke()
        updateStateDescription()
        invalidate()
    }

    private fun displayPoint(point: Point): Pair<Float, Float> {
        val coords = floatArrayOf(destination.width() * point.x.toFloat(), destination.height() * point.y.toFloat())
        imageToView.mapPoints(coords)
        return coords[0] to coords[1]
    }
}
