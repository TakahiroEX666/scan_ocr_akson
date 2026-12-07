package com.aksonocr.scan.data.recognition.decode

/**
 * Turns a model's per-timestep class scores into text.
 *
 * Implemented by [CtcGreedyDecoder] (AksonOCR-Lite `rec.onnx`) and [Seq2SeqDecoder]
 * (placeholder for encoder-decoder models).
 */
interface TokenDecoder {

    /**
     * @param scores `[timesteps][classes]` scores. Raw logits and already-softmaxed
     *   probabilities are both accepted; the decoder detects which one it got.
     * @param validSteps how many timesteps belong to the real image width; the tail that
     *   only exists because the input was right-padded must be ignored.
     */
    fun decode(scores: Array<FloatArray>, validSteps: Int = scores.size): DecodedText
}

/** Shared numeric helpers for the decoders. */
internal object Scores {

    /** Tolerance used when deciding whether a row is already a probability distribution. */
    private const val SUM_EPSILON = 0.25f

    fun isProbabilityRow(row: FloatArray): Boolean {
        if (row.isEmpty()) return false
        var sum = 0f
        for (value in row) {
            if (value < 0f || value.isNaN()) return false
            sum += value
        }
        return sum in (1f - SUM_EPSILON)..(1f + SUM_EPSILON)
    }

    fun softmax(row: FloatArray): FloatArray {
        if (row.isEmpty()) return row
        var max = row[0]
        for (value in row) if (value > max) max = value
        val result = FloatArray(row.size)
        var sum = 0.0
        for (i in row.indices) {
            val exponent = Math.exp((row[i] - max).toDouble())
            result[i] = exponent.toFloat()
            sum += exponent
        }
        if (sum <= 0.0) return FloatArray(row.size)
        for (i in result.indices) result[i] = (result[i] / sum).toFloat()
        return result
    }

    fun argMax(row: FloatArray): Int {
        if (row.isEmpty()) return -1
        var best = 0
        for (i in 1 until row.size) if (row[i] > row[best]) best = i
        return best
    }
}
