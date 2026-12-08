package com.aksonocr.scan.pipeline

/**
 * The input size the DB detector feeds its model, computed exactly like PP-OCR's
 * `DetResizeForTest` — which is also what the reference app that finds the Thai names on a KBank
 * slip does:
 *
 * 1. shrink so the **longer** side is [limitSide] (never upscale: `det_tiny` was trained on ~960 px
 *    long sides and does worse on a blown-up image, which is one of the reasons the printed names
 *    were missed);
 * 2. never exceed [maxSide], a guard against pathological camera photos;
 * 3. round **both** sides to the nearest multiple of [SIZE_STEP] (32), because the DB network has a
 *    stride of 32 and its output map must align with the input.
 *
 * Pure integer/float maths with no Android or ONNX dependency, so it is unit-tested on the JVM.
 * The expected numbers come from real inputs: a 996×1326 KBank slip must become **736×960** (the
 * reference app's det input), not 1024×1344.
 */
object DetResize {

    const val SIZE_STEP = 32
    const val DEFAULT_LIMIT_SIDE = 960
    const val DEFAULT_MAX_SIDE = 2000

    fun targetSize(
        sourceWidth: Int,
        sourceHeight: Int,
        limitSide: Int = DEFAULT_LIMIT_SIDE,
        maxSide: Int = DEFAULT_MAX_SIDE,
    ): Pair<Int, Int> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return SIZE_STEP to SIZE_STEP

        val longSide = maxOf(sourceWidth, sourceHeight)
        val scale = if (longSide > limitSide) {
            limitSide.toFloat() / longSide.toFloat()
        } else {
            1f
        }
        // Applied after the shrink, so `maxSide` never turns an already-small image into a bigger one.
        val cap = minOf(1f, maxSide.toFloat() / (longSide * scale).coerceAtLeast(1f))
        val effective = scale * cap
        val width = roundToMultipleOf(sourceWidth * effective)
        val height = roundToMultipleOf(sourceHeight * effective)
        return width to height
    }

    /** Rounds to the nearest multiple of [SIZE_STEP], matching the reference's `Math.round(v/32)*32`. */
    fun roundToMultipleOf(value: Float): Int {
        val clamped = value.toInt().coerceAtLeast(SIZE_STEP)
        return ((clamped + SIZE_STEP / 2) / SIZE_STEP) * SIZE_STEP
    }
}
