package com.aksonocr.scan.domain

/**
 * A rectangle in *upright bitmap* pixel coordinates.
 *
 * Deliberately framework free (no `android.graphics.Rect`) so the ordering and
 * aggregation logic can be unit tested on the JVM.
 */
data class LineBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    val isEmpty: Boolean get() = width <= 0 || height <= 0

    /**
     * Grows the box by [ratio] of its own size on every side, then clamps it to
     * the image bounds. A little padding is important: ML Kit's line box hugs the
     * glyphs so tightly that ascenders/descenders (Thai tone marks!) get clipped.
     */
    fun padded(ratio: Float, imageWidth: Int, imageHeight: Int): LineBox {
        if (isEmpty) return this
        val padX = (width * ratio).toInt()
        val padY = (height * ratio).toInt()
        return LineBox(
            left = (left - padX).coerceIn(0, imageWidth),
            top = (top - padY).coerceIn(0, imageHeight),
            right = (right + padX).coerceIn(0, imageWidth),
            bottom = (bottom + padY).coerceIn(0, imageHeight),
        )
    }
}
