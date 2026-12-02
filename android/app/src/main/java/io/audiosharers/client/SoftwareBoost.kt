package io.audiosharers.client

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure Kotlin, live-adjustable software boost for little-endian PCM audio.
 *
 * Does not depend on Android's optional LoudnessEnhancer effect engine, which
 * can be unavailable on some devices or audio routes. Disabled boost returns
 * the original bytes unchanged and does not allocate.
 *
 * mB: 100 millibels = 1 dB; gain = 10^(mB/2000).
 * Boosted samples receive a gentle soft limit to avoid hard digital clipping.
 * The limiter is not a substitute for a proper look-ahead compressor; very
 * high gains can still sound distorted.
 */
internal object SoftwareBoost {
    fun apply(pcm: ByteArray, floatingPoint: Boolean, gainMb: Int): ByteArray {
        if (gainMb <= 0 || pcm.isEmpty()) return pcm
        val bytesPerSample = if (floatingPoint) 4 else 2
        require(pcm.size % bytesPerSample == 0) { "PCM data must contain complete samples" }
        val gain = 10.0.pow(gainMb.coerceIn(0, 3000) / 2000.0).toFloat()
        val result = pcm.copyOf()
        var i = 0
        while (i < pcm.size) {
            if (floatingPoint) {
                val bits = (pcm[i].toInt() and 255) or
                    ((pcm[i + 1].toInt() and 255) shl 8) or
                    ((pcm[i + 2].toInt() and 255) shl 16) or
                    ((pcm[i + 3].toInt() and 255) shl 24)
                val adjusted = softLimit(Float.fromBits(bits) * gain).toBits()
                result[i] = adjusted.toByte()
                result[i + 1] = (adjusted ushr 8).toByte()
                result[i + 2] = (adjusted ushr 16).toByte()
                result[i + 3] = (adjusted ushr 24).toByte()
            } else {
                val bits = (pcm[i].toInt() and 255) or
                    ((pcm[i + 1].toInt() and 255) shl 8)
                val sample = bits.toShort().toInt()
                val adjusted = (softLimit(sample / 32768f * gain) * 32767f)
                    .roundToInt().coerceIn(-32768, 32767)
                result[i] = adjusted.toByte()
                result[i + 1] = (adjusted ushr 8).toByte()
            }
            i += bytesPerSample
        }
        return result
    }

    private fun softLimit(value: Float): Float {
        if (!value.isFinite()) return 0f
        val magnitude = abs(value.toDouble())
        if (magnitude <= 0.88) return value
        val limited = 0.88 + 0.12 * (1.0 - exp(-(magnitude - 0.88) / 0.12))
        return if (value < 0f) -limited.toFloat() else limited.toFloat()
    }
}
