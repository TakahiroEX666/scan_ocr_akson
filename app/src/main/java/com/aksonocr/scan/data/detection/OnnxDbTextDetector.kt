package com.aksonocr.scan.data.detection

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.util.Log
import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.pipeline.BoxSanity
import com.aksonocr.scan.pipeline.DbDetPostProcessor
import com.aksonocr.scan.pipeline.DetResize
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * PaddleOCR's DB text detector over ONNX Runtime (PP-OCRv6_tiny_det and friends).
 *
 * Why it exists next to ML Kit: ML Kit gives axis-aligned line boxes with no score and, on the real
 * lab slips, sometimes no box at all for a printed Thai name. A DB detector returns a **polygon
 * quality box with a probability**, which is what receipts (columns, aligned prices) and the
 * "which line is this field on" logic below actually need.
 *
 * Everything is read from the model's own metadata (`inputNames`, `TensorInfo.shape`); the
 * preprocessing follows the PP-OCR convention:
 * * **shrink** the longer side to [limitSideLength] (never upscale) and round both sides to a
 *   multiple of 32 — the reference app feeds `det_tiny.onnx` a 960-long-side image, and feeding it
 *   a larger one loses the faint Thai lines it would otherwise find;
 * * values `(v/255 - mean) / std` with the PP-OCR mean/std;
 * * channel order **BGR**, because the reference pipeline reads images with OpenCV — flip
 *   [channelOrder] if a future export expects RGB.
 */
