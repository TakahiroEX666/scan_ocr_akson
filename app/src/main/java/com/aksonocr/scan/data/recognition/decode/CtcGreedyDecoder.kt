package com.aksonocr.scan.data.recognition.decode

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * Standard CTC greedy (best-path) decoder.
 *
 * 1. take `argmax` per timestep
 * 2. collapse repeated indices
 * 3. drop the blank token (index [blankIndex], conventionally 0)
 * 4. map the remaining indices through the grapheme-cluster charset
 *
 * The charset of AksonOCR-Lite contains whole Thai clusters (e.g. `ผู้`), so a plain
 * lookup is enough — no combining-mark reordering is required.
 */
class CtcGreedyDecoder(
    private val vocabulary: List<String>,
    private val blankIndex: Int = DEFAULT_BLANK_INDEX,
) : TokenDecoder {

    override fun decode(scores: Array<FloatArray>, validSteps: Int): DecodedText {
        if (scores.isEmpty()) return DecodedText.EMPTY
        val steps = validSteps.coerceIn(0, scores.size)
        if (steps == 0) return DecodedText.EMPTY

        val alreadyProbability = Scores.isProbabilityRow(scores[0])

        val builder = StringBuilder()
        var previousIndex = -1
        var probabilitySum = 0.0
        var logSum = 0.0
        var counted = 0

        for (step in 0 until steps) {
            val row = if (alreadyProbability) scores[step] else Scores.softmax(scores[step])
            val bestIndex = Scores.argMax(row)
            if (bestIndex < 0) continue
            val bestProbability = row[bestIndex]

            // CTC collapse: repeats of the previous class are emitted once, blanks never emitted.
            if (bestIndex != previousIndex && bestIndex != blankIndex) {
                val token = vocabulary.getOrNull(bestIndex)
                if (!token.isNullOrEmpty()) {
                    builder.append(token)
                    probabilitySum += bestProbability
                    logSum += ln(max(bestProbability, MIN_PROBABILITY).toDouble())
                    counted++
                }
            }
            previousIndex = bestIndex
        }

        if (counted == 0) return DecodedText.EMPTY

        val mean = (probabilitySum / counted).toFloat()
        val geometric = exp(logSum / counted).toFloat()
        return DecodedText(
            text = builder.toString(),
            confidence = mean.coerceIn(0f, 1f),
            geometricConfidence = geometric.coerceIn(0f, 1f),
            characterCount = counted,
        )
    }

    companion object {
        const val DEFAULT_BLANK_INDEX = 0

        /** Floor for `log(p)` so an impossible character does not force `-Infinity`. */
        private const val MIN_PROBABILITY = 1e-6f
    }
}
