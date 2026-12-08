package com.aksonocr.scan.data.detection

import android.graphics.Bitmap
import android.util.Log
import com.aksonocr.scan.domain.LineBox
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.Closeable

/** Result of one detection pass: boxes, and why they might be missing. */
data class DetectionResult(
    val boxes: List<LineBox> = emptyList(),
    /** Non-null when the detector itself failed (as opposed to "this image has no text"). */
    val failure: String? = null,
    /** How many boxes the DB detector contributed (0 when it did not run). */
    val onnxBoxes: Int = 0,
    /** How many boxes ML Kit contributed (0 when it did not run). */
    val mlkitBoxes: Int = 0,
    /**
     * The tensor size the DB detector fed its model (0 when it did not run). Recorded because a
     * missed line only ever showed up as "the name is not in the text": without the input size you
     * cannot tell "the model looked and found nothing" from "the model was fed the wrong image".
     */
    val inputWidth: Int = 0,
    val inputHeight: Int = 0,
    /**
     * Free-text diagnostic from the detector (probability-map statistics, dropped boxes).
     *
     * Exported into the page's `errors` so a lab run answers "is the map wrong, or are the
     * thresholds wrong?" without rebuilding a UI.
     */
    val diagnostics: String = "",
)

/**
 * **Detection only.** ML Kit is used purely to find the bounding box of every text line.
 *
 * The strings ML Kit produces (`Text.text`, `TextBlock.text`, `Text.Line.text`) are
 * intentionally never returned: Thai recognition is the job of `rec.onnx`. Using the
 * bundled Latin recognizer keeps the download/unbundled-model question out of scope while
 * still giving us line geometry.
 *
 * A failure is reported instead of being swallowed: "no text" and "the detector died" lead to
 * completely different fixes, and the pipeline wants to record which one happened.
 */
class MlKitTextDetector : Closeable {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /**
     * @param bitmap an **upright** bitmap (rotation already applied).
     * @param maxLines cap for this pass; stills and screenshots need far more than a frame.
     */
    suspend fun detectLineBoxes(
        bitmap: Bitmap,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): DetectionResult = withContext(Dispatchers.Default) {
        val boxes = ArrayList<LineBox>(maxLines.coerceAtMost(256))
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text: Text = recognizer.process(image).await()

            for (block in text.textBlocks) {
                for (line in block.lines) {
                    // Never crash on a null bounding box: just skip the line.
                    val rect = line.boundingBox ?: continue
                    if (rect.width() <= 0 || rect.height() <= 0) continue
                    boxes += LineBox(rect.left, rect.top, rect.right, rect.bottom)
                    if (boxes.size >= maxLines) return@withContext DetectionResult(boxes)
                }
            }
            DetectionResult(boxes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "ML Kit detection ล้มเหลว", error)
            DetectionResult(boxes, failure = error.message ?: error.javaClass.simpleName)
        }
    }

    override fun close() {
        runCatching { recognizer.close() }
            .onFailure { Log.w(TAG, "ปิด ML Kit recognizer ไม่สำเร็จ", it) }
    }

    companion object {
        private const val TAG = "MlKitTextDetector"

        /** Realtime frames only need the lines inside the guide, so cap the work. */
        const val DEFAULT_MAX_LINES = 24
    }
}
