package com.aksonocr.scan.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.util.Log
import androidx.camera.core.ImageProxy

/**
 * Conversions from CameraX [ImageProxy] to [Bitmap].
 *
 * The analysis stream is configured with `OUTPUT_IMAGE_FORMAT_RGBA_8888`, which avoids a
 * slow YUV -> RGB conversion on the CPU. Still captures arrive as JPEG.
 */
object ImageProxyConverter {

    private const val TAG = "ImageProxyConverter"

    /**
     * Converts an RGBA_8888 analysis frame. Returns null instead of throwing so a single
     * bad frame can never crash the analyzer.
     */
    fun toRgbaBitmap(image: ImageProxy): Bitmap? {
        var allocated: Bitmap? = null
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride.coerceAtLeast(1)
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            if (rowPadding < 0) return null

            val paddedWidth = image.width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            allocated = padded
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)

            if (paddedWidth == image.width) {
                padded
            } else {
                val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                padded.recycle()
                allocated = cropped
                cropped
            }
        } catch (error: Throwable) {
            // Never leak the intermediate frame on a malformed plane.
            BitmapUtils.safeRecycle(allocated)
            Log.w(TAG, "แปลง RGBA frame ล้มเหลว", error)
            null
        }
    }

    /** Decodes a JPEG [ImageProxy] (in-memory still capture) into a bitmap. */
    fun toJpegBitmap(image: ImageProxy): Bitmap? {
        return try {
            val buffer = image.planes.firstOrNull()?.buffer ?: return null
            val bytes = ByteArray(buffer.remaining())
            buffer.rewind()
            buffer.get(bytes)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (error: Throwable) {
            Log.w(TAG, "decode JPEG ล้มเหลว", error)
            null
        }
    }

    /** Dispatches on [ImageProxy.getFormat]. */
    fun toBitmap(image: ImageProxy): Bitmap? = when (image.format) {
        PixelFormat.RGBA_8888 -> toRgbaBitmap(image)
        ImageFormat.JPEG -> toJpegBitmap(image)
        else -> {
            Log.w(TAG, "รูปแบบภาพที่ไม่รองรับ: ${image.format}")
            null
        }
    }
}
