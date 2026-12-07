package com.aksonocr.scan.data.qr

import android.graphics.Bitmap
import com.aksonocr.scan.util.BitmapUtils
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap

/**
 * Reads a QR code out of a bitmap with ZXing core (no camera, no embedded scanner view).
 *
 * Two passes, because Thai slips print their verification QR in the bottom half:
 * 1. the whole (downscaled) image, `TRY_HARDER`, QR only;
 * 2. the lower half, when pass 1 found nothing.
 *
 * The payload is validated by the pure [com.aksonocr.scan.pipeline.SlipQr] parser, not here:
 * this class only answers "what bytes were in the code".
 */
class ZxingQrReader {

    /** @return the raw QR payload, or null when no QR was found. */
    fun read(bitmap: Bitmap): String? {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return null
        val scaled = if (maxOf(bitmap.width, bitmap.height) > MAX_SIDE) {
            BitmapUtils.scaleDown(bitmap, MAX_SIDE)
        } else {
            bitmap
        }
        try {
            decode(scaled)?.let { return it }
            if (scaled.height < 200) return null
            val top = scaled.height / 2
            val half = runCatching {
                Bitmap.createBitmap(scaled, 0, top, scaled.width, scaled.height - top)
            }.getOrNull() ?: return null
            try {
                return decode(half)
            } finally {
                if (half !== scaled) BitmapUtils.safeRecycle(half)
            }
        } finally {
            if (scaled !== bitmap) BitmapUtils.safeRecycle(scaled)
        }
    }

    private fun decode(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        return try {
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            val binary = BinaryBitmap(HybridBinarizer(source))
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                put(DecodeHintType.TRY_HARDER, true)
                put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
            }
            MultiFormatReader().decode(binary, hints)?.text
        } catch (notFound: Throwable) {
            // NotFoundException is the normal "no QR here" answer, not an error.
            null
        }
    }

    private companion object {
        /** A slip QR is a few hundred pixels wide; more only costs time and memory. */
        const val MAX_SIDE = 1600
    }
}
