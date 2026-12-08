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
    private val mlKit: MlKitTextDetector = MlKitTextDetector(),
    private val onnx: OnnxDbTextDetector? = null,
) : Closeable {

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
            val boxes = mlKit.detectLineBoxes(bitmap, maxLines)
            return boxes.copy(mlkitBoxes = boxes.boxes.size)
        }
        lastMode = mode

        return when (mode) {
            DetectMode.ONNX -> {
                val primary = dbDetector.detect(bitmap, maxLines)
                if (primary.boxes.isEmpty()) {
                    // A DB detector that finds nothing is either a wrong model or an empty page;
                    // ML Kit decides (and its failure is reported when both fail).
                    val fallback = mlKit.detectLineBoxes(bitmap, maxLines)
                    DetectionResult(
                        boxes = fallback.boxes,
                        failure = primary.failure ?: fallback.failure,
                        mlkitBoxes = fallback.boxes.size,
                        // Keep the size the DB detector used: it explains why it returned nothing.
                        inputWidth = primary.inputWidth,
                        inputHeight = primary.inputHeight,
                        diagnostics = primary.diagnostics,
                    )
                } else {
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
                val secondary = mlKit.detectLineBoxes(bitmap, maxLines)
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
            DetectMode.ML_KIT -> mlKit.detectLineBoxes(bitmap, maxLines)
        }
    }

    /**
     * Keeps every DB box and adds the ML Kit boxes that do not overlap one, so a line found by both
     * is only read once (recognizing it twice would duplicate it in the transcript).
     */
    fun merge(primary: List<LineBox>, secondary: List<LineBox>, maxLines: Int): List<LineBox> =
        BoxMerge.union(primary, secondary, maxLines)

    override fun close() {
        runCatching { mlKit.close() }
            .onFailure { Log.w(TAG, "ปิด ML Kit detector ไม่สำเร็จ", it) }
        runCatching { onnx?.close() }
            .onFailure { Log.w(TAG, "ปิด ONNX detector ไม่สำเร็จ", it) }
    }

    private companion object {
        private const val TAG = "HybridTextDetector"
    }
}
