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

    /**
     * Padding used right before OCR.
     *
     * Tuned against the reference AksonOCR app (OpenJot `AksonLocalOcr.kt`), which reads
     * Thai lines reliably:
     * * vertical padding is proportional to the box **height** and asymmetric
     *   (25 % above, 20 % below) because Thai vowels/tone marks live above the glyphs
     * * horizontal padding is also based on the height (15 %, min 6 px) — using a
     *   percentage of the *width* pulls neighbouring columns into long lines
     * * boxes thinner than [MIN_BOX_HEIGHT] are grown first, otherwise a 6 px box gets
     *   ~1 px of padding and the marks are still clipped
     */
    fun paddedForRecognition(imageWidth: Int, imageHeight: Int): LineBox {
        if (isEmpty) return this

        val boxHeight = maxOf(height, MIN_BOX_HEIGHT)
        val grown = boxHeight - height
        val grownTop = grown / 2
        val grownBottom = grown - grownTop

        val padX = maxOf(MIN_PAD_X, (boxHeight * PAD_X_RATIO).toInt())
        val padTop = maxOf(MIN_PAD_Y, (boxHeight * PAD_TOP_RATIO).toInt())
        val padBottom = maxOf(MIN_PAD_Y, (boxHeight * PAD_BOTTOM_RATIO).toInt())

        return LineBox(
            left = (left - padX).coerceIn(0, imageWidth),
            top = (top - grownTop - padTop).coerceIn(0, imageHeight),
            right = (right + padX).coerceIn(0, imageWidth),
            bottom = (bottom + grownBottom + padBottom).coerceIn(0, imageHeight),
        )
    }

    companion object {
        const val MIN_BOX_HEIGHT = 12
        const val PAD_TOP_RATIO = 0.25f
        const val PAD_BOTTOM_RATIO = 0.20f
        const val PAD_X_RATIO = 0.15f
        const val MIN_PAD_X = 6
        const val MIN_PAD_Y = 4
    }
}