class OnnxDbTextDetector(
    modelBytes: ByteArray,
    private val limitSideLength: Int = DEFAULT_LIMIT_SIDE,
    private val maxSideLength: Int = DEFAULT_MAX_SIDE,
    private val threshold: Float = 0.2f,
    private val boxThreshold: Float = 0.4f,
    private val unclipRatio: Float = 1.4f,
    private val channelOrder: ChannelOrder = ChannelOrder.BGR,
) : Closeable {

    enum class ChannelOrder { BGR, RGB }

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionOptions: OrtSession.SessionOptions
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    private val fixedWidth: Int?
    private val fixedHeight: Int?

    /** Logged once at start-up and stored with every run. */
    val info: String

    @Volatile
    private var closed = false

    init {
        require(modelBytes.size > MIN_MODEL_BYTES) { "ไฟล์ det.onnx เล็กผิดปกติ (${modelBytes.size} bytes)" }
        sessionOptions = OrtSession.SessionOptions()
        session = try {
            sessionOptions.setIntraOpNumThreads(INFERENCE_THREADS)
            sessionOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            environment.createSession(modelBytes, sessionOptions)
        } catch (error: Throwable) {
            runCatching { sessionOptions.close() }
            throw IllegalStateException("โหลด det.onnx ไม่สำเร็จ: ${error.message}", error)
        }

        val metadata = try {
            val name = session.inputNames.firstOrNull()
                ?: throw IllegalStateException("det.onnx ไม่มี input")
            val output = session.outputNames.firstOrNull()
                ?: throw IllegalStateException("det.onnx ไม่มี output")
            val shape = (session.inputInfo[name]?.info as? TensorInfo)?.shape ?: LongArray(0)
            // A static export declares its width/height; a dynamic one uses -1 and we resize freely.
            val staticHeight = shape.getOrNull(2)?.takeIf { it in 32L..4096L }?.toInt()
            val staticWidth = shape.getOrNull(3)?.takeIf { it in 32L..4096L }?.toInt()
            DetMetadata(name, output, staticWidth, staticHeight)
        } catch (error: Throwable) {
            runCatching { session.close() }
            runCatching { sessionOptions.close() }
            throw error
        }

        inputName = metadata.inputName
        outputName = metadata.outputName
        fixedWidth = metadata.fixedWidth
        fixedHeight = metadata.fixedHeight
        info = "det.onnx input=$inputName size=${fixedWidth ?: "dyn"}x${fixedHeight ?: "dyn"} " +
            "thresh=$threshold box=$boxThreshold unclip=$unclipRatio order=$channelOrder"
        Log.i(TAG, info)
    }

    /**
     * Runs detection on an **upright** bitmap and returns the line boxes in bitmap coordinates.
     *
     * @param maxLines cap for the page; a receipt can hold far more lines than a slip.
     */
    fun detect(bitmap: Bitmap, maxLines: Int = DEFAULT_MAX_LINES): DetectionResult {
        if (closed) return DetectionResult(emptyList(), "detector ถูกปิดแล้ว")
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return DetectionResult()

        return try {
            val target = targetSize(bitmap.width, bitmap.height)
            // `use` on the tensor: a run that throws (or exits early) must not leak native memory.
            buildInput(bitmap, target.first, target.second).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    val output = result.get(outputName).orElse(null) ?: result.get(0)
                    if (output !is OnnxTensor) {
                        return@use DetectionResult(emptyList(), "output ของ det.onnx ไม่ใช่ tensor")
                    }
                    val shape = output.getInfo().shape
                    @Suppress("UNCHECKED_CAST")
                    val map = flatten4d(output.value as? Array<Array<Array<FloatArray>>>)
                        ?: flatten2d(output.value as? Array<FloatArray>, shape)
                        ?: return@use DetectionResult(
                            emptyList(),
                            "output shape ที่ไม่รองรับ: ${shape.contentToString()}",
                        )
                    val probability = map.first
                    val mapWidth = map.second
                    val mapHeight = map.third
                    // The map covers the resized input, so one scale factor each way.
                    val scaleX = bitmap.width.toFloat() / mapWidth.toFloat()
                    val scaleY = bitmap.height.toFloat() / mapHeight.toFloat()

                    val boxes = DbDetPostProcessor.process(
                        prob = probability,
                        width = mapWidth,
                        height = mapHeight,
                        config = DbDetPostProcessor.Config(
                            threshold = threshold,
                            boxThreshold = boxThreshold,
                            unclipRatio = unclipRatio,
                            scaleX = scaleX,
                            scaleY = scaleY,
                        ),
                    )
                    val mapped = boxes
                        .map { box ->
                            LineBox(
                                left = box.left.coerceIn(0, bitmap.width),
                                top = box.top.coerceIn(0, bitmap.height),
                                right = box.right.coerceIn(0, bitmap.width),
                                bottom = box.bottom.coerceIn(0, bitmap.height),
                            )
                        }
                        .filter { it.width >= MIN_BOX_PIXELS && it.height >= MIN_BOX_PIXELS }
                    // A probability map that is high everywhere collapses into one component that
                    // covers the whole page. Keeping it is worse than finding nothing: it wins the
                    // reading order and its huge padding swallows every ML Kit box in the hybrid
                    // merge, so eleven readable lines became `NO_TEXT` and every slip was rejected.
                    val sane = BoxSanity.filter(mapped, bitmap.width, bitmap.height)
                    val lines = sane.boxes
                        .sortedWith(compareBy({ it.top }, { it.left }))
                        .take(maxLines)
                    DetectionResult(
                        boxes = lines,
                        onnxBoxes = lines.size,
                        // The size the model actually saw: the one number that proves the resize
                        // (and therefore a new build's detection parameters) really ran.
                        inputWidth = target.first,
                        inputHeight = target.second,
                        diagnostics = ioDescription() + " | " + mapStats(
                            probability = probability,
                            mapWidth = mapWidth,
                            mapHeight = mapHeight,
                            components = boxes.size,
                            dropped = sane.dropped,
                        ) + " | " + thresholdSweep(
                            probability = probability,
                            mapWidth = mapWidth,
                            mapHeight = mapHeight,
                            scaleX = scaleX,
                            scaleY = scaleY,
                        ),
                    )
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "ONNX detection ล้มเหลว", error)
            DetectionResult(emptyList(), error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * How many boxes each candidate threshold pair would produce, as `t0.3/0.4=12`.
     *
     * The lab exposed the real problem with one run: at `0.2/0.4` the map's speckle bridges every
     * text region into **one** component that covers the page (so it is dropped), while the old
     * `0.3/0.6` produced none at all. Two guesses would have cost two builds; this sweep costs one
     * run and answers "which threshold pair actually yields ~a dozen boxes" for the *same* map.
     * Observational only — it never changes what the pipeline returns.
     */
    private fun thresholdSweep(
        probability: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        scaleX: Float,
        scaleY: Float,
    ): String {
        val configs = listOf(
            Triple(0.2f, 0.4f, "0.2/0.4"),
            Triple(0.3f, 0.4f, "0.3/0.4"),
            Triple(0.3f, 0.5f, "0.3/0.5"),
            Triple(0.4f, 0.5f, "0.4/0.5"),
        )
        val parts = ArrayList<String>(configs.size)
        for ((pixelThreshold, scoreThreshold, label) in configs) {
            val count = runCatching {
                DbDetPostProcessor.process(
                    prob = probability,
                    width = mapWidth,
                    height = mapHeight,
                    config = DbDetPostProcessor.Config(
                        threshold = pixelThreshold,
                        boxThreshold = scoreThreshold,
                        unclipRatio = unclipRatio,
                        scaleX = scaleX,
                        scaleY = scaleY,
                    ),
                ).size
            }.getOrElse { -1 }
            parts += "t$label=$count"
        }
        return parts.joinToString(" ")
    }

    /**
     * A one-line summary of the probability map, exported into the page's `errors`.
     *
     * The 12-case regression showed why this exists: `onnx=1` and a whole-page box told us the map
     * was wrong, but not *how*. A constant map means the input or the model is wrong; a normal
     * range with a whole-page box means the postprocess thresholds are wrong. Those are different
     * fixes, and this string separates them.
     */
    /**
     * The model's own I/O description (`io in=[x[1, 3, -1, -1]] out=[save_infer_model/scale_0.tmp_1[1, 1, -1, -1]]`).
     *
     * The lab showed every slip producing one whole-page component, which means our probability map
     * is wrong — but a wrong map and a *wrong output tensor* look identical from the boxes alone.
     * Printing the names and shapes separates the two without another guess: if the first output is
     * not `[1, 1, H, W]`, we are reading the wrong tensor.
     */
    private fun ioDescription(): String {
        fun describe(entries: Map<String, ai.onnxruntime.NodeInfo>): String =
            entries.entries.joinToString(",") { (name, node) ->
                val shape = (node.info as? TensorInfo)?.shape?.contentToString() ?: "?"
                "$name$shape"
            }
        return "io in=[${describe(session.inputInfo)}] out=[${describe(session.outputInfo)}]"
    }

    private fun mapStats(
        probability: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        components: Int,
        dropped: Int,
    ): String {
        if (probability.isEmpty()) return "map ว่าง components=$components"
        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        var sum = 0.0
        for (value in probability) {
            if (value < min) min = value
            if (value > max) max = value
            sum += value
        }
        val mean = (sum / probability.size).toFloat()
        val above = probability.count { it >= threshold }
        val share = above.toFloat() / probability.size.toFloat()
        return String.format(
            java.util.Locale.US,
            "map %dx%d min=%.2f max=%.2f mean=%.2f above=%.0f%% components=%d dropped=%d",
            mapWidth,
            mapHeight,
            min,
            max,
            mean,
            share * 100f,
            components,
            dropped,
        )
    }

    /**
     * The tensor size this detector will feed the model.
     *
     * A model exported with a **fixed** input shape wins ([fixedWidth]/[fixedHeight]); otherwise the
     * PP-OCR `DetResizeForTest` rule applies — see [DetResize], which owns the maths so it can be
     * unit-tested without Android or ONNX (the real KBank case: 996×1326 → 736×960).
     */
    internal fun targetSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val fixedW = fixedWidth
        val fixedH = fixedHeight
        if (fixedW != null && fixedH != null) return fixedW to fixedH
        return DetResize.targetSize(sourceWidth, sourceHeight, limitSideLength, maxSideLength)
    }

    private fun buildInput(bitmap: Bitmap, width: Int, height: Int): OnnxTensor {
        val scaled = if (bitmap.width == width && bitmap.height == height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }
        try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            val plane = width * height
            val data = FloatArray(3 * plane)
            for (index in pixels.indices) {
                val pixel = pixels[index]
                val red = ((pixel shr 16) and 0xFF) / 255f
                val green = ((pixel shr 8) and 0xFF) / 255f
                val blue = (pixel and 0xFF) / 255f
                val first = if (channelOrder == ChannelOrder.BGR) blue else red
                val third = if (channelOrder == ChannelOrder.BGR) red else blue
                data[index] = (first - MEAN_0) / STD_0
                data[plane + index] = (green - MEAN_1) / STD_1
                data[2 * plane + index] = (third - MEAN_2) / STD_2
            }
            val shape = longArrayOf(1L, 3L, height.toLong(), width.toLong())
            return OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), shape)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /**
     * `[1,1,H,W]` — the usual DB export.
     *
     * ONNX Runtime hands a 4-D float tensor back as `float[][][][]`, so the batch and channel
     * dimensions each need their own step before the rows appear. Getting this one dimension wrong
     * is a compile error (a row would look like a whole `FloatArray`), which is how it was caught.
     */
    private fun flatten4d(value: Array<Array<Array<FloatArray>>>?): Triple<FloatArray, Int, Int>? {
        val channel: Array<FloatArray> = value?.firstOrNull()?.firstOrNull() ?: return null
        val height = channel.size
        val width = channel.firstOrNull()?.size ?: 0
        if (height == 0 || width == 0) return null

        val flat = FloatArray(width * height)
        var index = 0
        for (row: FloatArray in channel) {
            for (x in 0 until width) {
                flat[index++] = row[x]
            }
        }
        return Triple(flat, width, height)
    }

    /**
     * `[H,W]` (already squeezed) — some exports drop the batch and channel dims.
     *
     * A 2-D float tensor comes back as `float[][]`, i.e. `Array<FloatArray>`, not one level deeper.
     */
    private fun flatten2d(
        value: Array<FloatArray>?,
        shape: LongArray,
    ): Triple<FloatArray, Int, Int>? {
        if (value == null || shape.size != 2) return null
        val rows: Array<FloatArray> = value
        val height = rows.size
        val width = rows.firstOrNull()?.size ?: 0
        if (height == 0 || width == 0) return null

        val flat = FloatArray(width * height)
        var index = 0
        for (row: FloatArray in rows) {
            for (x in 0 until width) {
                flat[index++] = row[x]
            }
        }
        return Triple(flat, width, height)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { session.close() }
            .onFailure { Log.w(TAG, "ปิด det session ไม่สำเร็จ", it) }
        runCatching { sessionOptions.close() }
    }

    private data class DetMetadata(
        val inputName: String,
        val outputName: String,
        val fixedWidth: Int?,
        val fixedHeight: Int?,
    )

    companion object {
        private const val TAG = "AksonDet"
        private const val MIN_MODEL_BYTES = 1024
        private const val INFERENCE_THREADS = 2
        private const val DEFAULT_LIMIT_SIDE = DetResize.DEFAULT_LIMIT_SIDE
        private const val DEFAULT_MAX_SIDE = DetResize.DEFAULT_MAX_SIDE
        private const val MIN_BOX_PIXELS = 4
        const val DEFAULT_MAX_LINES = 300

        /** PP-OCR normalization (scale 1/255 folded into the divide). */
        private const val MEAN_0 = 0.485f
        private const val MEAN_1 = 0.456f
        private const val MEAN_2 = 0.406f
        private const val STD_0 = 0.229f
        private const val STD_1 = 0.224f
        private const val STD_2 = 0.225f
    }
}
