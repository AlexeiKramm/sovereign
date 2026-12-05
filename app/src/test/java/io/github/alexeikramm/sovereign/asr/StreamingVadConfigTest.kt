package io.github.alexeikramm.sovereign.asr

import io.github.alexeikramm.sovereign.floating.FloatingOverlayService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingVadConfigTest {

    @Test
    fun `streaming VAD maxSpeechDuration matches 10-minute capture ceiling instead of 30s`() {
        assertEquals(600.0f, LocalAsrEngine.STREAMING_VAD_MAX_SPEECH_SECONDS, 0.001f)
    }

    @Test
    fun `manual stop post-roll is bounded to a brief trailing-consonant window`() {
        val postRoll = FloatingOverlayService.MANUAL_STOP_POST_ROLL_MS
        assertTrue("Expected post-roll in 100..300 ms, got $postRoll", postRoll in 100L..300L)
    }
}
