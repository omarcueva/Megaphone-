package com.example.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspTest {

    @Test
    fun `mute zeros output regardless of gain and volume`() {
        val output = AudioDsp.processSample(
            sample = 0.75f,
            gainLinear = 4.0f,
            volumeLinear = 1.0f,
            isMuted = true
        )
        assertEquals(0f, output, 0.0001f)
    }

    @Test
    fun `soft clipping prevents samples from exceeding unity`() {
        val gain = AudioDsp.dbToLinearGain(18f)
        val output = AudioDsp.processSample(
            sample = 0.9f,
            gainLinear = gain,
            volumeLinear = 1.0f,
            isMuted = false
        )
        assertTrue("Expected soft-clipped output <= 1.0f, got $output", output <= 1.0f)
        assertTrue("Expected positive output > 0.8f, got $output", output > 0.8f)
    }

    @Test
    fun `volume slider scales output linearly`() {
        val full = AudioDsp.processSample(
            sample = 0.25f,
            gainLinear = 1.0f,
            volumeLinear = 1.0f,
            isMuted = false
        )
        val half = AudioDsp.processSample(
            sample = 0.25f,
            gainLinear = 1.0f,
            volumeLinear = 0.5f,
            isMuted = false
        )
        assertEquals(0.25f, full, 0.0001f)
        assertEquals(0.125f, half, 0.0001f)
    }

    @Test
    fun `dbfs meter clamps silence and full scale cleanly`() {
        assertEquals(-54f, AudioDsp.rmsToDbfs(0f), 0.01f)
        assertEquals(0f, AudioDsp.dbfsToNormalizedMeter(-54f), 0.01f)
        assertEquals(1f, AudioDsp.dbfsToNormalizedMeter(0f), 0.01f)
    }

    @Test
    fun `dsp chain attenuates constant DC offset hum`() {
        val chain = MicrophoneDspChain(sampleRateHz = 48000)
        var lastOut = 1f
        repeat(4000) {
            lastOut = chain.processSample(
                rawSample = 0.2f, // Constant DC offset
                gainLinear = 1.0f,
                volumeLinear = 1.0f,
                isMuted = false,
                enableNoiseGate = false
            )
        }
        assertTrue("Expected DC offset to decay near 0, got $lastOut", kotlin.math.abs(lastOut) < 0.01f)
    }
}
