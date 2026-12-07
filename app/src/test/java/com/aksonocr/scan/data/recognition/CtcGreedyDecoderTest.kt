package com.aksonocr.scan.data.recognition

import com.aksonocr.scan.data.recognition.decode.CtcGreedyDecoder
import com.aksonocr.scan.data.recognition.decode.Seq2SeqDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CtcGreedyDecoderTest {

    private val vocabulary = listOf("", "ก", "ข", "า", "บ")
    private val decoder = CtcGreedyDecoder(vocabulary)

    /** One-hot-ish probability row: [best] gets [probability], the rest share the remainder. */
    private fun probabilityRow(best: Int, probability: Float = 0.9f): FloatArray {
        val others = (1f - probability) / (vocabulary.size - 1)
        return FloatArray(vocabulary.size) { index -> if (index == best) probability else others }
    }

    private fun logitRow(best: Int): FloatArray =
        FloatArray(vocabulary.size) { index -> if (index == best) 6f else 0f }

    @Test
    fun `collapses repeats and drops blanks`() {
        val scores = arrayOf(
            probabilityRow(1), // ก
            probabilityRow(1), // duplicate of the previous class -> collapsed
            probabilityRow(0), // blank
            probabilityRow(2), // ข
            probabilityRow(3), // า
        )

        val decoded = decoder.decode(scores)

        assertEquals("กขา", decoded.text)
        assertEquals(3, decoded.characterCount)
        assertEquals(0.9f, decoded.confidence, 1e-4f)
    }

    @Test
    fun `repeated class separated by a blank is emitted twice`() {
        val scores = arrayOf(
            probabilityRow(1),
            probabilityRow(0),
            probabilityRow(1),
        )

        assertEquals("กก", decoder.decode(scores).text)
    }

    @Test
    fun `raw logits are softmaxed before decoding`() {
        val scores = arrayOf(
            logitRow(1),
            logitRow(2),
            logitRow(3),
        )

        val decoded = decoder.decode(scores)

        assertEquals("กขา", decoded.text)
        assertTrue(decoded.confidence > 0.9f)
    }

    @Test
    fun `timesteps over the zero padding are ignored`() {
        val scores = arrayOf(
            probabilityRow(1), // ก
            probabilityRow(3), // า
            probabilityRow(4), // บ - only exists because the input was right padded
        )

        assertEquals("กา", decoder.decode(scores, validSteps = 2).text)
        assertEquals("กาบ", decoder.decode(scores, validSteps = 3).text)
        assertEquals("ก", decoder.decode(scores, validSteps = 1).text)
    }

    @Test
    fun `empty input decodes to empty text`() {
        assertEquals("", decoder.decode(emptyArray()).text)
        assertEquals("", decoder.decode(arrayOf(probabilityRow(1)), validSteps = 0).text)
    }

    @Test
    fun `thai grapheme cluster tokens are appended verbatim`() {
        val clusters = listOf("", "ผู้", "ใช้", "งาน")
        val clusterDecoder = CtcGreedyDecoder(clusters)
        val scores = arrayOf(
            FloatArray(4) { 0.01f }.also { it[1] = 0.97f },
            FloatArray(4) { 0.01f }.also { it[2] = 0.97f },
            FloatArray(4) { 0.01f }.also { it[3] = 0.97f },
        )

        assertEquals("ผู้ใช้งาน", clusterDecoder.decode(scores).text)
    }

    @Test
    fun `seq2seq placeholder skips control tokens and stops at eos`() {
        val seqDecoder = Seq2SeqDecoder(listOf("<pad>", "<s>", "</s>", "ก", "ข"))
        val scores = arrayOf(
            FloatArray(5) { 0.01f }.also { it[1] = 0.96f }, // <s> skipped
            FloatArray(5) { 0.01f }.also { it[3] = 0.96f }, // ก
            FloatArray(5) { 0.01f }.also { it[4] = 0.96f }, // ข
            FloatArray(5) { 0.01f }.also { it[2] = 0.96f }, // </s> stops
            FloatArray(5) { 0.01f }.also { it[3] = 0.96f }, // never reached
        )

        assertEquals("กข", seqDecoder.decode(scores).text)
    }
}
