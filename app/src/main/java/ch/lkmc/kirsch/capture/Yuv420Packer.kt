package ch.lkmc.kirsch.capture

import android.graphics.Rect
import android.media.Image
import java.nio.ByteBuffer

object Yuv420Packer {
    data class Packed(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val sourcePlanes: List<PlaneLayout>,
        val crop: Rect,
    )

    data class PlaneLayout(
        val rowStride: Int,
        val pixelStride: Int,
        val bufferRemaining: Int,
    )

    fun pack(image: Image): Packed {
        require(image.format == android.graphics.ImageFormat.YUV_420_888)
        require(image.planes.size == 3)
        val crop = Rect(image.cropRect)
        val width = crop.width()
        val height = crop.height()
        requireEvenI420Crop(crop.left, crop.top, width, height)
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val layouts = image.planes.map {
            PlaneLayout(it.rowStride, it.pixelStride, it.buffer.remaining())
        }
        val ySize = width * height
        val chromaSize = chromaWidth * chromaHeight
        val bytes = ByteArray(ySize + 2 * chromaSize)
        copyPlaneInto(
            image.planes[0].buffer,
            image.planes[0].rowStride,
            image.planes[0].pixelStride,
            width,
            height,
            crop.left,
            crop.top,
            bytes,
            0,
        )
        copyPlaneInto(
            image.planes[1].buffer,
            image.planes[1].rowStride,
            image.planes[1].pixelStride,
            chromaWidth,
            chromaHeight,
            crop.left / 2,
            crop.top / 2,
            bytes,
            ySize,
        )
        copyPlaneInto(
            image.planes[2].buffer,
            image.planes[2].rowStride,
            image.planes[2].pixelStride,
            chromaWidth,
            chromaHeight,
            crop.left / 2,
            crop.top / 2,
            bytes,
            ySize + chromaSize,
        )
        return Packed(bytes, width, height, layouts, crop)
    }

    fun requireEvenI420Crop(left: Int, top: Int, width: Int, height: Int) {
        require(left % 2 == 0 && top % 2 == 0 && width % 2 == 0 && height % 2 == 0) {
            "canonical I420 requires an even crop origin and dimensions"
        }
    }

    /**
     * Extracts a [width] x [height] region at ([startX], [startY]) from a
     * strided camera plane into tightly packed bytes.
     *
     * A 12 MP frame is about 18 MB across its three planes, and a sweep
     * persists up to twenty-two of them while the camera is still streaming
     * and reader buffers are scarce. A per-sample `get(index)` walk therefore
     * costs roughly eighteen million bounds-checked reads per frame on the
     * capture IO path. When a row is contiguous — `pixelStride == 1`, which
     * holds for luma on every device and for chroma on planar ones — the whole
     * row is taken in one bulk transfer instead. The interleaved path is
     * unchanged; NV12/NV21 chroma still needs a sample walk.
     */
    fun copyPlane(
        source: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        startX: Int = 0,
        startY: Int = 0,
    ): ByteArray {
        val output = ByteArray(width * height)
        copyPlaneInto(source, rowStride, pixelStride, width, height, startX, startY, output, 0)
        return output
    }

    /**
     * Copies a packed plane into a shared destination buffer so an I420 frame
     * can be written with one allocation instead of a Y + U + V concatenation.
     */
    internal fun copyPlaneInto(
        source: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        startX: Int,
        startY: Int,
        destination: ByteArray,
        destinationOffset: Int,
    ) {
        require(rowStride > 0 && pixelStride > 0)
        require(width > 0 && height > 0)
        require(startX >= 0 && startY >= 0)
        require(destinationOffset >= 0 && destinationOffset <= destination.size - width * height) {
            "destination buffer is too small for plane dimensions"
        }
        val buffer = source.duplicate()
        val base = buffer.position()
        val limit = buffer.limit()
        val contiguous = pixelStride == 1
        var outputIndex = destinationOffset
        for (row in 0 until height) {
            val rowStart = base + (startY + row) * rowStride + startX * pixelStride
            if (contiguous) {
                // The last sample of the row must be readable, same bound the
                // per-sample path enforces.
                require(rowStart >= 0 && rowStart + width - 1 < limit) {
                    "plane buffer is too small for declared strides and crop"
                }
                buffer.position(rowStart)
                buffer.get(destination, outputIndex, width)
                outputIndex += width
            } else {
                // Indices along a row only increase, so checking the last one
                // covers the whole row here too.
                val lastIndex = rowStart + (width - 1) * pixelStride
                require(rowStart >= 0 && lastIndex < limit) {
                    "plane buffer is too small for declared strides and crop"
                }
                for (column in 0 until width) {
                    destination[outputIndex++] = buffer.get(rowStart + column * pixelStride)
                }
            }
        }
    }
}
