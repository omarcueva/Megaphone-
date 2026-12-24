package com.example.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure Kotlin RIFF/WAVE PCM16 mono encoder used to send short captured speech segments
 * to Gemini multimodal audio translation when a Live WebSocket session is unavailable.
 */
object WavPcmEncoder {
    fun encodeMono16Bit(samples: ShortArray, sampleRateHz: Int = 16000): ByteArray {
        val dataBytes = samples.size * 2
        val totalBytes = 44 + dataBytes
        val buffer = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF header
        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(36 + dataBytes)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())

        // fmt chunk (PCM mono 16-bit)
        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16) // PCM fmt chunk size
        buffer.putShort(1) // PCM format
        buffer.putShort(1) // mono
        buffer.putInt(sampleRateHz)
        buffer.putInt(sampleRateHz * 2) // byte rate
        buffer.putShort(2) // block align
        buffer.putShort(16) // bits per sample

        // data chunk
        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(dataBytes)
        for (s in samples) {
            buffer.putShort(s)
        }
        return buffer.array()
    }
}

/**
 * Lightweight energy-based Voice Activity Detector (VAD) that slices a continuous 16 kHz PCM16
 * microphone stream into natural short phrases so recording never stops between sentences.
 */
class StreamingVadChunker(
    private val sampleRateHz: Int = 16000,
    private val speechRmsThreshold: Float = 0.018f,
    private val silenceBreakMs: Int = 450,
    private val minSpeechMs: Int = 280,
    private val maxPhraseMs: Int = 4200,
    private val preRollMs: Int = 200
) {
    private val preRollMaxSamples = (sampleRateHz * preRollMs) / 1000
    private val silenceBreakSamples = (sampleRateHz * silenceBreakMs) / 1000
    private val minSpeechSamples = (sampleRateHz * minSpeechMs) / 1000
    private val maxPhraseSamples = (sampleRateHz * maxPhraseMs) / 1000

    private val preRollBuffer = ShortArray(preRollMaxSamples)
    private var preRollLen = 0

    private var phraseBuffer = ShortArray(maxPhraseSamples + sampleRateHz)
    private var phraseLen = 0
    private var speechSamplesCount = 0
    private var trailingSilenceSamples = 0
    private var inSpeech = false

    fun feed(samples: ShortArray, count: Int = samples.size): List<ShortArray> {
        if (count <= 0) return emptyList()
        val emitted = ArrayList<ShortArray>(2)
        val safeCount = count.coerceAtMost(samples.size)

        var sumSquares = 0.0
        var peak = 0
        for (i in 0 until safeCount) {
            val s = samples[i].toInt()
            val a = abs(s)
            if (a > peak) peak = a
            val norm = s / 32768.0
            sumSquares += norm * norm
        }
        val rms = sqrt(sumSquares / safeCount).toFloat()
        val isVoiceFrame = rms >= speechRmsThreshold

        if (!inSpeech) {
            if (isVoiceFrame) {
                inSpeech = true
                phraseLen = 0
                speechSamplesCount = 0
                trailingSilenceSamples = 0
                if (preRollLen > 0) {
                    appendToPhrase(preRollBuffer, preRollLen)
                    preRollLen = 0
                }
                appendToPhrase(samples, safeCount)
                speechSamplesCount += safeCount
            } else {
                appendToPreRoll(samples, safeCount)
            }
        } else {
            appendToPhrase(samples, safeCount)
            if (isVoiceFrame) {
                speechSamplesCount += safeCount
                trailingSilenceSamples = 0
            } else {
                trailingSilenceSamples += safeCount
            }

            val hitSilenceBreak = trailingSilenceSamples >= silenceBreakSamples
            val hitMaxDuration = phraseLen >= maxPhraseSamples
            if (hitSilenceBreak || hitMaxDuration) {
                if (speechSamplesCount >= minSpeechSamples && phraseLen > 0) {
                    emitted.add(phraseBuffer.copyOf(phraseLen))
                }
                resetPhraseState()
            }
        }

        return emitted
    }

    fun flush(): ShortArray? {
        val result = if (inSpeech && speechSamplesCount >= minSpeechSamples && phraseLen > 0) {
            phraseBuffer.copyOf(phraseLen)
        } else {
            null
        }
        reset()
        return result
    }

    fun reset() {
        resetPhraseState()
        preRollLen = 0
    }

    private fun resetPhraseState() {
        inSpeech = false
        phraseLen = 0
        speechSamplesCount = 0
        trailingSilenceSamples = 0
    }

    private fun appendToPhrase(src: ShortArray, count: Int) {
        val needed = phraseLen + count
        if (needed > phraseBuffer.size) {
            phraseBuffer = phraseBuffer.copyOf(needed + sampleRateHz / 2)
        }
        System.arraycopy(src, 0, phraseBuffer, phraseLen, count)
        phraseLen += count
    }

    private fun appendToPreRoll(src: ShortArray, count: Int) {
        if (preRollMaxSamples <= 0) return
        if (count >= preRollMaxSamples) {
            System.arraycopy(src, count - preRollMaxSamples, preRollBuffer, 0, preRollMaxSamples)
            preRollLen = preRollMaxSamples
            return
        }
        val overflow = (preRollLen + count) - preRollMaxSamples
        if (overflow > 0) {
            val keep = preRollLen - overflow
            if (keep > 0) {
                System.arraycopy(preRollBuffer, overflow, preRollBuffer, 0, keep)
            }
            preRollLen = keep.coerceAtLeast(0)
        }
        val toCopy = min(count, preRollMaxSamples - preRollLen)
        System.arraycopy(src, 0, preRollBuffer, preRollLen, toCopy)
        preRollLen += toCopy
    }
}
