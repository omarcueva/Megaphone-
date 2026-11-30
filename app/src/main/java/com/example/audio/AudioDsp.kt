package com.example.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

object AudioDsp {

    private const val SOFT_CLIP_THRESHOLD = 0.82f
    private const val MIN_DBFS = -54f

    fun dbToLinearGain(db: Float): Float {
        return 10.0.pow((db.coerceIn(0f, 24f) / 20.0)).toFloat()
    }

    /**
     * Stateless sample processing: mute gating, input gain, smooth soft-knee limiting, and output volume.
     */
    fun processSample(
        sample: Float,
        gainLinear: Float,
        volumeLinear: Float,
        isMuted: Boolean
    ): Float {
        if (isMuted) return 0f

        val amplified = sample * gainLinear
        val limited = softClip(amplified)
        return (limited * volumeLinear.coerceIn(0f, 1f)).coerceIn(-1f, 1f)
    }

    /**
     * Soft-knee saturation above [SOFT_CLIP_THRESHOLD] to avoid harsh digital clipping
     * when high input gain is applied.
     */
    fun softClip(x: Float): Float {
        val magnitude = abs(x)
        if (magnitude <= SOFT_CLIP_THRESHOLD) return x
        val sign = if (x >= 0f) 1f else -1f
        val excess = (magnitude - SOFT_CLIP_THRESHOLD) / (1f - SOFT_CLIP_THRESHOLD)
        val compressed = SOFT_CLIP_THRESHOLD + (1f - SOFT_CLIP_THRESHOLD) * tanh(excess.toDouble()).toFloat()
        return sign * compressed.coerceAtMost(1f)
    }

    fun computeRms(buffer: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        var sumSquares = 0.0
        for (i in 0 until count) {
            val s = buffer[i].toDouble()
            sumSquares += s * s
        }
        return sqrt(sumSquares / count).toFloat()
    }

    fun rmsToDbfs(rms: Float): Float {
        if (rms <= 1e-6f) return MIN_DBFS
        return (20f * log10(rms)).coerceIn(MIN_DBFS, 0f)
    }

    fun dbfsToNormalizedMeter(dbfs: Float): Float {
        return ((dbfs - MIN_DBFS) / -MIN_DBFS).coerceIn(0f, 1f)
    }

    fun estimatePeak(buffer: FloatArray, count: Int): Float {
        var peak = 0f
        for (i in 0 until count) {
            peak = max(peak, abs(buffer[i]))
        }
        return peak
    }
}

/**
 * Stateful zero-allocation audio conditioner for real-time microphone streaming:
 * - Removes DC offset and sub-40Hz electrical hum (1st-order high-pass filter)
 * - Smoothly attenuates idle circuit hiss via a soft downward noise gate
 * - Applies input gain, soft-knee limiter, and output volume
 */
class MicrophoneDspChain(sampleRateHz: Int = 48000) {
    private var prevIn = 0f
    private var prevOut = 0f
    private var envelope = 0f
    private var gateGain = 0f

    private val dcCoeff = 0.995f
    private val envAttack = 1f - kotlin.math.exp(-1.0 / (0.003 * sampleRateHz)).toFloat()
    private val envRelease = 1f - kotlin.math.exp(-1.0 / (0.080 * sampleRateHz)).toFloat()
    private val gateOpenCoeff = 1f - kotlin.math.exp(-1.0 / (0.004 * sampleRateHz)).toFloat()
    private val gateCloseCoeff = 1f - kotlin.math.exp(-1.0 / (0.120 * sampleRateHz)).toFloat()

    // Threshold ~ -46 dBFS (~0.005 linear)
    private val noiseThreshold = 0.0045f
    private val idleFloorGain = 0.08f

    fun processSample(
        rawSample: Float,
        gainLinear: Float,
        volumeLinear: Float,
        isMuted: Boolean,
        enableNoiseGate: Boolean = true
    ): Float {
        if (isMuted) {
            // Keep filter state clean and output digital silence
            prevIn = rawSample
            prevOut = 0f
            return 0f
        }

        // 1. DC-blocking high-pass filter removes electrical bias / 50-60Hz rumble
        val hp = rawSample - prevIn + dcCoeff * prevOut
        prevIn = rawSample
        prevOut = hp

        // 2. Soft noise gate reduces ambient electronic hiss between words
        val conditioned = if (enableNoiseGate) {
            val level = abs(hp)
            val envCoeff = if (level > envelope) envAttack else envRelease
            envelope += envCoeff * (level - envelope)

            val targetGate = if (envelope >= noiseThreshold) 1f else idleFloorGain
            val gateCoeff = if (targetGate > gateGain) gateOpenCoeff else gateCloseCoeff
            gateGain += gateCoeff * (targetGate - gateGain)
            hp * gateGain
        } else {
            hp
        }

        // 3. Amplify + soft-knee limit + scale by output volume
        val amplified = conditioned * gainLinear
        val limited = AudioDsp.softClip(amplified)
        return (limited * volumeLinear.coerceIn(0f, 1f)).coerceIn(-1f, 1f)
    }

    fun reset() {
        prevIn = 0f
        prevOut = 0f
        envelope = 0f
        gateGain = 0f
    }
}
