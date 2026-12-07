package com.aksonocr.scan.data.recognition.decode

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * Placeholder decoder for **encoder-decoder (seq2seq)** recognizers, e.g. TrOCR or
 * SVTR + attention heads.
 *
 * AksonOCR-Lite's `rec.onnx` is a CTC model, so [CtcGreedyDecoder] is what the app uses
 * by default. A true seq2seq model needs an autoregressive loop (feed the previously
 * generated tokens together with the encoder memory, `session.run` until EOS), which
 * cannot be expressed as one tensor -> one output call. The greedy pass below therefore
 * only covers models that were exported with greedy decoding **inside** the graph and
 * emit the complete token sequence at once.
 *
 * To adapt this project to a real seq2seq model:
 * 1. run the encoder once per line crop,
 * 2. initialise the decoder input with [bosIndex],
 * 3. loop: `run(mapOf("input_ids" to ids, "encoder_hidden_states" to memory))`,
 *    take the last timestep argmax, append it, stop at [eosIndex],
 * 4. decode the ids with the vocabulary below and strip control tokens.
 */
class Seq2SeqDecoder(
    private val vocabulary: List<String>,
    private val padIndex: Int = 0,
    private val bosIndex: Int = 1,
    private val eosIndex: Int = 2,
) : TokenDecoder {

    override fun decode(scores: Array<FloatArray>, validSteps: Int): DecodedText {
        if (scores.isEmpty()) return DecodedText.EMPTY
        val steps = validSteps.coerceIn(0, scores.size)
        if (steps == 0) return DecodedText.EMPTY

        val alreadyProbability = Scores.isProbabilityRow(scores[0])
        val builder = StringBuilder()
        var probabilitySum = 0.0
        var logSum = 0.0
        var counted = 0

        for (step in 0 until steps) {
            val row = if (alreadyProbability) scores[step] else Scores.softmax(scores[step])
            val bestIndex = Scores.argMax(row)
            if (bestIndex < 0 || bestIndex == padIndex || bestIndex == bosIndex) continue
            if (bestIndex == eosIndex) break

            val token = vocabulary.getOrNull(bestIndex) ?: continue
            val probability = row[bestIndex]
            builder.append(token)
            probabilitySum += probability
            logSum += ln(max(probability, MIN_PROBABILITY).toDouble())
            counted++
        }

        if (counted == 0) return DecodedText.EMPTY
        return DecodedText(
            text = builder.toString(),
            confidence = (probabilitySum / counted).toFloat().coerceIn(0f, 1f),
            geometricConfidence = exp(logSum / counted).toFloat().coerceIn(0f, 1f),
            characterCount = counted,
        )
    }

    private companion object {
        private const val MIN_PROBABILITY = 1e-6f
    }
}
