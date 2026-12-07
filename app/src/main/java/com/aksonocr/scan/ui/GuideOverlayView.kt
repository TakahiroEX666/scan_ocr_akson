package com.aksonocr.scan.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.aksonocr.scan.domain.ScanMode

/**
 * Dimmed overlay with a guide frame for the document / ID card.
 *
 * Aspect ratio follows the mode: 1.586 (ID card, ISO/IEC 7810 ID-1) or 1.414 (A4 portrait).
 * Everything outside the frame is dimmed with four rectangles so no `Region.Op` clipping
 * (deprecated) is needed.
 */
class GuideOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var mode: ScanMode = ScanMode.DOCUMENT
        set(value) {
            if (field == value) return
            field = value
            updateFrame(width, height)
            invalidate()
        }

    private val frameRect = RectF()

    private val dimPaint = Paint().apply {
        color = Color.argb(140, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        updateFrame(width, height)
    }

    private fun updateFrame(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val frameWidth = width * FRAME_WIDTH_RATIO
        val frameHeight = when (mode) {
            // Card is landscape: 1.586 : 1 (width : height)
            ScanMode.ID_CARD -> frameWidth / ID_CARD_RATIO
            // A4 portrait: height = 1.414 x width
            ScanMode.DOCUMENT -> frameWidth * A4_HEIGHT_RATIO
        }
        val left = (width - frameWidth) / 2f
        val top = (height - frameHeight) / 2f - height * VERTICAL_OFFSET_RATIO
        frameRect.set(left, top, left + frameWidth, top + frameHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frameRect.isEmpty) return

        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()

        canvas.drawRect(0f, 0f, viewWidth, frameRect.top, dimPaint)
        canvas.drawRect(0f, frameRect.bottom, viewWidth, viewHeight, dimPaint)
        canvas.drawRect(0f, frameRect.top, frameRect.left, frameRect.bottom, dimPaint)
        canvas.drawRect(frameRect.right, frameRect.top, viewWidth, frameRect.bottom, dimPaint)

        val radius = dp(18f)
        canvas.drawRoundRect(frameRect, radius, radius, borderPaint)
        drawCorners(canvas)
    }

    private fun drawCorners(canvas: Canvas) {
        val length = minOf(frameRect.width(), frameRect.height()) * CORNER_LENGTH_RATIO
        val left = frameRect.left
        val top = frameRect.top
        val right = frameRect.right
        val bottom = frameRect.bottom

        // top-left
        canvas.drawLine(left, top + length, left, top, cornerPaint)
        canvas.drawLine(left, top, left + length, top, cornerPaint)
        // top-right
        canvas.drawLine(right - length, top, right, top, cornerPaint)
        canvas.drawLine(right, top, right, top + length, cornerPaint)
        // bottom-right
        canvas.drawLine(right, bottom - length, right, bottom, cornerPaint)
        canvas.drawLine(right, bottom, right - length, bottom, cornerPaint)
        // bottom-left
        canvas.drawLine(left + length, bottom, left, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left, bottom - length, cornerPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val FRAME_WIDTH_RATIO = 0.86f
        const val VERTICAL_OFFSET_RATIO = 0.06f
        const val CORNER_LENGTH_RATIO = 0.12f

        /** ISO/IEC 7810 ID-1: width / height. */
        const val ID_CARD_RATIO = 1.586f

        /** A4 portrait: height / width. */
        const val A4_HEIGHT_RATIO = 1.414f
    }
}
