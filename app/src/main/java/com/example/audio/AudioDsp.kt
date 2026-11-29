package com.example.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

object AudioDsp {

    private const val SOFT_CLIP_THRESHOLD = 0.80f
    private const val MIN_DBFS = -54f

    fun dbToLinearGain(db: Float): Float {
        return 10.0.pow((db.coerceIn(0f, 24f) / 20.0)).toFloat()
    }

    /**
     * Applies mute gating, input gain, smooth soft-knee limiting, and output volume.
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
