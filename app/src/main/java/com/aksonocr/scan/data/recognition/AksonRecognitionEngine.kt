package com.aksonocr.scan.data.recognition

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.util.Log
import com.aksonocr.scan.data.recognition.decode.CtcGreedyDecoder
import com.aksonocr.scan.data.recognition.decode.DecodedText
import com.aksonocr.scan.data.recognition.decode.TokenDecoder
import com.aksonocr.scan.util.BitmapUtils
import kotlin.math.ceil

/**
 * ONNX Runtime wrapper around the AksonOCR-Lite Thai recognizer (`rec.onnx`).
 *
 * Design rules taken from agent.md:
 * * [OrtEnvironment] and the [OrtSession] are created **once** and reused for every line.
 * * Input/output names and shapes are **read from the model metadata**, never guessed.
 * * Input is NCHW Float32, normalised like the reference implementation.
 * * Decoding is CTC greedy by default; a seq2seq decoder can be injected instead.
 *
 * Not thread safe by itself: [recognize] is `@Synchronized` so a single session is never
 * used concurrently (ONNX Runtime allows it, but serialising keeps timings predictable
 * and bounds memory on low-end devices).
 */
class AksonRecognitionEngine(
    modelBytes: ByteArray,
    charset: List<String>,
    private val blankIndex: Int = CtcGreedyDecoder.DEFAULT_BLANK_INDEX,
    private val upsideDownMargin: Float = DEFAULT_UPSIDE_DOWN_MARGIN,
    private val decoderFactory: (List<String>, Int) -> TokenDecoder = { vocabulary, blank ->
        CtcGreedyDecoder(vocabulary, blank)
    },
) : RecognitionEngine {

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionOptions: OrtSession.SessionOptions = OrtSession.SessionOptions()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    private val inputShape: LongArray
    private val preprocessor: LinePreprocessor
    private val decoder: TokenDecoder

    /** Set once [close] ran, so a late call can never touch a closed native session. */
    @Volatile
    private var closed = false

    override val info: String

    init {
        require(modelBytes.size > MIN_MODEL_BYTES) { "ไฟล์ rec.onnx เล็กผิดปกติ (${modelBytes.size} bytes)" }
        require(charset.isNotEmpty()) { "charset ว่าง" }

        session = try {
            sessionOptions.setIntraOpNumThreads(INFERENCE_THREADS)
            sessionOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            environment.createSession(modelBytes, sessionOptions)
        } catch (error: OrtException) {
            runCatching { sessionOptions.close() }
            throw IllegalStateException("โหลด rec.onnx ไม่สำเร็จ: ${error.message}", error)
        }

        inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("โมเดลไม่มี input")
        outputName = session.outputNames.firstOrNull()
            ?: throw IllegalStateException("โมเดลไม่มี output")

        // Read the real metadata instead of assuming [1,3,48,W].
        // NodeInfo exposes `info: ValueInfo`; for tensors that instance is a TensorInfo.
        val tensorInfo = session.inputInfo[inputName]?.info as? TensorInfo
        inputShape = tensorInfo?.shape ?: DEFAULT_INPUT_SHAPE

        val channels = inputShape.getOrNull(1)?.takeIf { it in 1L..4L }?.toInt()
            ?: LinePreprocessor.DEFAULT_CHANNELS
        val height = inputShape.getOrNull(2)?.takeIf { it in 8L..256L }?.toInt()
            ?: LinePreprocessor.DEFAULT_INPUT_HEIGHT
        val maxWidth = inputShape.getOrNull(3)?.takeIf { it > 0 }?.toInt()
            ?: LinePreprocessor.DEFAULT_MAX_INPUT_WIDTH

        preprocessor = LinePreprocessor(
            inputHeight = height,
            channels = channels,
            maxInputWidth = maxWidth,
        )
        decoder = decoderFactory(charset, blankIndex)

        info = buildString {
            append("rec.onnx input=").append(inputName)
            append(' ').append(inputShape.contentToString())
            append(" type=").append(tensorInfo?.type?.name ?: "FLOAT")
            append(" output=").append(outputName)
            append(" charset=").append(charset.size)
            append(" blank=").append(blankIndex)
            append(' ').append(preprocessor)
        }
        Log.i(TAG, info)
    }

    @Synchronized
    override fun recognize(bitmap: Bitmap, upsideDownCheck: Boolean): LineRecognition {
        check(!closed) { "engine ถูกปิดแล้ว" }
        val upright = runOnce(bitmap, upsideDown = false)
        if (!upsideDownCheck) return upright

        // Photos of documents are sometimes 180° rotated; read both and keep the better one.
        val rotatedBitmap = BitmapUtils.rotate(bitmap, 180)
        val rotated = try {
            runOnce(rotatedBitmap, upsideDown = true)
        } finally {
            if (rotatedBitmap !== bitmap) rotatedBitmap.recycle()
        }

        return if (rotated.geometricConfidence > upright.geometricConfidence + upsideDownMargin) {
            rotated
        } else {
            upright
        }
    }

    private fun runOnce(bitmap: Bitmap, upsideDown: Boolean): LineRecognition {
        val prepared = preprocessor.prepare(bitmap)
        val shape = longArrayOf(
            1L,
            prepared.channels.toLong(),
            prepared.height.toLong(),
            prepared.tensorWidth.toLong(),
        )

        return try {
            OnnxTensor.createTensor(environment, prepared.data, shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    val output = result.get(0)
                    if (output !is OnnxTensor) {
                        throw IllegalStateException("output ของ rec.onnx ไม่ใช่ tensor")
                    }

                    val outputShape = output.info.shape
                    val timesteps: Array<FloatArray> = when (outputShape.size) {
                        3 -> {
                            @Suppress("UNCHECKED_CAST")
                            val batched = output.value as Array<Array<FloatArray>>
                            batched.firstOrNull() ?: throw IllegalStateException("output batch ว่าง")
                        }

                        2 -> {
                            @Suppress("UNCHECKED_CAST")
                            output.value as Array<FloatArray>
                        }

                        else -> throw IllegalStateException(
                            "output shape ที่ไม่รองรับ: ${outputShape.contentToString()}",
                        )
                    }

                    val validSteps = computeValidSteps(timesteps.size, prepared)
                    val decoded = decoder.decode(timesteps, validSteps)
                    return LineRecognition(
                        text = decoded.text,
                        confidence = decoded.confidence,
                        geometricConfidence = decoded.geometricConfidence,
                        upsideDown = upsideDown,
                    )
                }
            }
        } catch (error: OrtException) {
            throw IllegalStateException("ONNX inference ล้มเหลว: ${error.message}", error)
        }
    }

    /**
     * The tensor is right-padded to a multiple of 16 columns; timesteps that only see the
     * padding must not be decoded. Mirrors `T = ceil(validWidth / tensorWidth * T)` in
     * the Python reference.
     */
    private fun computeValidSteps(totalSteps: Int, prepared: LinePreprocessor.Prepared): Int {
        if (totalSteps <= 0) return 0
        if (prepared.validWidth >= prepared.tensorWidth) return totalSteps
        val ratio = prepared.validWidth.toFloat() / prepared.tensorWidth.toFloat()
        val steps = ceil(totalSteps * ratio).toInt()
        return steps.coerceIn(1, totalSteps)
    }

    /**
     * Blocks until an in-flight [recognize] finishes, then releases the native session.
     * Synchronising with the same monitor prevents `session.run` from touching freed memory.
     */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { session.close() }
            .onFailure { Log.w(TAG, "ปิด session ไม่สำเร็จ", it) }
        runCatching { sessionOptions.close() }
            .onFailure { Log.w(TAG, "ปิด session options ไม่สำเร็จ", it) }
        // OrtEnvironment is a process-wide singleton; never close it here.
    }

    companion object {
        private const val TAG = "AksonRecognition"

        private const val MIN_MODEL_BYTES = 1024
        private val DEFAULT_INPUT_SHAPE = longArrayOf(1, 3, 48, -1)
        private const val DEFAULT_UPSIDE_DOWN_MARGIN = 0.05f

        /** Small fixed thread count: realtime recognition must leave CPU for ML Kit. */
        private val INFERENCE_THREADS: Int =
            Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        /** Exposed for logging/tests. */
        fun describeDecoded(decoded: DecodedText): String =
            "chars=${decoded.characterCount} conf=${decoded.confidence}"
    }
}
