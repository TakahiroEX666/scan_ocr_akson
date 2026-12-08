package com.aksonocr.scan.data.detection

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.util.Log
import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.pipeline.DbDetPostProcessor
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

                    val boxes = DbDetPostProcessor.process(
                        prob = probability,
                        width = mapWidth,
                        height = mapHeight,
                        config = DbDetPostProcessor.Config(
                            threshold = threshold,
                            boxThreshold = boxThreshold,
                            unclipRatio = unclipRatio,
                            // The map covers the resized input, so one scale factor each way.
                            scaleX = bitmap.width.toFloat() / mapWidth.toFloat(),
                            scaleY = bitmap.height.toFloat() / mapHeight.toFloat(),
                        ),
                    )
                    val lines = boxes
                        .map { box ->
                            LineBox(
                                left = box.left.coerceIn(0, bitmap.width),
                                top = box.top.coerceIn(0, bitmap.height),
                                right = box.right.coerceIn(0, bitmap.width),
                                bottom = box.bottom.coerceIn(0, bitmap.height),
                            )
                        }
                        .filter { it.width >= MIN_BOX_PIXELS && it.height >= MIN_BOX_PIXELS }
                        .sortedWith(compareBy({ it.top }, { it.left }))
                        .take(maxLines)
                    DetectionResult(lines)
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "ONNX detection ล้มเหลว", error)
            DetectionResult(emptyList(), error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * Shrinks so the longer side is [limitSideLength] and both sides are multiples of 32, matching
     * the reference `DetResizeForTest` (which rounds, not ceils). A small image is left at its own
     * size — `det_tiny` was trained on ~960 px long sides and does worse on blown-up input.
     */
    internal fun targetSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val fixedW = fixedWidth
        val fixedH = fixedHeight
        if (fixedW != null && fixedH != null) return fixedW to fixedH

        val longSide = max(sourceWidth, sourceHeight)
        val scale = if (longSide > limitSideLength) {
            limitSideLength.toFloat() / longSide.toFloat()
        } else {
            1f
        }
        val cap = min(1f, maxSideLength.toFloat() / (longSide * scale).coerceAtLeast(1f))
        val effective = scale * cap
        val width = roundToMultipleOf32((sourceWidth * effective).roundToInt())
        val height = roundToMultipleOf32((sourceHeight * effective).roundToInt())
        return width to height
    }

    private fun roundToMultipleOf32(value: Int): Int {
        val clamped = value.coerceAtLeast(SIZE_STEP)
        // `round`, like DetResizeForTest: the reference rounds to the nearest multiple of 32.
        return ((clamped + SIZE_STEP / 2) / SIZE_STEP) * SIZE_STEP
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
        private const val DEFAULT_LIMIT_SIDE = 960
        private const val DEFAULT_MAX_SIDE = 2000
        private const val SIZE_STEP = 32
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
