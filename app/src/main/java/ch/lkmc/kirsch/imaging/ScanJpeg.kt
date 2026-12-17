package ch.lkmc.kirsch.imaging

import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs

/** Avoid a second reduction in chroma resolution after YUV conversion and perspective warping. */
internal fun scanJpegOptions() = MatOfInt(
    Imgcodecs.IMWRITE_JPEG_QUALITY, 96,
    Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR, Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR_444,
)
