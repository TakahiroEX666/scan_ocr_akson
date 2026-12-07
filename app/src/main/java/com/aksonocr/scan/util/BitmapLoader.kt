package com.aksonocr.scan.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface

/**
 * Loads a gallery / Photo Picker image into a memory-friendly, upright bitmap.
 *
 * 1. decode bounds only, pick an `inSampleSize` so the longest side is near [DEFAULT_MAX_DIMENSION]
 * 2. decode bytes
 * 3. apply the EXIF orientation (camera JPEGs are often rotated only in metadata)
 * 4. scale down if the decoder overshot
 */
object BitmapLoader {

    private const val TAG = "BitmapLoader"
    const val DEFAULT_MAX_DIMENSION = 2400

    fun load(context: Context, uri: Uri, maxDimension: Int = DEFAULT_MAX_DIMENSION): Bitmap? {
        val resolver = context.contentResolver
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var working = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return null

            working = applyOrientation(working, readOrientation(context, uri))
            val scaled = BitmapUtils.scaleDown(working, maxDimension)
            if (scaled !== working) working.recycle()
            scaled
        } catch (error: Throwable) {
            Log.w(TAG, "โหลดภาพจาก $uri ล้มเหลว", error)
            null
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        val longest = maxOf(width, height)
        var sampleSize = 1
        // Pick the smallest power of two that already fits the target. Decoding at 2x the target
        // and scaling down afterwards (the previous rule) costs 4x the memory for no extra detail
        // and is what makes a 12 MP camera photo a 48 MB allocation.
        while (longest / sampleSize > maxDimension && sampleSize < 32) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun readOrientation(context: Context, uri: Uri): Int = try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (error: Throwable) {
        Log.w(TAG, "อ่าน EXIF orientation ไม่ได้", error)
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun applyOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }

            else -> return source
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source) source.recycle()
            rotated
        }.getOrElse {
            Log.w(TAG, "หมุนภาพตาม EXIF ไม่สำเร็จ", it)
            source
        }
    }
}
