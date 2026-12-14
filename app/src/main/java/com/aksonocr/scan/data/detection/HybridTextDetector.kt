package com.aksonocr.scan.data.detection

import android.graphics.Bitmap
import android.util.Log
import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.pipeline.BoxMerge
import com.aksonocr.scan.pipeline.BoxSanity
import java.io.Closeable

/**
 * Chooses how to find text boxes, per scenario (`DetectMode`).
 *
 * * [DetectMode.ML_KIT] — live camera frames: ML Kit only, so the preview keeps its frame rate.
 * * [DetectMode.ONNX] — stills: the DB detector, which returns scored polygon-quality boxes.
 * * [DetectMode.HYBRID] — stills that matter most: the DB detector first, then ML Kit for whatever
 *   it missed. On the lab slips ML Kit read 20+ lines per slip but dropped a printed name twice,
 *   so a second opinion is worth its latency for a single slip.
 *
 * When the ONNX model is not installed, every mode falls back to ML Kit and says so in [lastMode].
 */
class HybridTextDetector(
    mlKit: MlKitTextDetector? = null,
    private val onnx: OnnxDbTextDetector? = null,
) : Closeable {

    /**
     * ML Kit is built only when a pass really needs it.
     *
     * It used to be constructed with the detector, which loaded the Latin recognizer on every app
     * start (and on every lab run) even while ML Kit was switched off — pure start-up cost and
     * memory for nothing.
     */
    private val kitDelegate = lazy { mlKit ?: MlKitTextDetector() }
    private val kit: MlKitTextDetector
        get() {
            kitUsed = true
            return kitDelegate.value
        }

    @Volatile
    private var kitUsed = false

    /** The mode actually used for the last call, after the model availability check. */
    @Volatile
    var lastMode: DetectMode = DetectMode.ML_KIT
        private set

    val hasOnnx: Boolean get() = onnx != null

    fun onnxInfo(): String = onnx?.info ?: ""

    suspend fun detectLineBoxes(
        bitmap: Bitmap,
        maxLines: Int,
        mode: DetectMode,
    ): DetectionResult {
        val dbDetector = onnx
        // The null check has to be its own statement: a `when` branch does not smart cast the
        // nullable for the branches that follow it.
        if (dbDetector == null || mode == DetectMode.ML_KIT) {
            lastMode = DetectMode.ML_KIT
            val boxes = kit.detectLineBoxes(bitmap, maxLines)
            return boxes.copy(mlkitBoxes = boxes.boxes.size)
        }
        lastMode = mode

        return when (mode) {
            DetectMode.ONNX -> {
                // **ONNX only** while the detector is being fixed: ML Kit no longer decides or
                // rescues anything here, so a lab run measures the DB detector and nothing else.
                // An empty result is reported as-is (the page then has no boxes on purpose).
                dbDetector.detect(bitmap, maxLines).let { primary ->
                    DetectionResult(
                        boxes = primary.boxes,
                        failure = primary.failure,
                        onnxBoxes = primary.boxes.size,
                        inputWidth = primary.inputWidth,
                        inputHeight = primary.inputHeight,
                        diagnostics = primary.diagnostics,
                    )
                }
            }

            DetectMode.HYBRID -> {
                val primary = dbDetector.detect(bitmap, maxLines)
                val secondary = kit.detectLineBoxes(bitmap, maxLines)
                // Final guard: whatever an engine returned, a box covering the whole page is a
                // detector failure and would swallow the other engine's boxes.
                val sanitized = BoxSanity.filter(
                    merge(primary.boxes, secondary.boxes, maxLines),
                    bitmap.width,
                    bitmap.height,
                )
                val merged = sanitized.boxes
                DetectionResult(
                    boxes = merged,
                    failure = primary.failure ?: secondary.failure,
                    onnxBoxes = primary.boxes.size,
                    mlkitBoxes = secondary.boxes.size,
                    inputWidth = primary.inputWidth,
                    inputHeight = primary.inputHeight,
                    diagnostics = primary.diagnostics,
                )
            }

            // Unreachable: ML Kit was handled above. Present so the `when` stays exhaustive.
            DetectMode.ML_KIT -> kit.detectLineBoxes(bitmap, maxLines)
        }
    }

    /**
     * Keeps every DB box and adds the ML Kit boxes that do not overlap one, so a line found by both
     * is only read once (recognizing it twice would duplicate it in the transcript).
     */
    fun merge(primary: List<LineBox>, secondary: List<LineBox>, maxLines: Int): List<LineBox> =
        BoxMerge.union(primary, secondary, maxLines)

    override fun close() {
        if (kitUsed) {
            runCatching { kit.close() }
                .onFailure { Log.w(TAG, "ปิด ML Kit detector ไม่สำเร็จ", it) }
        }
        runCatching { onnx?.close() }
            .onFailure { Log.w(TAG, "ปิด ONNX detector ไม่สำเร็จ", it) }
    }

    private companion object {
        private const val TAG = "HybridTextDetector"
    }
}
