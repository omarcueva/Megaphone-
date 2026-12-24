package com.example.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MegaphonePeerProtocolTest {

    @Test
    fun `encode and decode audio pcm16 packet round-trips accurately`() {
        val original = shortArrayOf(0, 1024, -2048, 16384, -32768, 32767)
        val wire = ByteArray(MegaphonePeerProtocol.HEADER_SIZE + original.size * 2)

        val encodedBytes = MegaphonePeerProtocol.encodePcm16Into(
            dest = wire,
            samples = original,
            sampleCount = original.size,
            sequence = 42,
            isMuted = true
        )

        assertEquals(wire.size, encodedBytes)

        val packet = MegaphonePeerProtocol.readNextPacket(ByteArrayInputStream(wire))
        assertNotNull(packet)
        assertEquals(MegaphonePeerProtocol.TYPE_AUDIO_PCM16, packet!!.type)
        assertEquals(42, packet.sequence)
        assertTrue(packet.isMuted)

        val decoded = ShortArray(original.size)
        val decodedCount = MegaphonePeerProtocol.decodePcm16(
            payload = packet.payload,
            payloadLength = packet.payloadLength,
            outSamples = decoded
        )
        assertEquals(original.size, decodedCount)
        assertArrayEquals(original, decoded)
    }

    @Test
    fun `readNextPacket resyncs past leading garbage bytes`() {
        val helloPayload = "Pixel 9".toByteArray(Charsets.UTF_8)
        val validPacket = MegaphonePeerProtocol.encodePacket(
            type = MegaphonePeerProtocol.TYPE_HELLO,
            sequence = 7,
            payload = helloPayload
        )
        val streamBytes = byteArrayOf(0x00, 0x11, 'M'.code.toByte(), 'X'.code.toByte(), 0x7F) + validPacket

        val packet = MegaphonePeerProtocol.readNextPacket(ByteArrayInputStream(streamBytes))
        assertNotNull(packet)
        assertEquals(MegaphonePeerProtocol.TYPE_HELLO, packet!!.type)
        assertEquals(7, packet.sequence)
        assertEquals("Pixel 9", String(packet.payload, 0, packet.payloadLength, Charsets.UTF_8))
    }

    @Test
    fun `readNextPacket returns null on truncated stream`() {
        val truncated = byteArrayOf('M'.code.toByte(), 'G'.code.toByte())
        assertNull(MegaphonePeerProtocol.readNextPacket(ByteArrayInputStream(truncated)))
    }

    @Test
    fun `downsampler reduces 48kHz to 16kHz preserving constant signal`() {
        val downsampler = PcmDownsampler(inputSampleRateHz = 48000, outputSampleRateHz = 16000)
        val input = ShortArray(480) { 12000 }
        val output = ShortArray(480)

        val outCount = downsampler.process(input, input.size, output)
        assertEquals(160, outCount)
        for (i in 0 until outCount) {
            assertEquals(12000, output[i].toInt())
        }
    }

    @Test
    fun `downsampler passes through 16kHz unchanged`() {
        val downsampler = PcmDownsampler(inputSampleRateHz = 16000, outputSampleRateHz = 16000)
        val input = shortArrayOf(10, -20, 30, -40, 50)
        val output = ShortArray(5)

        val outCount = downsampler.process(input, input.size, output)
        assertEquals(5, outCount)
        assertArrayEquals(input, output)
    }
}
