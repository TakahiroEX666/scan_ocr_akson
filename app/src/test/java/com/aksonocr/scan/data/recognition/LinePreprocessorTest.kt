package com.aksonocr.scan.data.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pixel math of the recognizer input, tested without a phone.
 *
 * It is the highest-risk code in the project (channel order, normalisation, bucketing, padding)
 * and it used to be reachable only through `android.graphics.Bitmap`, i.e. only on a device.
 */
class LinePreprocessorTest {

    private val bgr = LinePreprocessor(
        channels = 3,
        channelOrder = LinePreprocessor.ChannelOrder.BGR,
    )

    @Test
    fun `natural width keeps the aspect ratio and is capped`() {
        // 48 * 200 / 100 = 96
        assertEquals(96, bgr.naturalWidthFor(200, 100))
        // A 20000 px wide strip would need a 9600 px tensor: capped at 1600.
        assertEquals(1600, bgr.naturalWidthFor(20000, 100))
        // Never thinner than the minimum.
        assertEquals(8, bgr.naturalWidthFor(1, 1000))
    }

    @Test
    fun `tensor width rounds up to the sixteen pixel bucket`() {
        assertEquals(16, bgr.tensorWidthFor(9))
        assertEquals(96, bgr.tensorWidthFor(96))
        assertEquals(1600, bgr.tensorWidthFor(1600))
    }

    @Test
    fun `bgr order and normalisation match the reference implementation`() {
        val width = 8
        // Opaque blue: R=0, G=0, B=255.
        val pixels = IntArray(width * 48) { 0xFF0000FF.toInt() }
        val prepared = bgr.prepareFromPixels(pixels, width)
        val plane = 48 * prepared.tensorWidth

        assertEquals(3, prepared.channels)
        assertEquals(48, prepared.height)
        assertEquals(width, prepared.validWidth)
        assertEquals(3 * plane, prepared.data.size)

        // Blue channel first (BGR), normalised to [-1, 1].
        assertEquals(1f, prepared.data[0], 1e-6f)
        assertEquals(-1f, prepared.data[plane], 1e-6f)
        assertEquals(-1f, prepared.data[2 * plane], 1e-6f)
    }

    @Test
    fun `mid grey normalises to almost zero`() {
        val width = 8
        val pixels = IntArray(width * 48) { 0xFF7F7F7F.toInt() }
        val prepared = bgr.prepareFromPixels(pixels, width)
        assertTrue(kotlin.math.abs(prepared.data[0]) < 0.01f)
    }

    @Test
    fun `a single channel model gets luminance`() {
        val grey = LinePreprocessor(channels = 1)
        val pixels = IntArray(8 * 48) { 0xFFFFFFFF.toInt() }
        val prepared = grey.prepareFromPixels(pixels, 8)
        assertEquals(1, prepared.channels)
        assertEquals(1f, prepared.data[0], 1e-6f)
    }

    @Test
    fun `padding past the valid width stays zero`() {
        val width = 8
        val pixels = IntArray(width * 48) { 0xFFFFFFFF.toInt() }
        val prepared = bgr.prepareFromPixels(pixels, width)
        val plane = 48 * prepared.tensorWidth
        // Column 8..15 exists only to round the width up to 16: it must be pure padding.
        assertEquals(0f, prepared.data[width], 1e-6f)
        assertEquals(0f, prepared.data[plane + width], 1e-6f)
    }

    @Test
    fun `a model with a static width gets the exact tensor width`() {
        val fixed = LinePreprocessor(channels = 3, fixedTensorWidth = 64)
        val prepared = fixed.prepareFromPixels(IntArray(8 * 48), 8)
        assertEquals(64, prepared.tensorWidth)
        assertEquals(8, prepared.validWidth)
        assertEquals(3 * 48 * 64, prepared.data.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a pixel buffer that is too short is rejected`() {
        bgr.prepareFromPixels(IntArray(8 * 47), 8)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a width below the minimum is rejected`() {
        bgr.prepareFromPixels(IntArray(4 * 48), 4)
    }
}
