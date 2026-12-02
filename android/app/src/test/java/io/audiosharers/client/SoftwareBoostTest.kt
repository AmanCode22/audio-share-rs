package io.audiosharers.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftwareBoostTest {
    private fun s16(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte())
    private fun asS16(data: ByteArray): Int =
        ((data[0].toInt() and 255) or ((data[1].toInt() and 255) shl 8)).toShort().toInt()
    private fun f32(value: Float): ByteArray {
        val n = value.toBits()
        return byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())
    }
    private fun asF32(data: ByteArray): Float = Float.fromBits(
        (data[0].toInt() and 255) or ((data[1].toInt() and 255) shl 8) or
            ((data[2].toInt() and 255) shl 16) or ((data[3].toInt() and 255) shl 24)
    )

    @Test fun disabledBoostDoesNotAllocateOrChangePcm() {
        val original = s16(-4000)
        assertSame(original, SoftwareBoost.apply(original, false, 0))
        assertSame(original, SoftwareBoost.apply(original, false, -50))
    }

    @Test fun pcm16PositiveBoostWorksAndDoesNotModifyInput() {
        val original = s16(2000)
        val boosted = SoftwareBoost.apply(original, false, 600)
        assertTrue(asS16(boosted) > 3500)
        assertEquals(2000, asS16(original))
    }

    @Test fun pcm16LimitsLoudSamplesSafely() {
        val boosted = SoftwareBoost.apply(s16(30000), false, 3000)
        assertTrue(asS16(boosted) > 0)
        assertTrue(asS16(boosted) <= 32767)
    }

    @Test fun floatBoostWorksAndHandlesNonFiniteSamples() {
        assertTrue(asF32(SoftwareBoost.apply(f32(-0.1f), true, 600)) < -0.15f)
        assertEquals(0f, asF32(SoftwareBoost.apply(f32(Float.NaN), true, 300)), 0f)
        assertEquals(0f, asF32(SoftwareBoost.apply(f32(Float.POSITIVE_INFINITY), true, 300)), 0f)
    }
}
