package com.aksonocr.scan.data.recognition

import android.graphics.Bitmap
import java.util.Locale
import kotlin.math.ceil

/**
 * Converts one cropped text line into the NCHW `FloatArray` that `rec.onnx` expects.
 *
 * Mirrors the reference pre-processing of AksonOCR-Lite (`aksonocr_lite/rec.py`):
 * * the recognizer has a **fixed height of 48 px** and a **dynamic width**
 * * width is proportional to the crop (`H * w / h`), so the aspect ratio is preserved
 * * the width is rounded up to a multiple of 16 (`bucket`) for a cheaper ONNX shape cache
 * * the extra columns are zero padded and later skipped during CTC decoding
 * * width is capped at 1600 px, the value the reference app uses
 * * values are scaled to `[-1, 1]` with `(v / 255 - 0.5) / 0.5`
 * * channel order is **BGR** (the reference feeds OpenCV BGR buffers)
 *
 * The pixel arithmetic lives in [prepareFromPixels], which takes a plain `IntArray` and no
 * Android type at all: that is what makes the highest-risk part of the recognizer testable on
 * the JVM (`LinePreprocessorTest`) instead of only on a phone.
 */
class LinePreprocessor(
    val inputHeight: Int = DEFAULT_INPUT_HEIGHT,
    val channels: Int = DEFAULT_CHANNELS,
    val maxInputWidth: Int = DEFAULT_MAX_INPUT_WIDTH,
    val minInputWidth: Int = DEFAULT_MIN_INPUT_WIDTH,
    val widthBucket: Int = DEFAULT_WIDTH_BUCKET,
    val channelOrder: ChannelOrder = ChannelOrder.BGR,
    /**
     * Width of a model exported with a static input width (e.g. 320). When set, the tensor is
     * always exactly this wide and the actual pixels are left aligned + zero padded.
     * `null` means the width is dynamic and bucket rounded, like the reference implementation.
     */
    val fixedTensorWidth: Int? = null,
    private val mean: Float = 0.5f,
    private val std: Float = 0.5f,
) {

    enum class ChannelOrder { BGR, RGB }

    init {
        require(widthBucket > 0) { "widthBucket ต้องมากกว่า 0" }
        require(maxInputWidth >= minInputWidth) { "maxInputWidth ต้องไม่น้อยกว่า minInputWidth" }
        require(channels == 1 || channels >= 3) { "channels ต้องเป็น 1 หรือ 3 ขึ้นไป (ได้ $channels)" }
        require(fixedTensorWidth == null || fixedTensorWidth >= minInputWidth) {
            "fixedTensorWidth ต้องไม่น้อยกว่า minInputWidth"
        }
    }

    /**
     * @param data NCHW float tensor data, size = channels * height * tensorWidth.
     * @param tensorWidth width actually fed to the model (bucket rounded).
     * @param validWidth width that carries real pixels; the rest is padding.
     */
    data class Prepared(
        val data: FloatArray,
        val height: Int,
        val channels: Int,
        val tensorWidth: Int,
        val validWidth: Int,
    )

    fun prepare(bitmap: Bitmap): Prepared {
        require(bitmap.width > 0 && bitmap.height > 0) { "bitmap ว่าง" }

        val naturalWidth = naturalWidthFor(bitmap.width, bitmap.height)
        val scaled = if (bitmap.width == naturalWidth && bitmap.height == inputHeight) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, naturalWidth, inputHeight, true)
        }

        try {
            val pixels = IntArray(naturalWidth * inputHeight)
            scaled.getPixels(pixels, 0, naturalWidth, 0, 0, naturalWidth, inputHeight)
            return prepareFromPixels(pixels, naturalWidth)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** Width that keeps the aspect ratio at [inputHeight], clamped to the configured limits. */
    fun naturalWidthFor(sourceWidth: Int, sourceHeight: Int): Int {
        require(sourceWidth > 0 && sourceHeight > 0) { "ขนาดภาพต้องมากกว่า 0" }
        val limit = fixedTensorWidth ?: maxInputWidth
        return ceil(inputHeight.toDouble() * sourceWidth / sourceHeight)
            .toInt()
            .coerceIn(minInputWidth, limit)
    }

    /** Width actually fed to the model: the fixed width, or the natural width rounded up. */
    fun tensorWidthFor(naturalWidth: Int): Int {
        val fixedWidth = fixedTensorWidth
        if (fixedWidth != null) return fixedWidth
        val bucketWidth = ceil(naturalWidth.toDouble() / widthBucket).toInt() * widthBucket
        return bucketWidth.coerceIn(minInputWidth, maxInputWidth)
    }

    /**
     * Pure pixel math: ARGB pixels (one row-major array of [sourceWidth] x [inputHeight])
     * -> normalised NCHW tensor data with the configured channel order.
     *
     * @param sourceWidth the width that actually carries pixels ([Prepared.validWidth]).
     */
    fun prepareFromPixels(pixels: IntArray, sourceWidth: Int): Prepared {
        require(sourceWidth >= minInputWidth) { "ความกว้างต้องไม่น้อยกว่า $minInputWidth (ได้ $sourceWidth)" }
        require(pixels.size >= sourceWidth * inputHeight) {
            "pixels สั้นเกินไป: ${pixels.size} < ${sourceWidth * inputHeight}"
        }

        val tensorWidth = tensorWidthFor(sourceWidth)
        val planeSize = inputHeight * tensorWidth
        val data = FloatArray(channels * planeSize)

        for (y in 0 until inputHeight) {
            val rowOffset = y * sourceWidth
            val planeOffset = y * tensorWidth
            for (x in 0 until sourceWidth) {
                val pixel = pixels[rowOffset + x]
                val red = (pixel shr 16) and 0xFF
                val green = (pixel shr 8) and 0xFF
                val blue = pixel and 0xFF

                if (channels >= 3) {
                    val first: Int
                    val third: Int
                    if (channelOrder == ChannelOrder.BGR) {
                        first = blue
                        third = red
                    } else {
                        first = red
                        third = blue
                    }
                    data[planeOffset + x] = normalize(first.toFloat())
                    data[planeSize + planeOffset + x] = normalize(green.toFloat())
                    data[2 * planeSize + planeOffset + x] = normalize(third.toFloat())
                } else {
                    // Luminance (ITU-R BT.601) for single channel models.
                    val gray = 0.299f * red + 0.587f * green + 0.114f * blue
                    data[planeOffset + x] = normalize(gray)
                }
            }
        }

        return Prepared(
            data = data,
            height = inputHeight,
            channels = channels,
            tensorWidth = tensorWidth,
            validWidth = sourceWidth,
        )
    }

    private fun normalize(value: Float): Float = (value / 255f - mean) / std

    override fun toString(): String = String.format(
        Locale.US,
        "LinePreprocessor(h=%d, c=%d, bucket=%d, maxW=%d, fixedW=%s, order=%s)",
        inputHeight,
        channels,
        widthBucket,
        maxInputWidth,
        fixedTensorWidth?.toString() ?: "dynamic",
        channelOrder,
    )

    companion object {
        const val DEFAULT_INPUT_HEIGHT = 48
        const val DEFAULT_CHANNELS = 3

        /**
         * The reference app feeds at most 1600 px wide lines (OpenJot `AksonLocalOcr.kt`);
         * wider only costs time and re-introduces padding that must be skipped later.
         */
        const val DEFAULT_MAX_INPUT_WIDTH = 1600
        const val DEFAULT_MIN_INPUT_WIDTH = 8
        const val DEFAULT_WIDTH_BUCKET = 16
    }
}
