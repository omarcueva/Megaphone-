package com.example.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure Kotlin decoder for raw PCM/float audio chunks delivered by Android's
 * `UtteranceProgressListener.onBeginSynthesis` + `onAudioAvailable` callbacks.
 *
 * Uses Android `AudioFormat` numeric encoding constants directly so it stays 100%
 * JVM unit-testable without Robolectric shadows:
 * - ENCODING_PCM_16BIT = 2
 * - ENCODING_PCM_8BIT = 3
 * - ENCODING_PCM_FLOAT = 4
 */
object TtsAudioDecoder {
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_8BIT = 3
    const val ENCODING_PCM_FLOAT = 4

    fun decodeRawStream(
        bytes: ByteArray,
        sampleRateHz: Int,
        encoding: Int,
        channelCount: Int
    ): PcmWavAudio? {
        if (bytes.isEmpty() || sampleRateHz !in 8000..96000 || channelCount !in 1..8) {
            return null
        }

        val mono: ShortArray = when (encoding) {
            ENCODING_PCM_16BIT -> decodePcm16(bytes, channelCount)
            ENCODING_PCM_8BIT -> decodePcm8(bytes, channelCount)
            ENCODING_PCM_FLOAT -> decodeFloat32(bytes, channelCount)
            else -> return null
        } ?: return null

        return if (mono.isNotEmpty()) PcmWavAudio(sampleRateHz, mono) else null
    }

    /**
     * Decodes captured `onAudioAvailable` bytes, handling engines that unexpectedly wrap
     * raw chunks in a RIFF/WAVE header instead of sending headerless PCM.
     */
    fun decodeCapturedBytes(
        bytes: ByteArray,
        sampleRateHz: Int,
        encoding: Int,
        channelCount: Int
    ): PcmWavAudio? {
        if (bytes.isEmpty()) return null
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
        ) {
            return WavPcmParser.parse(bytes)
        }
        return decodeRawStream(bytes, sampleRateHz, encoding, channelCount)
    }

    fun hasAudibleAudio(samples: ShortArray, minAbsLevel: Int = 4): Boolean {
        for (s in samples) {
            val v = s.toInt()
            if (v > minAbsLevel || v < -minAbsLevel) return true
        }
        return false
    }

    internal fun decodePcm16(bytes: ByteArray, channelCount: Int): ShortArray? {
        val frameSize = channelCount * 2
        val frameCount = bytes.size / frameSize
        if (frameCount <= 0) return null
        val mono = ShortArray(frameCount)
        var pos = 0
        for (frame in 0 until frameCount) {
            if (channelCount == 1) {
                val lo = bytes[pos].toInt() and 0xFF
                val hi = bytes[pos + 1].toInt()
                mono[frame] = ((hi shl 8) or lo).toShort()
                pos += 2
            } else {
                var sum = 0
                for (ch in 0 until channelCount) {
                    val lo = bytes[pos].toInt() and 0xFF
                    val hi = bytes[pos + 1].toInt()
                    sum += ((hi shl 8) or lo).toShort().toInt()
                    pos += 2
                }
                mono[frame] = (sum / channelCount).coerceIn(-32768, 32767).toShort()
            }
        }
        return mono
    }

    internal fun decodePcm8(bytes: ByteArray, channelCount: Int): ShortArray? {
        val frameCount = bytes.size / channelCount
        if (frameCount <= 0) return null
        val mono = ShortArray(frameCount)
        var pos = 0
        for (frame in 0 until frameCount) {
            if (channelCount == 1) {
                val unsigned = bytes[pos++].toInt() and 0xFF
                mono[frame] = ((unsigned - 128) shl 8).coerceIn(-32768, 32767).toShort()
            } else {
                var sum = 0
                for (ch in 0 until channelCount) {
                    val unsigned = bytes[pos++].toInt() and 0xFF
                    sum += (unsigned - 128) shl 8
                }
                mono[frame] = (sum / channelCount).coerceIn(-32768, 32767).toShort()
            }
        }
        return mono
    }

    internal fun decodeFloat32(bytes: ByteArray, channelCount: Int): ShortArray? {
        val frameSize = channelCount * 4
        val frameCount = bytes.size / frameSize
        if (frameCount <= 0) return null
        val buf = ByteBuffer.wrap(bytes, 0, frameCount * frameSize).order(ByteOrder.LITTLE_ENDIAN)
        val mono = ShortArray(frameCount)
        for (frame in 0 until frameCount) {
            if (channelCount == 1) {
                val f = buf.float.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
                mono[frame] = (f * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            } else {
                var sum = 0f
                for (ch in 0 until channelCount) {
                    val f = buf.float.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
                    sum += f
                }
                val avg = (sum / channelCount).coerceIn(-1f, 1f)
                mono[frame] = (avg * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return mono
    }
}
