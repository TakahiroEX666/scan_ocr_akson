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
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Single entry point of the OCR pipeline:
 *
 * ```
 * upright Bitmap
 *   -> (realtime) centred guide ROI + upscale so ML Kit sees big glyphs
 *   -> MlKitTextDetector      (bounding boxes only)
 *   -> map boxes back to the full bitmap
 *   -> reading-order sort     (top->bottom, left->right per row)
 *   -> crop with OCR padding  (25 % above / 20 % below, 15 % sideways of the box height)
 *   -> AksonRecognitionEngine (rec.onnx, Thai recognition)
 *   -> OcrResult
 * ```
 *
 * The detection tuning follows the reference app that reads Thai reliably (OpenJot
 * `AksonLocalOcr.kt` + `MooJotScanner.kt`): show ML Kit glyphs at roughly the size of a
 * 1400–1600 px photo, then crop the recognizer input from the **original** pixels so no
 * detail is lost.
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
     * @param upsideDownCheck also retry detection/recognition on the 180° rotated image
     *   (stills only).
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

        // A full-frame retry doubles detector cost, so it is only done where it pays off:
        // still images (already processed once) and ID cards (small, dense text).
        val allowFullFrameRetry = !useRoi || mode == ScanMode.ID_CARD

        var boxes = runDetection(bitmap, mode, useRoi, REALTIME_DETECTION_TARGET_WIDTH, maxLines)
        if (boxes.isEmpty() && allowFullFrameRetry) {
            boxes = runDetection(bitmap, mode, useRoi = false, FALLBACK_DETECTION_TARGET_WIDTH, maxLines)
        }

        // Upside-down photos: the Latin detector usually returns nothing for a rotated page,
        // so retry once on the rotated bitmap and flip the boxes back.
        var readUpsideDown = false
        if (boxes.isEmpty() && upsideDownCheck) {
            val rotated = BitmapUtils.rotate(bitmap, 180)
            if (rotated !== bitmap) {
                try {
                    val rotatedBoxes = runDetection(
                        rotated,
                        mode,
                        useRoi,
                        REALTIME_DETECTION_TARGET_WIDTH,
                        maxLines,
                    )
                    if (rotatedBoxes.isNotEmpty()) {
                        boxes = rotatedBoxes.map { flip180(it, bitmap.width, bitmap.height) }
                        readUpsideDown = true
                    }
                } finally {
                    rotated.recycle()
                }
            }
        }

        Log.d(
            TAG,
            "detect ${bitmap.width}x${bitmap.height} roi=$useRoi boxes=${boxes.size} flipped=$readUpsideDown",
        )

        val ordered = LineAggregator.sortReadingOrder(boxes)
        val recognized = ArrayList<RecognizedLine>(ordered.size)

        for (box in ordered) {
            if (box.height < MIN_DETECTED_LINE_HEIGHT || box.width < MIN_DETECTED_LINE_WIDTH) continue

            // 25 % above / 20 % below keeps Thai tone marks inside the crop.
            val padded = box.paddedForRecognition(bitmap.width, bitmap.height)
            val crop = BitmapUtils.crop(bitmap, padded) ?: continue
            try {
                // Resolved per line: if the model was re-imported mid-scan, the remaining lines
                // simply use the new engine instead of failing on a closed session.
                val recognition = engineOrCreate().recognize(crop, upsideDownCheck || readUpsideDown)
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
        var detectionFinished = false
        return try {
            val boxes = detector.detectLineBoxes(input.bitmap, maxLines)
            detectionFinished = true
            boxes.map { input.mapToSource(it) }
        } finally {
            // Only free when ML Kit's task really finished: cancelling `await()` does not
            // cancel the task itself, and it may still be reading the pixels.
            if (detectionFinished && input.ownsBitmap) input.bitmap.recycle()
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
            // Mirrors GuideOverlayView: centred, 86 % wide, A4 portrait for documents and
            // 1.586:1 (w/h) for ID cards, shifted up by 6 % of the height like the overlay.
            val roiWidth = (source.width * ROI_WIDTH_RATIO).toInt().coerceAtLeast(1)
            val roiHeight = if (mode == ScanMode.ID_CARD) {
                (roiWidth / ID_CARD_ASPECT_RATIO).toInt()
            } else {
                (roiWidth * DOCUMENT_HEIGHT_RATIO).toInt()
            }.coerceIn(1, source.height)

            val left = ((source.width - roiWidth) / 2).coerceAtLeast(0)
            val centeredTop = ((source.height - roiHeight) / 2 - source.height * ROI_VERTICAL_OFFSET_RATIO)
                .toInt()
                .coerceIn(0, (source.height - roiHeight).coerceAtLeast(0))

            val cropped = BitmapUtils.crop(
                source,
                LineBox(left, centeredTop, left + roiWidth, centeredTop + roiHeight),
            )
            if (cropped != null) {
                region = cropped
                ownsRegion = true
                offsetX = left
                offsetY = centeredTop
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
        return DetectionInput(
            bitmap = scaled,
            ownsBitmap = scaled !== source,
            offsetX = offsetX,
            offsetY = offsetY,
            scale = scale,
        )
    }

    /** Mirrors a box that was found on the 180° rotated image back onto the original. */
    private fun flip180(box: LineBox, imageWidth: Int, imageHeight: Int): LineBox = LineBox(
        left = (imageWidth - box.right).coerceIn(0, imageWidth),
        top = (imageHeight - box.bottom).coerceIn(0, imageHeight),
        right = (imageWidth - box.left).coerceIn(0, imageWidth),
        bottom = (imageHeight - box.top).coerceIn(0, imageHeight),
    )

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
            // Round outward so the mapped box never loses a pixel to truncation.
            right = ceil(box.right / scale).toInt() + offsetX,
            bottom = ceil(box.bottom / scale).toInt() + offsetY,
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

        /** Kept in sync with `GuideOverlayView` (86 % wide, shifted up by 6 % of the height). */
        const val ROI_WIDTH_RATIO = 0.86f
        const val ROI_VERTICAL_OFFSET_RATIO = 0.06f

        /** ISO/IEC 7810 ID-1 card: width / height. */
        const val ID_CARD_ASPECT_RATIO = 1.586f

        /** A4 portrait: height / width. */
        const val DOCUMENT_HEIGHT_RATIO = 1.414f

        /** Target width for the bitmap handed to ML Kit (reference app uses ~1400 px). */
        const val REALTIME_DETECTION_TARGET_WIDTH = 1600
        const val FALLBACK_DETECTION_TARGET_WIDTH = 2000
        const val MAX_UPSCALE = 2.5f

        /** Keeps a single detection pass under ~16 MB of ARGB_8888. */
        const val MAX_DETECTION_PIXELS = 4_000_000L

        const val MIN_DETECTED_LINE_HEIGHT = 6
        const val MIN_DETECTED_LINE_WIDTH = 10

        const val MAX_DOCUMENT_LINES = 32
        const val MAX_ID_CARD_LINES = 32

        /** Below this mean character probability the result is flagged "needs review". */
        const val LOW_CONFIDENCE_THRESHOLD = 0.75f
    }
}
