package com.aksonocr.scan.data.recognition

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Loads the recognizer vocabulary (`rec_charset.json`) shipped with AksonOCR-Lite.
 *
 * The file looks like `{"chars": ["", "ก", "ข", ...]}`; the first entry is the CTC blank
 * class. The parser is dependency free (no kotlinx.serialization / Gson) and it also
 * accepts a bare JSON array or the keys `vocab`, `vocabulary`, `alphabet`, `tokens`.
 *
 * Index 0 is expected to be the blank class — [CtcGreedyDecoder] never emits it.
 */
object CharsetLoader {

    private val KEY_CANDIDATES = listOf("chars", "vocab", "vocabulary", "alphabet", "tokens")

    fun load(file: File): List<String> = parse(file.readText(StandardCharsets.UTF_8))

    fun parse(rawJson: String): List<String> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("charset ว่าง")

        val arrayStart = if (trimmed.startsWith("[")) {
            trimmed.indexOf('[')
        } else {
            findKeyedArrayStart(trimmed)
                ?: throw IllegalArgumentException("ไม่พบ array ของ charset ในไฟล์ JSON")
        }

        val tokens = parseStringArray(trimmed, arrayStart)
        if (tokens.isEmpty()) throw IllegalArgumentException("charset ไม่มีข้อมูล")
        return tokens
    }

    private fun findKeyedArrayStart(json: String): Int? {
        for (key in KEY_CANDIDATES) {
            val keyIndex = json.indexOf("\"$key\"")
            if (keyIndex < 0) continue
            val bracket = json.indexOf('[', keyIndex)
            if (bracket > 0) return bracket
        }
        return null
    }

    /** Minimal JSON string-array scanner (handles `\"`, `\\`, `\n`, `\uXXXX`). */
    private fun parseStringArray(json: String, arrayStart: Int): List<String> {
        val result = ArrayList<String>()
        var index = arrayStart + 1
        while (index < json.length) {
            val char = json[index]
            when {
                char == ']' -> return result
                char.isWhitespace() || char == ',' -> index++
                char == '"' -> {
                    val builder = StringBuilder()
                    index = readJsonString(json, index, builder)
                    result.add(builder.toString())
                }
                else -> index++
            }
        }
        return result
    }

    /** @return index just after the closing quote. */
    private fun readJsonString(json: String, quoteStart: Int, out: StringBuilder): Int {
        var index = quoteStart + 1
        while (index < json.length) {
            when (val char = json[index]) {
                '"' -> return index + 1
                '\\' -> {
                    index++
                    if (index >= json.length) return index
                    when (val escaped = json[index]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (index + 4 < json.length) {
                                val hex = json.substring(index + 1, index + 5)
                                hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                                index += 4
                            }
                        }
                        else -> out.append(escaped)
                    }
                    index++
                }
                else -> {
                    out.append(char)
                    index++
                }
            }
        }
        return index
    }
}
