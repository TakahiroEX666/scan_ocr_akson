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

/**
 * **Detection only.** ML Kit is used purely to find the bounding box of every text line.
 *
 * The strings ML Kit produces (`Text.text`, `TextBlock.text`, `Text.Line.text`) are
 * intentionally never returned: Thai recognition is the job of `rec.onnx`. Using the
 * bundled Latin recognizer keeps the download/unbundled-model question out of scope while
 * still giving us line geometry.
 */
class MlKitTextDetector : Closeable {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /**
     * @param bitmap an **upright** bitmap (rotation already applied).
     * @return line bounding boxes in bitmap pixel coordinates, at most [maxLines].
     */
    suspend fun detectLineBoxes(
        bitmap: Bitmap,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): List<LineBox> = withContext(Dispatchers.Default) {
        val boxes = ArrayList<LineBox>(maxLines)
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text: Text = recognizer.process(image).await()

            for (block in text.textBlocks) {
                for (line in block.lines) {
                    // Never crash on a null bounding box: just skip the line.
                    val rect = line.boundingBox ?: continue
                    if (rect.width() <= 0 || rect.height() <= 0) continue
                    boxes += LineBox(rect.left, rect.top, rect.right, rect.bottom)
                    if (boxes.size >= maxLines) return@withContext boxes
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "ML Kit detection ล้มเหลว", error)
        }
        boxes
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
