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
import java.nio.FloatBuffer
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
 * Not thread safe by itself: [recognize] and [close] share one monitor, so the native
 * session is never used after it was closed and two runs never overlap.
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
    private val sessionOptions: OrtSession.SessionOptions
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

        sessionOptions = OrtSession.SessionOptions()
        session = try {
            sessionOptions.setIntraOpNumThreads(INFERENCE_THREADS)
            sessionOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            environment.createSession(modelBytes, sessionOptions)
        } catch (error: OrtException) {
            runCatching { sessionOptions.close() }
            throw IllegalStateException("โหลด rec.onnx ไม่สำเร็จ: ${error.message}", error)
        }

        // Read the real metadata instead of assuming [1,3,48,W]. If anything here fails we
        // must release the native objects we already created.
        val metadata = try {
            readMetadata(session)
        } catch (error: Throwable) {
            runCatching { session.close() }
            runCatching { sessionOptions.close() }
            throw error
        }

        inputName = metadata.inputName
        outputName = metadata.outputName
        inputShape = metadata.inputShape
        val prepared = try {
            LinePreprocessor(
                inputHeight = metadata.height,
                channels = metadata.channels,
                maxInputWidth = metadata.maxWidth,
                fixedTensorWidth = metadata.fixedWidth,
            ) to decoderFactory(charset, blankIndex)
        } catch (error: Throwable) {
            runCatching { session.close() }
            runCatching { sessionOptions.close() }
            throw error
        }
        preprocessor = prepared.first
        decoder = prepared.second

        info = buildString {
            append("rec.onnx input=").append(inputName)
            append(' ').append(inputShape.contentToString())
            append(" type=").append(metadata.typeName)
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
            // FloatBuffer overload is the only shape-aware API that accepts a FloatArray.
            val buffer = FloatBuffer.wrap(prepared.data)
            OnnxTensor.createTensor(environment, buffer, shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    // Prefer the metadata output name, fall back to the first output.
                    val output: Any? = result.get(outputName).orElse(null) ?: result.get(0)
                    if (output !is OnnxTensor) {
                        throw IllegalStateException("output ของ rec.onnx ไม่ใช่ tensor")
                    }

                    val outputShape = output.getInfo().shape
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
     * The tensor is right-padded (or, for a fixed-width export, exactly sized); timesteps that
     * only see the padding must not be decoded. Mirrors `T = ceil(validWidth / tensorWidth * T)`
     * in the Python reference.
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

    private data class Metadata(
        val inputName: String,
        val outputName: String,
        val inputShape: LongArray,
        val typeName: String,
        val channels: Int,
        val height: Int,
        val maxWidth: Int,
        val fixedWidth: Int?,
    )

    private fun readMetadata(session: OrtSession): Metadata {
        val inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("โมเดลไม่มี input")
        val outputName = session.outputNames.firstOrNull()
            ?: throw IllegalStateException("โมเดลไม่มี output")

        // NodeInfo exposes `info: ValueInfo`; for tensors that instance is a TensorInfo.
        val tensorInfo = session.inputInfo[inputName]?.info as? TensorInfo
        val shape = tensorInfo?.shape ?: DEFAULT_INPUT_SHAPE

        val channels = shape.getOrNull(1)?.takeIf { it in 1L..4L }?.toInt()
            ?: LinePreprocessor.DEFAULT_CHANNELS
        val height = shape.getOrNull(2)?.takeIf { it in 8L..256L }?.toInt()
            ?: LinePreprocessor.DEFAULT_INPUT_HEIGHT

        // A static width (e.g. 320 or 1600) must be fed exactly, otherwise every run fails.
        val fixedWidth = shape.getOrNull(3)
            ?.takeIf { it > 0 }
            ?.toInt()
            ?.coerceIn(LinePreprocessor.DEFAULT_MIN_INPUT_WIDTH, MAX_MODEL_WIDTH)
        val maxWidth = fixedWidth
            ?: LinePreprocessor.DEFAULT_MAX_INPUT_WIDTH.coerceAtMost(MAX_MODEL_WIDTH)

        return Metadata(
            inputName = inputName,
            outputName = outputName,
            inputShape = shape,
            typeName = tensorInfo?.type?.name ?: "FLOAT",
            channels = channels,
            height = height,
            maxWidth = maxWidth,
            fixedWidth = fixedWidth,
        )
    }

    companion object {
        private const val TAG = "AksonRecognition"

        private const val MIN_MODEL_BYTES = 1024

        /** Guard against a broken export declaring a gigantic static width. */
        private const val MAX_MODEL_WIDTH = 4096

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
