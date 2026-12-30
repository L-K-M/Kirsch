package ch.lkmc.kirsch

/** Bounds and gestures for inspecting a scan without stretching or losing it off screen. */
internal class PreviewViewport {
    data class Bounds(val left: Float, val top: Float, val width: Float, val height: Float) {
        val right: Float get() = left + width
        val bottom: Float get() = top + height
    }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 8f
        private const val EPSILON = 0.0001f
    }

    var zoom = MIN_ZOOM
        private set
    private var imageWidth = 0f
    private var imageHeight = 0f
    private var fittedWidth = 0f
    private var fittedHeight = 0f
    private var viewWidth = 0f
    private var viewHeight = 0f
    private var offsetX = 0f
    private var offsetY = 0f
    private var configured = false

    val isConfigured: Boolean get() = configured
    val isZoomed: Boolean get() = zoom > MIN_ZOOM + EPSILON
    val canZoomIn: Boolean get() = zoom < MAX_ZOOM - EPSILON
    val canZoomOut: Boolean get() = zoom > MIN_ZOOM + EPSILON
    val canPanLeft: Boolean get() = configured && offsetX < horizontalLimit() - EPSILON
    val canPanRight: Boolean get() = configured && offsetX > -horizontalLimit() + EPSILON
    val canPanUp: Boolean get() = configured && offsetY < verticalLimit() - EPSILON
    val canPanDown: Boolean get() = configured && offsetY > -verticalLimit() + EPSILON

    val bounds: Bounds
        get() {
            val width = fittedWidth * zoom
            val height = fittedHeight * zoom
            return Bounds((viewWidth - width) / 2f + offsetX, (viewHeight - height) / 2f + offsetY, width, height)
        }

    fun configure(imageWidth: Float, imageHeight: Float, width: Float, height: Float) {
        require(listOf(imageWidth, imageHeight, width, height).all { it.isFinite() && it > 0f })
        this.imageWidth = imageWidth
        this.imageHeight = imageHeight
        viewWidth = width
        viewHeight = height
        val fit = minOf(width / imageWidth, height / imageHeight)
        fittedWidth = imageWidth * fit
        fittedHeight = imageHeight * fit
        configured = true
        reset()
    }

    /**
     * Keeps the same image point centred and the same zoom when the view
     * changes size. New images call [configure] so they still start fitted.
     */
    fun resize(width: Float, height: Float) {
        require(width.isFinite() && height.isFinite() && width > 0f && height > 0f)
        require(configured) { "Preview viewport is not configured" }
        val previous = bounds
        val centreX = if (previous.width > 0f) (viewWidth / 2f - previous.left) / previous.width else 0.5f
        val centreY = if (previous.height > 0f) (viewHeight / 2f - previous.top) / previous.height else 0.5f
        viewWidth = width
        viewHeight = height
        val fit = minOf(width / imageWidth, height / imageHeight)
        fittedWidth = imageWidth * fit
        fittedHeight = imageHeight * fit
        offsetX = (0.5f - centreX) * fittedWidth * zoom
        offsetY = (0.5f - centreY) * fittedHeight * zoom
        constrainOffsets()
    }

    fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        if (!factor.isFinite() || factor <= 0f || !focusX.isFinite() || !focusY.isFinite()) return
        val nextZoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val ratio = nextZoom / zoom
        val anchorX = focusX - viewWidth / 2f
        val anchorY = focusY - viewHeight / 2f
        offsetX = anchorX + (offsetX - anchorX) * ratio
        offsetY = anchorY + (offsetY - anchorY) * ratio
        zoom = nextZoom
        constrainOffsets()
    }

    fun panBy(dx: Float, dy: Float) {
        if (!dx.isFinite() || !dy.isFinite()) return
        offsetX += dx
        offsetY += dy
        constrainOffsets()
    }

    fun reset() {
        zoom = MIN_ZOOM
        offsetX = 0f
        offsetY = 0f
    }

    private fun horizontalLimit() = ((fittedWidth * zoom - viewWidth) / 2f).coerceAtLeast(0f)

    private fun verticalLimit() = ((fittedHeight * zoom - viewHeight) / 2f).coerceAtLeast(0f)

    private fun constrainOffsets() {
        val horizontalLimit = horizontalLimit()
        val verticalLimit = verticalLimit()
        offsetX = offsetX.coerceIn(-horizontalLimit, horizontalLimit)
        offsetY = offsetY.coerceIn(-verticalLimit, verticalLimit)
    }
}
