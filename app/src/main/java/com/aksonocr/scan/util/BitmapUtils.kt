package com.aksonocr.scan.util

import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.aksonocr.scan.domain.LineBox

/**
 * Small bitmap helpers used by the OCR pipeline.
 *
 * Ownership rules (important to avoid leaks while frames are processed rapidly):
 * * [rotate] returns the **same instance** when no rotation is needed, otherwise a new one.
 * * [scaleDown] returns the same instance when the image already fits.
 * * [crop] always returns a new bitmap (or null).
 * Callers must therefore compare identity before recycling.
 */
object BitmapUtils {

    private const val TAG = "BitmapUtils"

    fun rotate(source: Bitmap, degrees: Int): Bitmap {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return source
        return runCatching {
            val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrElse {
            Log.w(TAG, "rotate($normalized) ล้มเหลว", it)
            source
        }
    }

    /** Crops [box] out of [source]; returns null when the box is empty or out of bounds. */
    fun crop(source: Bitmap, box: LineBox): Bitmap? {
        if (source.isRecycled || source.width < 2 || source.height < 2) return null
        val left = box.left.coerceIn(0, source.width - 1)
        val top = box.top.coerceIn(0, source.height - 1)
        val right = box.right.coerceIn(left + 1, source.width)
        val bottom = box.bottom.coerceIn(top + 1, source.height)
        if (right - left < 2 || bottom - top < 2) return null
        return runCatching {
            Bitmap.createBitmap(source, left, top, right - left, bottom - top)
        }.getOrElse {
            Log.w(TAG, "crop ล้มเหลว box=$box", it)
            null
        }
    }

    /** Scales the longest side down to [maxDimension] (never up). */
    fun scaleDown(source: Bitmap, maxDimension: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= maxDimension) return source
        val ratio = maxDimension.toFloat() / longest.toFloat()
        val width = (source.width * ratio).toInt().coerceAtLeast(1)
        val height = (source.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(source, width, height, true) }
            .getOrElse {
                Log.w(TAG, "scaleDown ล้มเหลว", it)
                source
            }
    }

    fun safeRecycle(bitmap: Bitmap?) {
        if (bitmap == null) return
        runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
    }
}
