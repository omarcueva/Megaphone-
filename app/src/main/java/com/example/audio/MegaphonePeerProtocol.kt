package com.example.audio

import java.io.EOFException
import java.io.InputStream
import java.util.UUID

/**
 * Shared Bluetooth RFCOMM binary framing protocol for streaming live voice from one
 * Megaphone broadcaster directly to one or more Android receivers running Megaphone.
 *
 * Frame layout (12-byte big-endian header):
 *  0..3 : Magic bytes 'M', 'G', 'P', 'H'
 *  4    : Protocol version (1)
 *  5    : Packet type (0x01 audio, 0x02 mute state, 0x03 keepalive, 0x04 hello)
 *  6..7 : Sequence number (unsigned 16-bit)
 *  8..9 : Payload byte length (unsigned 16-bit)
 * 10..11: Flags (bit 0 = muted)
 * 12..N : Payload bytes (little-endian PCM16 mono @ 16 kHz for audio packets)
 */
object MegaphonePeerProtocol {

    const val SERVICE_NAME = "MegaphoneAudioPeer"
    val SERVICE_UUID: UUID = UUID.fromString("8f4e2a90-6b3c-4d1a-9e27-5c0a8b4d3e11")

    const val STREAM_SAMPLE_RATE_HZ = 16000
    const val HEADER_SIZE = 12
    const val MAX_PAYLOAD_BYTES = 4096

    const val PROTOCOL_VERSION: Byte = 1
    const val TYPE_AUDIO_PCM16: Byte = 0x01
    const val TYPE_MUTE_STATE: Byte = 0x02
    const val TYPE_KEEPALIVE: Byte = 0x03
    const val TYPE_HELLO: Byte = 0x04

    const val FLAG_MUTED: Int = 0x01

    private const val MAGIC_0: Byte = 'M'.code.toByte()
    private const val MAGIC_1: Byte = 'G'.code.toByte()
    private const val MAGIC_2: Byte = 'P'.code.toByte()
    private const val MAGIC_3: Byte = 'H'.code.toByte()

    data class Packet(
        val type: Byte,
        val sequence: Int,
        val flags: Int,
        val payload: ByteArray,
        val payloadLength: Int = payload.size
    ) {
        val isMuted: Boolean get() = (flags and FLAG_MUTED) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            if (type != other.type || sequence != other.sequence || flags != other.flags) return false
            if (payloadLength != other.payloadLength) return false
            for (i in 0 until payloadLength) {
                if (payload[i] != other.payload[i]) return false
            }
            return true
        }

