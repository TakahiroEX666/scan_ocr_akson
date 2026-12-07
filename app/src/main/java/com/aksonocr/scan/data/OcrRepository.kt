package com.aksonocr.scan.data

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.aksonocr.scan.BuildConfig
import com.aksonocr.scan.data.detection.MlKitTextDetector
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.data.recognition.AksonRecognitionEngine
import com.aksonocr.scan.data.recognition.RecognitionEngine
import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.domain.OcrResult
import com.aksonocr.scan.domain.RecognizedLine
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.Locale
import kotlin.math.sqrt

/**
 * Single entry point of the OCR pipeline:
 *
 * ```
 * upright Bitmap
 *   -> (optional) centred ROI crop for realtime frames + upscale for detection
 *   -> MlKitTextDetector      (bounding boxes only)
 *   -> map boxes back to the full bitmap
 *   -> reading-order sort     (top->bottom, left->right per row)
 *   -> crop + OCR padding     (25 % above / 20 % below, 15 % sideways of the box height)
 *   -> AksonRecognitionEngine (rec.onnx, Thai recognition)
 *   -> OcrResult
 * ```
 *
 * Detection tuning is based on the reference implementation that reads Thai reliably
 * (OpenJot `AksonLocalOcr.kt` + `MooJotScanner.kt`): crop the text region and let ML Kit see
 * glyphs at roughly the size of a 1400–1600 px wide photo, then crop the recognizer input
 * from the **original** pixels so no detail is lost.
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
     * @param useRoi crop the centred guide area before detection. Use it for realtime
     *   frames, where the page occupies only part of the frame and its glyphs are small.
     */
    suspend fun recognize(
        bitmap: Bitmap,
        mode: ScanMode,
        upsideDownCheck: Boolean = false,
        useRoi: Boolean = false,
    ): OcrResult = withContext(Dispatchers.Default + CoroutineName("ocr-pipeline")) {
        val startedAt = SystemClock.elapsedRealtime()
        val maxLines = if (mode == ScanMode.ID_CARD) MAX_ID_CARD_LINES else MAX_DOCUMENT_LINES

        var boxes = runDetection(bitmap, mode, useRoi, REALTIME_DETECTION_TARGET_WIDTH, maxLines)
        if (boxes.isEmpty()) {
            // Second attempt: whole frame, larger. Recovers thin/small text, ID cards lying
            // outside the guide and images where the guide crop cut the content.
            boxes = runDetection(bitmap, mode, useRoi = false, FALLBACK_DETECTION_TARGET_WIDTH, maxLines)
        }
        Log.d(TAG, "detect ${bitmap.width}x${bitmap.height} roi=$useRoi boxes=${boxes.size}")

        val ordered = LineAggregator.sortReadingOrder(boxes)
        val recognized = ArrayList<RecognizedLine>(ordered.size)

        for (box in ordered) {
            val padded = box.paddedForRecognition(bitmap.width, bitmap.height)
            if (padded.height < MIN_LINE_HEIGHT || padded.width < MIN_LINE_WIDTH) continue

            val crop = BitmapUtils.crop(bitmap, padded) ?: continue
            try {
                // Resolved per line: if the model was re-imported mid-scan, the remaining lines
                // simply use the new engine instead of failing on a closed session.
                val recognition = engineOrCreate().recognize(crop, upsideDownCheck)
                if (recognition.text.isNotBlank()) {
                    val line = RecognizedLine(
                        text = recognition.text.trim(),
                        confidence = recognition.confidence,
                        box = padded,
                        upsideDown = recognition.upsideDown,
                    )
                    recognized += line
                    if (BuildConfig.DEBUG) {
                        Log.d(
                            TAG,
                            String.format(
                                Locale.US,
                                "line conf=%.3f box=%s text=%s",
                                line.confidence,
                                padded,
                                line.text,
                            ),
                        )
                    }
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
        val duration = SystemClock.elapsedRealtime() - startedAt
        Log.d(
            TAG,
            String.format(
                Locale.US,
                "ocr %dx%d lines=%d avg=%.3f %dms",
                bitmap.width,
                bitmap.height,
                recognized.size,
                average,
                duration,
            ),
        )

        OcrResult(
            mode = mode,
            text = text,
            lines = recognized,
            averageConfidence = average,
            lowConfidence = recognized.isEmpty() || average < LOW_CONFIDENCE_THRESHOLD,
            durationMs = duration,
        )
    }

    // ---------------------------------------------------------------- detection helpers

    /**
     * Runs ML Kit on a (possibly cropped + upscaled) copy and returns boxes in the
     * coordinate system of [source], so the recognizer always crops original pixels.
     */
    private suspend fun runDetection(
        source: Bitmap,
        mode: ScanMode,
        useRoi: Boolean,
        targetWidth: Int,
        maxLines: Int,
    ): List<LineBox> {
        val input = buildDetectionInput(source, mode, useRoi, targetWidth)
        return try {
            detector.detectLineBoxes(input.bitmap, maxLines).map { input.mapToSource(it) }
        } finally {
            if (input.ownsBitmap) input.bitmap.recycle()
        }
    }

    private fun buildDetectionInput(
        source: Bitmap,
        mode: ScanMode,
        useRoi: Boolean,
        targetWidth: Int,
    ): DetectionInput {
        var offsetX = 0
        var offsetY = 0
        var region: Bitmap = source
        var ownsRegion = false

        if (useRoi) {
            // The guide overlay is centred, so a centred ROI with the same aspect ratio
            // approximates it without needing PreviewView -> bitmap coordinate mapping.
            val ratio = if (mode == ScanMode.ID_CARD) ID_CARD_ASPECT_RATIO else DOCUMENT_ASPECT_RATIO
            val roiWidth = (source.width * ROI_WIDTH_RATIO).toInt().coerceAtLeast(1)
            val roiHeight = (roiWidth / ratio).toInt().coerceIn(1, source.height)
            val left = ((source.width - roiWidth) / 2).coerceAtLeast(0)
            val top = ((source.height - roiHeight) / 2).coerceAtLeast(0)
            val cropped = BitmapUtils.crop(
                source,
                LineBox(left, top, left + roiWidth, top + roiHeight),
            )
            if (cropped != null) {
                region = cropped
                ownsRegion = true
                offsetX = left
                offsetY = top
            }
        }

        val pixelBudgetScale = sqrt(
            MAX_DETECTION_PIXELS.toDouble() /
                (region.width.toDouble() * region.height.toDouble()).coerceAtLeast(1.0),
        ).toFloat()
        val requestedScale = if (region.width < targetWidth) {
            targetWidth.toFloat() / region.width.toFloat()
        } else {
            1f
        }
        val scale = requestedScale
            .coerceIn(1f, MAX_UPSCALE)
            .coerceAtMost(pixelBudgetScale.coerceAtLeast(1f))

        if (scale <= 1.01f) {
            return DetectionInput(region, ownsRegion, offsetX, offsetY, 1f)
        }

        val scaledWidth = (region.width * scale).toInt().coerceAtLeast(1)
        val scaledHeight = (region.height * scale).toInt().coerceAtLeast(1)
        val scaled = runCatching {
            Bitmap.createScaledBitmap(region, scaledWidth, scaledHeight, true)
        }.getOrNull() ?: return DetectionInput(region, ownsRegion, offsetX, offsetY, 1f)

        if (ownsRegion && scaled !== region) region.recycle()
        return DetectionInput(scaled, ownsBitmap = true, offsetX, offsetY, scale)
    }

    /**
     * @param bitmap what ML Kit sees.
     * @param ownsBitmap true when [bitmap] must be recycled after detection.
     */
    private class DetectionInput(
        val bitmap: Bitmap,
        val ownsBitmap: Boolean,
        private val offsetX: Int,
        private val offsetY: Int,
        private val scale: Float,
    ) {
        fun mapToSource(box: LineBox): LineBox = LineBox(
            left = (box.left / scale).toInt() + offsetX,
            top = (box.top / scale).toInt() + offsetY,
            right = (box.right / scale).toInt() + offsetX,
            bottom = (box.bottom / scale).toInt() + offsetY,
        )
    }

    // ---------------------------------------------------------------- engine lifecycle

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

        /** Guide frame ratio, kept in sync with `GuideOverlayView`. */
        const val ROI_WIDTH_RATIO = 0.92f
        const val ID_CARD_ASPECT_RATIO = 1.586f
        const val DOCUMENT_ASPECT_RATIO = 1.414f

        /** Target width for the bitmap handed to ML Kit (reference app uses ~1400 px). */
        const val REALTIME_DETECTION_TARGET_WIDTH = 1600
        const val FALLBACK_DETECTION_TARGET_WIDTH = 2000
        const val MAX_UPSCALE = 2.5f
        const val MAX_DETECTION_PIXELS = 6_000_000L

        const val MIN_LINE_HEIGHT = 8
        const val MIN_LINE_WIDTH = 12

        const val MAX_DOCUMENT_LINES = 32
        const val MAX_ID_CARD_LINES = 32

        /** Below this mean character probability the result is flagged "needs review". */
        const val LOW_CONFIDENCE_THRESHOLD = 0.75f
    }
}
