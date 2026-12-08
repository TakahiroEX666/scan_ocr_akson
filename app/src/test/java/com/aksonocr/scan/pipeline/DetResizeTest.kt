package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks the detector input size to the reference app's numbers.
 *
 * Why this test exists: the printed Thai names on two KBank slips were dropped because we fed
 * `det_tiny.onnx` a 1024×1344 image while the reference feeds 736×960. Nothing in the code said so,
 * and the only symptom was a missing name — so the size is pinned here, with the real case numbers.
 */
class DetResizeTest {

    @Test
    fun `a tall bank slip shrinks to a 960 long side`() {
        // Real case: KBank slip, 996×1326. The reference app's det input for this image is 736×960.
        assertEquals(736 to 960, DetResize.targetSize(996, 1326))
    }

    @Test
    fun `a very tall slip keeps the long side at 960`() {
        // SCB slip, 996×1885 → 512×960.
        assertEquals(512 to 960, DetResize.targetSize(996, 1885))
    }

    @Test
    fun `a square image shrinks on both sides`() {
        assertEquals(960 to 960, DetResize.targetSize(1000, 1000))
    }

    @Test
    fun `a small image is never upscaled`() {
        // Long side below the limit: keep the size, only align to the stride.
        assertEquals(288 to 192, DetResize.targetSize(300, 200))
    }

    @Test
    fun `a camera photo respects the maximum side`() {
        // Long side would be 960 after the shrink, which is already under maxSide — so only the
        // stride rounding applies to the short side (720 → 736, the nearest multiple of 32).
        assertEquals(960 to 736, DetResize.targetSize(4000, 3000))
    }

    @Test
    fun `a degenerate image still produces a usable tensor`() {
        assertEquals(32 to 32, DetResize.targetSize(0, 0))
        assertEquals(32 to 32, DetResize.targetSize(-5, 10))
    }

    @Test
    fun `rounding lands on the nearest multiple of 32`() {
        assertEquals(32, DetResize.roundToMultipleOf(0f))
        assertEquals(32, DetResize.roundToMultipleOf(31f))
        // 33 is one above 32 and 31 below 64: the nearest is 32, i.e. `Math.round(33/32)`.
        assertEquals(32, DetResize.roundToMultipleOf(33f))
        // A tie rounds up, exactly like the reference's `Math.round(1.5) == 2`.
        assertEquals(64, DetResize.roundToMultipleOf(48f))
        assertEquals(736, DetResize.roundToMultipleOf(721f))
        assertEquals(960, DetResize.roundToMultipleOf(960f))
    }
}
