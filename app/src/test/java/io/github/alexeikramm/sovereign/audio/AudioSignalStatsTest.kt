package io.github.alexeikramm.sovereign.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AudioSignalStatsTest {

    private fun pcmOf(vararg samples: Short): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s ->
            val v = s.toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `empty buffer returns floor dBFS and zero duration`() {
        val stats = AudioSignalStats.fromPcm16Le(ByteArray(0), 16_000)
        assertEquals(0, stats.sampleCount)
        assertEquals(0.0, stats.durationSeconds, 1e-6)
        assertEquals(AudioSignalStats.FLOOR_DBFS, stats.peakDbfs, 1e-6)
        assertEquals(AudioSignalStats.FLOOR_DBFS, stats.rmsDbfs, 1e-6)
        assertEquals(0, stats.clippedSamples)
    }

    @Test
    fun `digital silence returns floor dBFS and accurate duration`() {
        val silence = ByteArray(16_000 * 2) // 1.0 s @ 16 kHz
        val stats = AudioSignalStats.fromPcm16Le(silence, 16_000)
        assertEquals(16_000, stats.sampleCount)
        assertEquals(1.0, stats.durationSeconds, 1e-6)
        assertEquals(AudioSignalStats.FLOOR_DBFS, stats.peakDbfs, 1e-6)
        assertEquals(AudioSignalStats.FLOOR_DBFS, stats.rmsDbfs, 1e-6)
        assertEquals(0, stats.clippedSamples)
    }

    @Test
    fun `half-scale square wave measures -6 dBFS peak and RMS with zero DC offset`() {
        val pcm = pcmOf(16384, -16384, 16384, -16384)
        val stats = AudioSignalStats.fromPcm16Le(pcm, 16_000)
        assertEquals(4, stats.sampleCount)
        assertEquals(-6.0206, stats.peakDbfs, 0.01)
        assertEquals(-6.0206, stats.rmsDbfs, 0.01)
        assertEquals(0, stats.clippedSamples)
        assertEquals(0.0, stats.dcOffset, 1e-6)
    }

    @Test
    fun `full-scale samples are counted as clipped`() {
        val pcm = pcmOf(Short.MAX_VALUE, Short.MIN_VALUE, 0, 1000)
        val stats = AudioSignalStats.fromPcm16Le(pcm, 16_000)
        assertEquals(2, stats.clippedSamples)
        assertTrue("Expected peak near 0 dBFS, got ${stats.peakDbfs}", abs(stats.peakDbfs) < 0.01)
    }
}
