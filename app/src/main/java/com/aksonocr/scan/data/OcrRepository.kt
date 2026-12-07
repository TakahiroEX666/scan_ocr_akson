package com.aksonocr.scan.data

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.aksonocr.scan.data.detection.MlKitTextDetector
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.data.recognition.AksonRecognitionEngine
import com.aksonocr.scan.data.recognition.RecognitionEngine
import com.aksonocr.scan.domain.OcrResult
import com.aksonocr.scan.domain.RecognizedLine
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * Single entry point of the OCR pipeline:
 *
 * ```
 * upright Bitmap
 *   -> MlKitTextDetector      (bounding boxes only)
 *   -> reading-order sort     (top->bottom, left->right per row)
 *   -> crop + pad
 *   -> AksonRecognitionEngine (rec.onnx, Thai recognition)
 *   -> OcrResult
 * ```
 *
 * The engine (and its ONNX session) is created lazily, exactly once, and reused for every
 * frame / image.
 */
class OcrRepository(
    private val modelRepository: ModelRepository,
    private val detector: MlKitTextDetector = MlKitTextDetector(),
) : Closeable {

    @Volatile
    private var engine: AksonRecognitionEngine? = null
    private val engineLock = Any()

    val isModelReady: Boolean get() = modelRepository.status().ready

    fun modelDirectoryPath(): String = modelRepository.modelDirectory().absolutePath

    /**
     * Runs detection + recognition on an **upright** bitmap.
     *
     * @param upsideDownCheck also try the 180° rotated crop (stills only).
     */
    suspend fun recognize(
        bitmap: Bitmap,
        mode: ScanMode,
        upsideDownCheck: Boolean = false,
    ): OcrResult = withContext(Dispatchers.Default + CoroutineName("ocr-pipeline")) {
        val startedAt = SystemClock.elapsedRealtime()
        val maxLines = if (mode == ScanMode.ID_CARD) MAX_ID_CARD_LINES else MAX_DOCUMENT_LINES

        val boxes = detector.detectLineBoxes(bitmap, maxLines)
        val ordered = LineAggregator.sortReadingOrder(boxes)
        val recognized = ArrayList<RecognizedLine>(ordered.size)

        for (box in ordered) {
            // 12 % padding keeps Thai tone marks / ascenders inside the crop.
            val padded = box.padded(PADDING_RATIO, bitmap.width, bitmap.height)
            if (padded.height < MIN_LINE_HEIGHT || padded.width < MIN_LINE_WIDTH) continue

            val crop = BitmapUtils.crop(bitmap, padded) ?: continue
            try {
                // Resolved per line: if the model was re-imported mid-scan, the remaining lines
                // simply use the new engine instead of failing on a closed session.
                val recognition = engineOrCreate().recognize(crop, upsideDownCheck)
                if (recognition.text.isNotBlank()) {
                    recognized += RecognizedLine(
                        text = recognition.text.trim(),
                        confidence = recognition.confidence,
                        box = padded,
                        upsideDown = recognition.upsideDown,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // One broken crop must never kill the whole scan.
                Log.w(TAG, "อ่านบรรทัดล้มเหลว box=$padded", error)
            } finally {
                crop.recycle()
            }
        }

        val text = LineAggregator.join(recognized)
        val average = LineAggregator.averageConfidence(recognized)
        OcrResult(
            mode = mode,
            text = text,
            lines = recognized,
            averageConfidence = average,
            lowConfidence = recognized.isEmpty() || average < LOW_CONFIDENCE_THRESHOLD,
            durationMs = SystemClock.elapsedRealtime() - startedAt,
        )
    }

    private fun engineOrCreate(): RecognitionEngine {
        engine?.let { return it }
        return synchronized(engineLock) {
            engine ?: createEngine().also {
                engine = it
                Log.i(TAG, "engine ready: ${it.info}")
            }
        }
    }

    private fun createEngine(): AksonRecognitionEngine {
        val status = modelRepository.status()
        if (!status.ready) {
            throw IllegalStateException(
                "ไม่พบไฟล์โมเดล: ${status.missingFiles.joinToString()} ใน ${status.directory.absolutePath}",
            )
        }
        val modelBytes = modelRepository.readModelBytes()
        val charset = modelRepository.readCharset()
        return AksonRecognitionEngine(modelBytes = modelBytes, charset = charset)
    }

    /** Drops the ONNX session so a re-imported model is picked up on the next scan. */
    fun releaseEngine() {
        synchronized(engineLock) {
            engine?.close()
            engine = null
        }
    }

    override fun close() {
        releaseEngine()
        detector.close()
    }

    companion object {
        private const val TAG = "OcrRepository"

        /** 10–15 % is the range recommended by agent.md. */
        const val PADDING_RATIO = 0.12f

        const val MIN_LINE_HEIGHT = 10
        const val MIN_LINE_WIDTH = 16

        const val MAX_DOCUMENT_LINES = 24
        const val MAX_ID_CARD_LINES = 16

        /** Below this mean character probability the result is flagged "needs review". */
        const val LOW_CONFIDENCE_THRESHOLD = 0.75f
    }
}
