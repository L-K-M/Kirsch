package ch.lkmc.kirsch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

/** The deliverable, separate from the unrectified image used to edit print corners. */
class ScanPreviewView(context: Context) : View(context) {
    var onZoomChanged: ((Float) -> Unit)? = null

    private companion object {
        const val ZOOM_IN_FACTOR = 2f
        const val ZOOM_OUT_FACTOR = 0.5f
        const val PAN_FRACTION = 0.25f
    }

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val destination = RectF()
    private val viewport = PreviewViewport()
    private var bitmap: Bitmap? = null
    private var resetOnNextLayout = true
    private var lastNotifiedZoomTenth = -1
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            viewport.zoomBy(detector.scaleFactor, detector.focusX, detector.focusY)
            publishViewport()
            return true
        }
    })
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onDoubleTap(event: MotionEvent): Boolean {
            toggleZoom(event.x, event.y)
            return true
        }

        override fun onScroll(first: MotionEvent?, current: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (viewport.zoom <= 1f || scaleDetector.isInProgress) return false
            viewport.panBy(-distanceX, -distanceY)
            invalidate()
            return true
        }
    })

    init {
        setBackgroundColor(0xFF000000.toInt())
        contentDescription = context.getString(R.string.scan_preview_description)
        stateDescription = context.getString(R.string.scan_preview_state_fit)
        isClickable = true
        isFocusable = true
        minimumHeight = (280 * resources.displayMetrics.density).toInt()
    }

    fun setImage(value: Bitmap) {
        bitmap?.takeIf { it !== value }?.recycle()
        bitmap = value
        resetOnNextLayout = true
        lastNotifiedZoomTenth = -1
        configureViewport()
        publishViewport()
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val image = bitmap
        val preferredHeight = if (image == null) minimumHeight else {
            (width * image.height.toFloat() / image.width).toInt()
                .coerceIn(minimumHeight, context.dp((resources.configuration.screenHeightDp * 0.44f).toInt()).coerceAtLeast(minimumHeight))
        }
        setMeasuredDimension(width, resolveSize(preferredHeight, heightMeasureSpec))
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (bitmap == null) return
        configureViewport()
        publishViewport()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        val bounds = viewport.bounds
        destination.set(bounds.left, bounds.top, bounds.right, bounds.bottom)
        canvas.drawBitmap(image, null, destination, imagePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        val inspecting = viewport.zoom > 1f || scaleDetector.isInProgress || event.pointerCount > 1
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(inspecting)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (bitmap == null) return
        if (viewport.canZoomIn) {
            info.addAction(action(R.id.accessibility_zoom_in, R.string.preview_action_zoom_in))
        }
        if (viewport.canZoomOut) {
            info.addAction(action(R.id.accessibility_zoom_out, R.string.preview_action_zoom_out))
        }
        if (viewport.isZoomed) {
            info.addAction(action(R.id.accessibility_reset_zoom, R.string.preview_action_reset_zoom))
            if (viewport.canPanLeft) info.addAction(action(R.id.accessibility_pan_left, R.string.preview_action_pan_left))
            if (viewport.canPanRight) info.addAction(action(R.id.accessibility_pan_right, R.string.preview_action_pan_right))
            if (viewport.canPanUp) info.addAction(action(R.id.accessibility_pan_up, R.string.preview_action_pan_up))
            if (viewport.canPanDown) info.addAction(action(R.id.accessibility_pan_down, R.string.preview_action_pan_down))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (super.performAccessibilityAction(action, arguments)) return true
        if (bitmap == null) return false
        return when (action) {
            R.id.accessibility_zoom_in -> {
                if (!viewport.canZoomIn) return false
                viewport.zoomBy(ZOOM_IN_FACTOR, width / 2f, height / 2f)
                publishViewport(zoomStateText())
                true
            }
            R.id.accessibility_zoom_out -> {
                if (!viewport.canZoomOut) return false
                viewport.zoomBy(ZOOM_OUT_FACTOR, width / 2f, height / 2f)
                publishViewport(zoomStateText())
                true
            }
            R.id.accessibility_reset_zoom -> {
                if (!viewport.isZoomed) return false
                viewport.reset()
                publishViewport(zoomStateText())
                true
            }
            R.id.accessibility_pan_left ->
                panForAccessibility(width * PAN_FRACTION, 0f, R.string.preview_panned_left)
            R.id.accessibility_pan_right ->
                panForAccessibility(-width * PAN_FRACTION, 0f, R.string.preview_panned_right)
            R.id.accessibility_pan_up ->
                panForAccessibility(0f, height * PAN_FRACTION, R.string.preview_panned_up)
            R.id.accessibility_pan_down ->
                panForAccessibility(0f, -height * PAN_FRACTION, R.string.preview_panned_down)
            else -> false
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (bitmap != null) toggleZoom(width / 2f, height / 2f)
        return true
    }

    fun releaseImage() {
        bitmap?.recycle()
        bitmap = null
        resetOnNextLayout = true
    }

    private fun action(id: Int, label: Int) =
        AccessibilityNodeInfo.AccessibilityAction(id, context.getString(label))

    private fun panForAccessibility(dx: Float, dy: Float, message: Int): Boolean {
        if (!viewport.isZoomed) return false
        val before = viewport.bounds
        viewport.panBy(dx, dy)
        val after = viewport.bounds
        if (before.left == after.left && before.top == after.top) return false
        publishViewport(context.getString(message))
        return true
    }

    private fun toggleZoom(x: Float, y: Float) {
        if (viewport.zoom > 1f) viewport.reset() else viewport.zoomBy(ZOOM_IN_FACTOR, x, y)
        publishViewport(zoomStateText())
    }

    private fun configureViewport() {
        val image = bitmap ?: return
        if (width <= 0 || height <= 0) return
        if (resetOnNextLayout || !viewport.isConfigured) {
            viewport.configure(image.width.toFloat(), image.height.toFloat(), width.toFloat(), height.toFloat())
            resetOnNextLayout = false
        } else {
            viewport.resize(width.toFloat(), height.toFloat())
        }
    }

    private fun zoomStateText(): String {
        val tenth = (viewport.zoom * 10f).roundToInt()
        return if (tenth > 10) {
            context.getString(R.string.scan_preview_zoom_state, tenth / 10f)
        } else {
            context.getString(R.string.scan_preview_state_fit)
        }
    }

    private fun publishViewport(announcement: CharSequence? = null) {
        invalidate()
        val tenth = (viewport.zoom * 10f).roundToInt()
        if (tenth != lastNotifiedZoomTenth) {
            lastNotifiedZoomTenth = tenth
            onZoomChanged?.invoke(tenth / 10f)
        }
        stateDescription = zoomStateText()
        if (announcement != null) announceForAccessibility(announcement)
    }
}
