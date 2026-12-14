package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DB detector's postprocess, tested on synthetic probability maps: no Android, no ONNX.
 *
 * This is the part that decides *where* every line box is, so a mistake here silently loses whole
 * lines of a slip (which is exactly what happened with ML Kit on the lab slips).
 */
class DbDetPostProcessorTest {

    private fun map(width: Int, height: Int, fill: Float = 0.05f) = FloatArray(width * height) { fill }

    /** Sets a filled rectangle of high probability. */
    private fun FloatArray.blob(
        width: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        value: Float = 0.9f,
    ) {
        for (y in top..bottom) {
            for (x in left..right) {
                this[y * width + x] = value
            }
        }
    }

    @Test
    fun `a filled region becomes one unclipped box`() {
        val width = 40
        val height = 20
        val prob = map(width, height)
        // 3×3 region: the minimum the PP-OCR defaults keep.
        prob.blob(width, left = 10, top = 5, right = 12, bottom = 7)

        val boxes = DbDetPostProcessor.process(prob, width, height)

        assertEquals(1, boxes.size)
        val box = boxes.first()
        assertTrue(box.score > 0.8f)
        // unclip grows a 3×3 box by 3*1.5/12 = 1.125 px on each side, then rounds.
        assertEquals(9, box.left)
        assertEquals(4, box.top)
        assertEquals(13, box.right)
        assertEquals(8, box.bottom)
    }

    @Test
    fun `two regions become two boxes`() {
        val width = 40
        val height = 20
        val prob = map(width, height)
        prob.blob(width, left = 2, top = 2, right = 4, bottom = 4)
        prob.blob(width, left = 20, top = 12, right = 23, bottom = 14)

        val boxes = DbDetPostProcessor.process(prob, width, height)

        assertEquals(2, boxes.size)
        assertTrue(boxes[0].left < boxes[1].left)
    }

    @Test
    fun `float noise near zero does not trigger a sigmoid over the whole map`() {
        // The Android detector returned 0 boxes on every slip because one pixel was `-0.0000001`:
        // a strict `< 0` check sigmoided the whole map (background 0.02 -> 0.505), so every pixel
        // passed the threshold and the page collapsed into one component. The Node lab, which
        // never sigmoids, found 17 boxes on the same map.
        val width = 60
        val height = 40
        val prob = map(width, height)
        prob.blob(width, left = 8, top = 6, right = 12, bottom = 10, value = 0.9f)
        prob.blob(width, left = 30, top = 20, right = 34, bottom = 24, value = 0.9f)
        prob[0] = -1e-7f

        val boxes = DbDetPostProcessor.process(prob, width, height)

        assertEquals(2, boxes.size)
    }

    @Test
    fun `diagonal pixels stay separate components`() {
        // The reference postprocess is 4-connected. With 8-connectivity a sparse map (only a few
        // percent of pixels above the threshold) bridges diagonally into one page-wide component.
        val width = 60
        val height = 40
        val prob = map(width, height)
        prob.blob(width, left = 8, top = 6, right = 12, bottom = 10, value = 0.9f)
        prob.blob(width, left = 13, top = 11, right = 17, bottom = 15, value = 0.9f)

        val boxes = DbDetPostProcessor.process(prob, width, height)

        assertEquals(2, boxes.size)
    }

    @Test
    fun `a region below the box threshold is dropped`() {
        val width = 40
        val height = 20
        val prob = map(width, height)
        // Above the pixel threshold (0.2) but below the box threshold (0.4): noise, not text.
        prob.blob(width, left = 10, top = 5, right = 12, bottom = 7, value = 0.3f)

        assertTrue(DbDetPostProcessor.process(prob, width, height).isEmpty())
    }

    @Test
    fun `the defaults match the reference app for det_tiny`() {
        // Copied from the working reference (`Slip-Thai-Reader` DET_CONFIG): at the textbook
        // PP-OCR 0.3 / 0.6 the faint Thai names on a KBank slip were dropped.
        val defaults = DbDetPostProcessor.Config()
        assertEquals(0.2f, defaults.threshold, 1e-6f)
        assertEquals(0.4f, defaults.boxThreshold, 1e-6f)
        assertEquals(1.4f, defaults.unclipRatio, 1e-6f)
    }

    @Test
    fun `a region smaller than the minimum size is dropped`() {
        val width = 40
        val height = 20
        val prob = map(width, height)
        prob.blob(width, left = 10, top = 5, right = 11, bottom = 6)

        assertTrue(DbDetPostProcessor.process(prob, width, height).isEmpty())
    }

    @Test
    fun `a logit output is squashed before thresholding`() {
        val width = 40
        val height = 20
        val prob = map(width, height, fill = -5f)
        prob.blob(width, left = 10, top = 5, right = 12, bottom = 7, value = 5f)

        val boxes = DbDetPostProcessor.process(prob, width, height)

        assertEquals(1, boxes.size)
        assertTrue("score should be a probability, not a logit", boxes.first().score in 0.9f..1f)
    }

    @Test
    fun `boxes are scaled back to the source image`() {
        val width = 40
        val height = 20
        val prob = map(width, height)
        prob.blob(width, left = 10, top = 5, right = 12, bottom = 7)

        val boxes = DbDetPostProcessor.process(
            prob,
            width,
            height,
            DbDetPostProcessor.Config(scaleX = 2f, scaleY = 3f),
        )

        assertEquals(1, boxes.size)
        assertEquals(18, boxes.first().left)
        assertEquals(12, boxes.first().top)
        assertEquals(26, boxes.first().right)
        assertEquals(24, boxes.first().bottom)
    }

    @Test
    fun `an empty or mismatched map yields nothing`() {
        assertTrue(DbDetPostProcessor.process(FloatArray(0), 0, 0).isEmpty())
        assertTrue(DbDetPostProcessor.process(FloatArray(4), 10, 10).isEmpty())
    }

    @Test
    fun `iou measures overlap`() {
        val a = DbDetPostProcessor.DetBox(0, 0, 10, 10, 1f)
        val same = DbDetPostProcessor.DetBox(0, 0, 10, 10, 1f)
        val shifted = DbDetPostProcessor.DetBox(5, 0, 15, 10, 1f)
        val apart = DbDetPostProcessor.DetBox(20, 0, 30, 10, 1f)

        assertEquals(1f, DbDetPostProcessor.iou(a, same), 1e-4f)
        assertEquals(1f / 3f, DbDetPostProcessor.iou(a, shifted), 1e-3f)
        assertEquals(0f, DbDetPostProcessor.iou(a, apart), 1e-4f)
    }
}
