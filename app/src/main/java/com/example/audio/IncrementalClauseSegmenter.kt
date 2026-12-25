package com.example.audio

/**
 * Pure Kotlin incremental clause segmenter that turns cumulative streaming speech-recognition
 * partial hypotheses into short, natural spoken phrases so translation begins *while* the
 * speaker is still talking rather than waiting for the end of a long paragraph.
 *
 * Designed for:
 * - Space-delimited languages (English, Spanish, French, German, etc.) using word offsets so
 *   minor ASR revisions to earlier words (capitalization/accents) never cause duplicate speech.
 * - CJK languages (`ja`, `zh`) without spaces using character offsets and CJK punctuation.
 */
class IncrementalClauseSegmenter(
    private val minWordsForBreak: Int = 7,
    private val minWordsForPunctuation: Int = 2,
    private val minCharsForCjkBreak: Int = 14,
    private val minCharsForCjkPunctuation: Int = 3
) {
    private var committedWordCount: Int = 0
    private var committedCharCount: Int = 0
    private var lastPartialText: String = ""

    fun reset() {
        committedWordCount = 0
        committedCharCount = 0
        lastPartialText = ""
    }

    /**
     * Feeds a cumulative partial recognition hypothesis. Returns zero or more newly completed
     * clauses ready to translate and speak immediately.
     */
    fun onPartial(rawText: String, languageCode: String): List<String> {
        val cleaned = normalizeSpaces(rawText)
        if (cleaned.isEmpty()) return emptyList()
        lastPartialText = cleaned

        return if (isNoSpaceLanguage(languageCode)) {
            segmentCjk(cleaned, isFinal = false)
        } else {
            segmentWords(cleaned, isFinal = false)
        }
    }

    /**
     * Finalizes the current utterance and emits any remaining untranslated tail.
     * Falls back to [lastPartialText] when Android returns an empty final result bundle.
     */
    fun onFinal(rawText: String?, languageCode: String): List<String> {
        val candidate = normalizeSpaces(rawText.orEmpty()).ifEmpty { lastPartialText }
        val emitted = if (candidate.isEmpty()) {
            emptyList()
        } else if (isNoSpaceLanguage(languageCode)) {
            segmentCjk(candidate, isFinal = true)
        } else {
            segmentWords(candidate, isFinal = true)
        }
        reset()
        return emitted
    }

    private fun segmentWords(text: String, isFinal: Boolean): List<String> {
        val tokens = text.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        // If the recognizer unexpectedly restarted its hypothesis shorter than already emitted,
        // wait until finalization rather than re-speaking the same words.
        if (tokens.size <= committedWordCount) {
            return emptyList()
        }

        val pending = tokens.subList(committedWordCount, tokens.size)
        val results = mutableListOf<String>()
        var cursor = 0

        while (cursor < pending.size) {
            val punctIdx = findFirstClausePunctuationWord(pending, cursor)
            if (punctIdx >= 0) {
                val length = punctIdx - cursor + 1
                if (length >= minWordsForPunctuation || isFinal) {
                    val phrase = pending.subList(cursor, punctIdx + 1).joinToString(" ").trim()
                    if (containsSpeakableContent(phrase)) {
                        results.add(phrase)
                    }
                    cursor = punctIdx + 1
                    committedWordCount += length
                    continue
                }
            }

            val remaining = pending.size - cursor
            if (!isFinal && remaining >= minWordsForBreak + 2) {
                // Keep a 1-word lookahead tail so the recognizer can stabilize the latest word.
                val emitCount = minWordsForBreak
                val phrase = pending.subList(cursor, cursor + emitCount).joinToString(" ").trim()
                if (containsSpeakableContent(phrase)) {
                    results.add(phrase)
                }
                cursor += emitCount
                committedWordCount += emitCount
                continue
            }

            if (isFinal) {
                val phrase = pending.subList(cursor, pending.size).joinToString(" ").trim()
                if (containsSpeakableContent(phrase)) {
                    results.add(phrase)
                }
                committedWordCount += remaining
            }
            break
        }

        return results
    }

    private fun segmentCjk(text: String, isFinal: Boolean): List<String> {
        if (text.length <= committedCharCount) return emptyList()

        val pending = text.substring(committedCharCount)
        val results = mutableListOf<String>()
        var cursor = 0

        while (cursor < pending.length) {
            val punctIdx = findFirstCjkPunctuationChar(pending, cursor)
            if (punctIdx >= 0) {
                val length = punctIdx - cursor + 1
                if (length >= minCharsForCjkPunctuation || isFinal) {
                    val phrase = pending.substring(cursor, punctIdx + 1).trim()
                    if (containsSpeakableContent(phrase)) {
                        results.add(phrase)
                    }
                    cursor = punctIdx + 1
                    committedCharCount += length
                    continue
                }
            }

            val remaining = pending.length - cursor
            if (!isFinal && remaining >= minCharsForCjkBreak + 3) {
                val phrase = pending.substring(cursor, cursor + minCharsForCjkBreak).trim()
                if (containsSpeakableContent(phrase)) {
                    results.add(phrase)
                }
                cursor += minCharsForCjkBreak
                committedCharCount += minCharsForCjkBreak
                continue
            }

            if (isFinal) {
                val phrase = pending.substring(cursor).trim()
                if (containsSpeakableContent(phrase)) {
                    results.add(phrase)
                }
                committedCharCount += remaining
            }
            break
        }

        return results
    }

    private fun findFirstClausePunctuationWord(tokens: List<String>, start: Int): Int {
        for (i in start until tokens.size) {
            val token = tokens[i]
            if (token.isNotEmpty() && token.last() in CLAUSE_END_CHARS) {
                return i
            }
        }
        return -1
    }

    private fun findFirstCjkPunctuationChar(text: String, start: Int): Int {
        for (i in start until text.length) {
            if (text[i] in CJK_CLAUSE_END_CHARS) {
                return i
            }
        }
        return -1
    }

    private fun isNoSpaceLanguage(code: String): Boolean {
        val base = code.substringBefore('-').lowercase()
        return base == "ja" || base == "zh"
    }

    private fun normalizeSpaces(text: String): String {
        return text.trim().replace(Regex("\\s+"), " ")
    }

    private fun containsSpeakableContent(text: String): Boolean {
        return text.any { it.isLetterOrDigit() }
    }

    companion object {
        private val CLAUSE_END_CHARS = setOf('.', '?', '!', ',', ';', ':', '。', '？', '！', '；', '：', '，', '、')
        private val CJK_CLAUSE_END_CHARS = setOf('。', '？', '！', '；', '：', '，', '、', '.', '?', '!', ',')
    }
}
