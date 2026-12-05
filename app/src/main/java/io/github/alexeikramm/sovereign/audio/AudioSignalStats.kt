package io.github.alexeikramm.sovereign.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Objective signal metrics computed from raw 16-bit little-endian mono PCM.
 *
 * Pure Kotlin (no Android types) so dBFS, clipping, and DC-offset math are unit-tested on the host.
 */
data class AudioSignalStats(
    val sampleCount: Int,
    val durationSeconds: Double,
    val peakDbfs: Double,
    val rmsDbfs: Double,
    val clippedSamples: Int,
    val dcOffset: Double,
) {
    companion object {
        const val FLOOR_DBFS = -96.0
        private const val FULL_SCALE = 32768.0
        private const val CLIP_THRESHOLD = 32767

        fun fromPcm16Le(pcm: ByteArray, sampleRate: Int = WavRecorder.SAMPLE_RATE): AudioSignalStats {
            val count = pcm.size / 2
            if (count == 0 || sampleRate <= 0) {
                return AudioSignalStats(
                    sampleCount = 0,
                    durationSeconds = 0.0,
                    peakDbfs = FLOOR_DBFS,
                    rmsDbfs = FLOOR_DBFS,
                    clippedSamples = 0,
                    dcOffset = 0.0,
                )
            }

            var peak = 0
            var sumSq = 0.0
            var sum = 0.0
            var clipped = 0

            for (i in 0 until count) {
                val offset = i * 2
                val low = pcm[offset].toInt() and 0xFF
                val high = pcm[offset + 1].toInt()
                val sample = ((high shl 8) or low).toShort().toInt()
                val mag = abs(sample)
                if (mag > peak) peak = mag
                if (mag >= CLIP_THRESHOLD) clipped++
                val norm = sample / FULL_SCALE
                sum += norm
                sumSq += norm * norm
            }

            val rms = sqrt(sumSq / count)
            val peakDbfs = if (peak == 0) FLOOR_DBFS else maxOf(FLOOR_DBFS, 20.0 * log10(peak / FULL_SCALE))
            val rmsDbfs = if (rms <= 0.0) FLOOR_DBFS else maxOf(FLOOR_DBFS, 20.0 * log10(rms))

            return AudioSignalStats(
                sampleCount = count,
                durationSeconds = count.toDouble() / sampleRate,
                peakDbfs = peakDbfs,
                rmsDbfs = rmsDbfs,
                clippedSamples = clipped,
                dcOffset = sum / count,
            )
        }
    }
}
