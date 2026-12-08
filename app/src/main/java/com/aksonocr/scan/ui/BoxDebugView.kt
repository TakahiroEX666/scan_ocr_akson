package com.aksonocr.scan.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.aksonocr.scan.pipeline.BoxArtifact
import com.aksonocr.scan.pipeline.PageArtifact
import com.aksonocr.scan.pipeline.RecordDraft
import kotlin.math.min

/**
 * Draws the OCR line boxes over the slip image, coloured by the role each line played in the
 * record (amount, date, payee, sender, masked account, reference).
 *
 * This is the "why did it decide that" view: a wrong amount is almost always a box that sits
 * somewhere unexpected, and a missing field is a line that was never boxed at all — both are
 * instantly visible here and invisible in a text log.
 */
class BoxDebugView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private var lines: List<BoxLine> = emptyList()
    private var emptyBoxes: List<BoxArtifact> = emptyList()

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    /** Detected-but-empty boxes: thinner and red, so they read as "nothing here". */
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    /** One drawable line box, already resolved to a colour. */
    data class BoxLine(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val color: Int,
        val confidence: Float,
    )

    fun setData(bitmap: Bitmap?, page: PageArtifact?, record: RecordDraft?) {
        this.bitmap = bitmap
        this.lines = buildLines(page, record)
        this.emptyBoxes = page?.emptyBoxes.orEmpty()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        if (image.isRecycled || width == 0 || height == 0) return

        val scale = min(width.toFloat() / image.width, height.toFloat() / image.height)
        val drawnWidth = image.width * scale
        val drawnHeight = image.height * scale
        val offsetX = (width - drawnWidth) / 2f
        val offsetY = (height - drawnHeight) / 2f

        canvas.drawBitmap(
            image,
            null,
            RectF(offsetX, offsetY, offsetX + drawnWidth, offsetY + drawnHeight),
            bitmapPaint,
        )

        for (line in lines) {
            boxPaint.color = line.color
            canvas.drawRect(
                offsetX + line.left * scale,
                offsetY + line.top * scale,
                offsetX + line.right * scale,
                offsetY + line.bottom * scale,
                boxPaint,
            )
        }

        // Boxes the detector returned but the recognizer could not read: drawn in red so a missing
        // name shows up as "here, but unreadable" instead of "nowhere".
        emptyPaint.color = COLOR_EMPTY
        for (box in emptyBoxes) {
            canvas.drawRect(
                offsetX + box.left * scale,
                offsetY + box.top * scale,
                offsetX + box.right * scale,
                offsetY + box.bottom * scale,
                emptyPaint,
            )
        }
    }

    /**
     * Resolves the record's provenance back to the line boxes.
     *
     * Provenance indexes the *non-blank normalized* lines (that is what the extractor sees), so the
     * same filter is applied here; using `page.lines` directly would highlight the wrong row as
     * soon as one line came back empty.
     */
    private fun buildLines(page: PageArtifact?, record: RecordDraft?): List<BoxLine> {
        if (page == null) return emptyList()
        val visible = page.lines.filter { line ->
            val text = if (line.normalized.isEmpty()) line.text else line.normalized
            text.isNotBlank()
        }
        val roles = HashMap<Int, Int>()
        if (record != null) {
            record.amount.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_AMOUNT }
            record.fee.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_AMOUNT }
            record.dateIso.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_DATE }
            record.payee.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_PAYEE }
            record.sender.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_SENDER }
            record.accountLast4.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_MASK }
            record.ref.provenance?.lineIndex?.let { if (it >= 0) roles[it] = COLOR_REF }
        }
        return visible.mapIndexed { index, line ->
            BoxLine(
                text = line.text,
                left = line.box.left,
                top = line.box.top,
                right = line.box.right,
                bottom = line.box.bottom,
                color = roles[index] ?: COLOR_OTHER,
                confidence = line.confidence,
            )
        }
    }

    companion object {
        const val COLOR_AMOUNT = 0xFF2ECC71.toInt()
        const val COLOR_DATE = 0xFF3498DB.toInt()
        const val COLOR_PAYEE = 0xFFE91E63.toInt()
        const val COLOR_SENDER = 0xFF00BCD4.toInt()
        const val COLOR_MASK = 0xFFFF9800.toInt()
        const val COLOR_REF = 0xFFFFEB3B.toInt()
        const val COLOR_OTHER = 0x88FFFFFF.toInt()
        /** A box the detector found but the recognizer returned nothing for. */
        const val COLOR_EMPTY = 0xFFFF1744.toInt()

        /** Colour legend, in the order the fields appear in a record. */
        val LEGEND: List<Pair<String, Int>> = listOf(
            "ยอด" to COLOR_AMOUNT,
            "วันที่" to COLOR_DATE,
            "ผู้รับ" to COLOR_PAYEE,
            "ผู้โอน" to COLOR_SENDER,
            "บัญชี" to COLOR_MASK,
            "อ้างอิง" to COLOR_REF,
            "อื่น ๆ" to Color.WHITE,
            "กล่องว่าง" to COLOR_EMPTY,
        )
    }
}