        override fun hashCode(): Int {
            var result = type.toInt()
            result = 31 * result + sequence
            result = 31 * result + flags
            result = 31 * result + payloadLength
            return result
        }
    }

    fun writeHeader(
        dest: ByteArray,
        type: Byte,
        sequence: Int,
        payloadLength: Int,
        flags: Int = 0
    ) {
        dest[0] = MAGIC_0
        dest[1] = MAGIC_1
        dest[2] = MAGIC_2
        dest[3] = MAGIC_3
        dest[4] = PROTOCOL_VERSION
        dest[5] = type
        dest[6] = ((sequence ushr 8) and 0xFF).toByte()
        dest[7] = (sequence and 0xFF).toByte()
        dest[8] = ((payloadLength ushr 8) and 0xFF).toByte()
        dest[9] = (payloadLength and 0xFF).toByte()
        dest[10] = ((flags ushr 8) and 0xFF).toByte()
        dest[11] = (flags and 0xFF).toByte()
    }

    fun encodePacket(
        type: Byte,
        sequence: Int,
        payload: ByteArray = ByteArray(0),
        payloadLength: Int = payload.size,
        flags: Int = 0
    ): ByteArray {
        val safeLen = payloadLength.coerceIn(0, MAX_PAYLOAD_BYTES)
        val out = ByteArray(HEADER_SIZE + safeLen)
        writeHeader(out, type, sequence, safeLen, flags)
        if (safeLen > 0) {
            System.arraycopy(payload, 0, out, HEADER_SIZE, safeLen)
        }
        return out
    }

    fun encodePcm16Into(
        dest: ByteArray,
        samples: ShortArray,
        sampleCount: Int,
        sequence: Int,
        isMuted: Boolean
    ): Int {
        val maxSamples = (dest.size - HEADER_SIZE) / 2
        val count = sampleCount.coerceIn(0, maxSamples)
        val payloadBytes = count * 2
        val flags = if (isMuted) FLAG_MUTED else 0
        writeHeader(dest, TYPE_AUDIO_PCM16, sequence, payloadBytes, flags)
        var offset = HEADER_SIZE
        for (i in 0 until count) {
            val s = samples[i].toInt()
            dest[offset++] = (s and 0xFF).toByte()
            dest[offset++] = ((s ushr 8) and 0xFF).toByte()
        }
        return offset
    }

    fun decodePcm16(payload: ByteArray, payloadLength: Int, outSamples: ShortArray): Int {
        val sampleCount = (payloadLength / 2).coerceAtMost(outSamples.size)
        var offset = 0
        for (i in 0 until sampleCount) {
            val lo = payload[offset].toInt() and 0xFF
            val hi = payload[offset + 1].toInt()
            outSamples[i] = ((hi shl 8) or lo).toShort()
            offset += 2
        }
        return sampleCount
    }

    fun readNextPacket(
        input: InputStream,
        headerBuffer: ByteArray = ByteArray(HEADER_SIZE),
        payloadBuffer: ByteArray = ByteArray(MAX_PAYLOAD_BYTES)
    ): Packet? {
        while (true) {
            // Resync onto 'M','G','P','H' magic prefix
            if (!findMagic(input)) return null

            // Read remaining 8 header bytes
            if (!readFully(input, headerBuffer, 4, HEADER_SIZE - 4)) return null

            val version = headerBuffer[4]
            if (version != PROTOCOL_VERSION) {
                continue
            }

            val type = headerBuffer[5]
            val sequence = ((headerBuffer[6].toInt() and 0xFF) shl 8) or (headerBuffer[7].toInt() and 0xFF)
            val payloadLength = ((headerBuffer[8].toInt() and 0xFF) shl 8) or (headerBuffer[9].toInt() and 0xFF)
            val flags = ((headerBuffer[10].toInt() and 0xFF) shl 8) or (headerBuffer[11].toInt() and 0xFF)

            if (payloadLength > MAX_PAYLOAD_BYTES) {
                continue
            }

            if (payloadLength > 0 && !readFully(input, payloadBuffer, 0, payloadLength)) {
                return null
            }

            return Packet(
                type = type,
                sequence = sequence,
                flags = flags,
                payload = payloadBuffer,
                payloadLength = payloadLength
            )
        }
    }

    private fun findMagic(input: InputStream): Boolean {
        var matched = 0
        while (matched < 4) {
            val next = input.read()
            if (next < 0) return false
            val b = next.toByte()
            val expected = when (matched) {
                0 -> MAGIC_0
                1 -> MAGIC_1
                2 -> MAGIC_2
                else -> MAGIC_3
            }
            if (b == expected) {
                matched++
            } else {
                matched = if (b == MAGIC_0) 1 else 0
            }
        }
        return true
    }

    private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int): Boolean {
        var readTotal = 0
        var consecutiveZeroReads = 0
        while (readTotal < length) {
            val n = input.read(dest, offset + readTotal, length - readTotal)
            if (n < 0) return false
            if (n == 0) {
                consecutiveZeroReads++
                if (consecutiveZeroReads >= 8) {
                    throw EOFException("Repeated zero-byte reads on Bluetooth stream")
                }
                Thread.yield()
                continue
            }
            consecutiveZeroReads = 0
            readTotal += n
        }
        return true
    }
}

/**
 * Lightweight zero-allocation downsampler from the device's native mic rate (e.g. 48 kHz or 44.1 kHz)
 * to 16 kHz mono PCM for efficient real-time Bluetooth RFCOMM broadcasting to multiple Android peers.
 */
class PcmDownsampler(
    inputSampleRateHz: Int,
    private val outputSampleRateHz: Int = MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ
) {
    private val step: Double = inputSampleRateHz.toDouble() / outputSampleRateHz.toDouble()
    private var accumulator: Double = 0.0
    private var runningSum: Double = 0.0
    private var runningCount: Int = 0
    private var upsamplePhase: Double = 0.0
    private var prevSample: Double = 0.0
    private var hasPrevSample: Boolean = false

    fun process(input: ShortArray, inputCount: Int, output: ShortArray): Int {
        if (inputCount <= 0) return 0
        if (step in 0.999..1.0001) {
            val copyCount = inputCount.coerceAtMost(output.size)
            System.arraycopy(input, 0, output, 0, copyCount)
            return copyCount
        }

        if (step < 0.999) {
            // Linear interpolation upsampler (e.g., 8 kHz or 11.025 kHz TTS -> 16 kHz peer stream)
            var outIndex = 0
            for (i in 0 until inputCount) {
                val curr = input[i].toDouble()
                val prev = if (hasPrevSample) prevSample else curr
                while (upsamplePhase < 1.0 && outIndex < output.size) {
                    val sample = prev + (curr - prev) * upsamplePhase
                    output[outIndex++] = sample.toInt().coerceIn(-32768, 32767).toShort()
                    upsamplePhase += step
                }
                upsamplePhase -= 1.0
                prevSample = curr
                hasPrevSample = true
            }
            return outIndex
        }

        var outIndex = 0
        for (i in 0 until inputCount) {
            runningSum += input[i].toDouble()
            runningCount++
            accumulator += 1.0
            if (accumulator >= step) {
                accumulator -= step
                if (outIndex < output.size) {
                    val avg = (runningSum / runningCount).toInt().coerceIn(-32768, 32767)
                    output[outIndex++] = avg.toShort()
                }
                runningSum = 0.0
                runningCount = 0
            }
        }
        return outIndex
    }

    fun reset() {
        accumulator = 0.0
        runningSum = 0.0
        runningCount = 0
        upsamplePhase = 0.0
        prevSample = 0.0
        hasPrevSample = false
    }
}
