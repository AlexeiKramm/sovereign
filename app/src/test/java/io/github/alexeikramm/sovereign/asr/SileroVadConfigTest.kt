package io.github.alexeikramm.sovereign.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SileroVadConfigTest {

    @Test
    fun `streaming model uses 600s maxSpeechDuration and pause silence`() {
        val params = SileroVadConfig.paramsFor(
            modelType = AsrModelType.STREAMING_TRANSDUCER,
            pauseSilenceSeconds = 0.8f,
        )
        assertEquals(0.8f, params.minSilenceDuration, 0.0001f)
        assertEquals(600.0f, params.maxSpeechDuration, 0.0001f)
        assertEquals(AsrModels.SAMPLE_RATE, params.sampleRate)
        assertEquals(0.5f, params.threshold, 0.0001f)
        assertEquals(0.25f, params.minSpeechDuration, 0.0001f)
        assertEquals(512, params.windowSize)
    }

    @Test
    fun `offline models use 30s maxSpeechDuration and pause silence`() {
        for (type in listOf(AsrModelType.OFFLINE_WHISPER, AsrModelType.OFFLINE_TRANSDUCER, AsrModelType.OFFLINE_CTC)) {
            val params = SileroVadConfig.paramsFor(
                modelType = type,
                pauseSilenceSeconds = 1.2f,
            )
            assertEquals("for $type", 1.2f, params.minSilenceDuration, 0.0001f)
            assertEquals("for $type", 30.0f, params.maxSpeechDuration, 0.0001f)
        }
    }

    @Test
    fun `pre-pass log formats audioSeconds, estimate, and elapsedMs with US locale`() {
        val log = SileroVadConfig.SegmentCountResult(
            estimatedSegments = 42,
            elapsedMs = 315L,
            audioSeconds = 183.4f,
        ).formatLog()
        assertTrue(log, log.contains("stage=prepass"))
        assertTrue(log, log.contains("audioSec=183.4"))
        assertTrue(log, log.contains("estimate=42"))
        assertTrue(log, log.contains("elapsedMs=315"))
    }
}
