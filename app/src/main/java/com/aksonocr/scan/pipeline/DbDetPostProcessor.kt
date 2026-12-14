package com.aksonocr.scan.pipeline

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a DB text-detector probability map into boxes.
 *
 * This is the half of PaddleOCR's `DBPostProcess` that matters on a phone, written without OpenCV:
 * threshold → 8-connected components → mean-score filter → unclip → scale to the source image.
 * It is pure Kotlin on purpose, so the whole detector can be tested from the JVM:
 *
 * ```
 * prob map (H×W floats) ──► components ──► boxes in map space ──► boxes in image space
 * ```
 *
 * Parameters follow the PP-OCR defaults; [Config] is the only place they live.
 */
object DbDetPostProcessor {

    /**
     * @param threshold pixels above this belong to a text region.
     * @param boxThreshold components whose mean probability is lower are dropped.
     * @param unclipRatio how far a region grows before it becomes a box.
     * @param minBoxSize regions thinner than this (in map pixels) are noise.
     * @param maxCandidates a hard cap, so a pathological page cannot explode the line list.
     * @param scaleX `sourceWidth / mapWidth`, applied at the end.
     * @param scaleY `sourceHeight / mapHeight`, applied at the end.
     *
     * The defaults are the ones the working reference app uses for the *same* `det_tiny.onnx`
     * (0.2 / 0.4 / 1.4). They matter: at the PP-OCR textbook 0.3 / 0.6 the faint Thai names on a
     * KBank slip were dropped (mean probability ~0.45), so the slip lost its payer and payee.
     */
    data class Config(
        val threshold: Float = 0.2f,
        val boxThreshold: Float = 0.4f,
        val unclipRatio: Float = 1.4f,
        val minBoxSize: Int = 3,
        val maxCandidates: Int = 3000,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
    )

    /** A detected text region, already in source-image pixels. */
    data class DetBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Float,
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * @param prob row-major probability map of `width × height` floats (0..1). Raw logits are
     *   detected and squashed automatically, because some exports include the sigmoid and some not.
     */
    fun process(
        prob: FloatArray,
        width: Int,
        height: Int,
        config: Config = Config(),
    ): List<DetBox> {
        if (width <= 0 || height <= 0 || prob.size < width * height) return emptyList()
        val values = if (needsSigmoid(prob, width, height)) sigmoid(prob, width, height) else prob

        val visited = ByteArray(width * height)
        val stack = IntArray(width * height)
        val out = ArrayList<DetBox>()

        for (start in 0 until width * height) {
            if (visited[start] == 1.toByte()) continue
            if (values[start] < config.threshold) {
                visited[start] = 1
                continue
            }

            // 4-connected flood fill, matching the reference `dbPostprocess.js`. Diagonals are NOT
            // joined: with 8-connectivity a sparse probability map (the lab shows only 5% of pixels
            // above the threshold) percolates into one component whose bounding box covers the whole
            // page — which is exactly the failure reported on all 36 slips
            // (`components=1 dropped=1`, so BoxSanity dropped the only box every time).
            var top = 0
            stack[top++] = start
            visited[start] = 1
            var minX = width
            var maxX = -1
            var minY = height
            var maxY = -1
            var sum = 0.0
            var count = 0

            while (top > 0) {
                val index = stack[--top]
                val x = index % width
                val y = index / width
                sum += values[index]
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= height) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        // Diagonal neighbours are not connected here (see the note above).
                        if (dx != 0 && dy != 0) continue
                        val nx = x + dx
                        if (nx < 0 || nx >= width) continue
                        val next = ny * width + nx
                        if (visited[next] == 1.toByte()) continue
                        visited[next] = 1
                        if (values[next] < config.threshold) continue
                        stack[top++] = next
                    }
                }
            }

            if (count <= 0) continue
            val score = (sum / count).toFloat()
            if (score < config.boxThreshold) continue
            if (maxX - minX + 1 < config.minBoxSize || maxY - minY + 1 < config.minBoxSize) continue

            val unclipped = unclip(minX, minY, maxX, maxY, config.unclipRatio)
            out += DetBox(
                left = (unclipped[0] * config.scaleX).roundToInt().coerceAtLeast(0),
                top = (unclipped[1] * config.scaleY).roundToInt().coerceAtLeast(0),
                right = (unclipped[2] * config.scaleX).roundToInt(),
                bottom = (unclipped[3] * config.scaleY).roundToInt(),
                score = score,
            )
            if (out.size >= config.maxCandidates) break
        }

        return out.filter { it.width >= 2 && it.height >= 2 }
    }

    /**
     * Grows a box by `area * ratio / perimeter` on every side — the pyclipper offset that gives DB
     * its name ("differentiable binarization" shrinks the region, unclip restores it).
     */
    private fun unclip(minX: Int, minY: Int, maxX: Int, maxY: Int, ratio: Float): FloatArray {
        val boxWidth = (maxX - minX + 1).toFloat()
        val boxHeight = (maxY - minY + 1).toFloat()
        val perimeter = 2f * (boxWidth + boxHeight)
        if (perimeter <= 0f || ratio <= 0f) return floatArrayOf(minX.toFloat(), minY.toFloat(), maxX.toFloat(), maxY.toFloat())
        val offset = (boxWidth * boxHeight * ratio) / perimeter
        return floatArrayOf(minX - offset, minY - offset, maxX + offset, maxY + offset)
    }

    /**
     * True when the map is raw logits and still needs a sigmoid.
     *
     * The tolerance matters: the model returns probabilities in 0..1, but float noise can produce
     * a value like `-0.0000001`. A strict `< 0` check then sigmoided the *whole* map — background
     * 0.02 became 0.505, every pixel passed the 0.2 threshold, and the entire page collapsed into
     * one component that BoxSanity dropped. That is why the Android detector returned 0 boxes on
     * all 36 slips while the Node lab (which never sigmoids) found 17 boxes on the same image.
     */
    private fun needsSigmoid(prob: FloatArray, width: Int, height: Int): Boolean {
        for (index in 0 until width * height) {
            val value = prob[index]
            if (value < -SIGMOID_MARGIN || value > 1f + SIGMOID_MARGIN) return true
        }
        return false
    }

    /** Values this close to 0..1 are probabilities with float noise, not logits. */
    private const val SIGMOID_MARGIN = 0.05f

    private fun sigmoid(prob: FloatArray, width: Int, height: Int): FloatArray {
        val out = FloatArray(width * height)
        for (index in out.indices) {
            out[index] = 1f / (1f + kotlin.math.exp(-prob[index]))
        }
        return out
    }

    /** Overlap of two boxes over their union, 0..1. Used when two detectors are merged. */
    fun iou(a: DetBox, b: DetBox): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val intersection = (right - left).toFloat() * (bottom - top).toFloat()
        val union = a.width.toFloat() * a.height + b.width.toFloat() * b.height - intersection
        if (union <= 0f) return 0f
        return intersection / union
    }
}
