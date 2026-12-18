package io.github.alexeikramm.sovereign.ui.transcribe

import io.github.alexeikramm.sovereign.cleanup.CleanupPassTelemetry
import io.github.alexeikramm.sovereign.data.CleanupMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileProgressTrackerTest {

    @Test
    fun `without estimate, ASR uses audio fraction during replay and locks exact total at ASR end`() {
        var now = 1_000L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_SEGMENT,
            estimatedSegments = null,
            nowMs = { now },
        )

        tracker.onReplayStarted()
        tracker.onAudioFraction(0.5f)
        now = 3_000L
        tracker.onUnitCut()
        now = 5_000L
        tracker.onUnitCut()
        tracker.onUnitCommitted()

        val mid = tracker.snapshot()
        assertEquals(2, mid.asrCut)
        assertEquals(1, mid.cleanupCommitted)
        assertNull(mid.totalSegments)
        assertEquals(0.5f, mid.asrProgress, 0.001f)
        assertEquals(0.25f, mid.cleanupProgress, 0.001f)
        assertEquals(0.5, mid.asrRateSegPerSec!!, 0.001) // 2 seg / 4 s
        assertEquals(0.5, mid.cleanupRateSegPerSec!!, 0.001) // 1 seg / 2 s since first unit at t=3000
        assertEquals("2 segments · 0.5 seg/s", mid.formatAsrSummary())
        assertEquals("1 segments · 0.5 seg/s", mid.formatCleanupSummary())

        now = 6_000L
        tracker.onAsrFinished()
        val afterAsr = tracker.snapshot()
        assertTrue(afterAsr.asrFinished)
        assertEquals(2, afterAsr.totalSegments)
        assertEquals(1f, afterAsr.asrProgress, 0.001f)
        assertEquals(0.5f, afterAsr.cleanupProgress, 0.001f)
        assertEquals("2 / 2 segments · 0.4 seg/s", afterAsr.formatAsrSummary())

        now = 8_000L
        tracker.onUnitCommitted()
        val done = tracker.snapshot()
        assertEquals(2, done.cleanupCommitted)
        assertEquals(2, done.totalSegments)
        assertEquals(1f, done.cleanupProgress, 0.001f)
        assertEquals("2 / 2 segments · 0.4 seg/s", done.formatCleanupSummary())
    }

    @Test
    fun `with estimate, total is max of estimate and cut while running, then exact at ASR end`() {
        var now = 0L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_SEGMENT,
            estimatedSegments = 3,
            nowMs = { now },
        )

        tracker.onReplayStarted()
        now = 1_000L
        tracker.onUnitCut()
        assertEquals(3, tracker.snapshot().totalSegments)
        assertEquals(1f / 3f, tracker.snapshot().asrProgress, 0.001f)

        // Exceed estimate: total grows so bar never exceeds 100%
        now = 2_000L
        tracker.onUnitCut()
        tracker.onUnitCut()
        tracker.onUnitCut()
        val over = tracker.snapshot()
        assertEquals(4, over.asrCut)
        assertEquals(4, over.totalSegments)
        assertEquals(1f, over.asrProgress, 0.001f)
        assertTrue(over.asrProgress <= 1f)

        // Over-estimate case: estimate 10, actual 4 -> locks to 4 on ASR end
        val overEstTracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_SEGMENT,
            estimatedSegments = 10,
            nowMs = { now },
        )
        overEstTracker.onReplayStarted()
        overEstTracker.onUnitCut()
        overEstTracker.onUnitCut()
        assertEquals(10, overEstTracker.snapshot().totalSegments)
        overEstTracker.onAsrFinished()
        assertEquals(2, overEstTracker.snapshot().totalSegments)
        assertEquals(1f, overEstTracker.snapshot().asrProgress, 0.001f)
    }

    @Test
    fun `cleanup never exceeds ASR even if extra commit arrives`() {
        var now = 0L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_SEGMENT,
            estimatedSegments = 5,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        now = 1_000L
        tracker.onUnitCut()
        tracker.onUnitCommitted()
        tracker.onUnitCommitted()

        val snap = tracker.snapshot()
        assertEquals(1, snap.asrCut)
        assertEquals(1, snap.cleanupCommitted)
        assertTrue(snap.cleanupProgress <= snap.asrProgress)
    }

    @Test
    fun `cleanup disabled ignores commits and keeps cleanup disabled flag`() {
        var now = 0L
        val tracker = FileProgressTracker(
            cleanupEnabled = false,
            cleanupMode = CleanupMode.PER_SEGMENT,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        now = 1_000L
        tracker.onUnitCut()
        tracker.onUnitCommitted()
        val snap = tracker.snapshot()
        assertFalse(snap.cleanupEnabled)
        assertEquals(0, snap.cleanupCommitted)
        assertNull(snap.cleanupRateSegPerSec)
    }

    @Test
    fun `per-utterance mode shows 0 slash 1 until committed then 1 slash 1`() {
        var now = 0L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_UTTERANCE,
            estimatedSegments = 4,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        now = 2_000L
        tracker.onUnitCut()
        tracker.onUnitCut()
        tracker.onAsrFinished()

        val draining = tracker.snapshot()
        assertEquals("0 / 1", draining.formatCleanupSummary())
        assertEquals("Cleaning the whole utterance at once", draining.formatPerUtteranceLabel())
        assertEquals(0f, draining.cleanupProgress, 0.001f)
        assertFalse(draining.perUtteranceDone)

        now = 5_000L
        tracker.onUnitCommitted()
        val done = tracker.snapshot()
        assertEquals("1 / 1", done.formatCleanupSummary())
        assertEquals(1f, done.cleanupProgress, 0.001f)
        assertTrue(done.perUtteranceDone)
    }

    @Test
    fun `per-utterance label waits for speech recognition until ASR finishes`() {
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_UTTERANCE,
            estimatedSegments = 2,
            nowMs = { 0L },
        )
        tracker.onReplayStarted()
        tracker.onUnitCut()
        assertEquals("Waiting for speech recognition", tracker.snapshot().formatPerUtteranceLabel())

        tracker.onAsrFinished()
        assertEquals("Cleaning the whole utterance at once", tracker.snapshot().formatPerUtteranceLabel())
    }

    @Test
    fun `per-utterance tok per sec uses the token estimate, not the callback count, under MTP`() {
        var now = 0L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_UTTERANCE,
            estimatedSegments = 1,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        tracker.onUnitCut()
        tracker.onAsrFinished()

        // Speculative decoding: ~2.5 tokens per callback (the on-device ratio was 690 vs 1706).
        now = 1_000L
        tracker.onCleanupChunk(10)
        tracker.onCleanupTokens(25)
        now = 2_000L
        tracker.onCleanupChunk(24)
        tracker.onCleanupTokens(60)

        val snap = tracker.snapshot()
        assertEquals(35.0, snap.perUtteranceTokPerSec!!, 0.1) // not 14 from callbacks
        assertEquals("Cleaning the whole utterance at once · ~35 tok/s", snap.formatPerUtteranceLabel())

        tracker.onUnitCommitted()
        val log = tracker.cleanupCompletionLog()
        assertTrue(log, log.contains("liveChunks=24"))
        assertTrue(log, log.contains("liveTokensEst=60"))
    }

    @Test
    fun `completion logs include counts, elapsed, rate, and estimate drift`() {
        var now = 1_000L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_SEGMENT,
            estimatedSegments = 5,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        now = 2_000L
        tracker.onUnitCut()
        now = 3_000L
        tracker.onUnitCut()
        tracker.onUnitCommitted()
        tracker.onAsrFinished()
        now = 4_000L
        tracker.onUnitCommitted()

        val asrLog = tracker.asrCompletionLog()
        assertTrue(asrLog, asrLog.contains("stage=asr"))
        assertTrue(asrLog, asrLog.contains("segments=2"))
        assertTrue(asrLog, asrLog.contains("estimate=5 drift=-3"))
        assertTrue(asrLog, asrLog.contains("elapsedMs=2000"))
        assertTrue(asrLog, asrLog.contains("rate=1.00 seg/s"))

        val cleanupLog = tracker.cleanupCompletionLog()
        assertTrue(cleanupLog, cleanupLog.contains("stage=cleanup"))
        assertTrue(cleanupLog, cleanupLog.contains("segments=2"))
        assertTrue(cleanupLog, cleanupLog.contains("elapsedMs=2000"))
        assertTrue(cleanupLog, cleanupLog.contains("rate=1.00 seg/s"))
    }

    @Test
    fun `per-utterance mode computes windowed live tok per sec and logs live vs corrected tokens`() {
        var now = 1_000L
        val tracker = FileProgressTracker(
            cleanupEnabled = true,
            cleanupMode = CleanupMode.PER_UTTERANCE,
            estimatedSegments = 3,
            nowMs = { now },
        )
        tracker.onReplayStarted()
        tracker.onUnitCut()
        tracker.onAsrFinished()

        // First chunk alone cannot compute a rate yet
        now = 2_000L
        tracker.onCleanupChunk(1)
        assertNull(tracker.snapshot().perUtteranceTokPerSec)
        assertEquals("Cleaning the whole utterance at once", tracker.snapshot().formatPerUtteranceLabel())

        // 20 chunks over 1.0 s -> 20 tok/s
        now = 3_000L
        tracker.onCleanupChunk(21)
        val mid = tracker.snapshot()
        assertEquals(20.0, mid.perUtteranceTokPerSec!!, 0.1)
        assertEquals("Cleaning the whole utterance at once · ~20 tok/s", mid.formatPerUtteranceLabel())

        // Advance past 2 s window: speed reflects recent window (30 chunks in 1.0 s -> 30 tok/s)
        now = 5_000L
        tracker.onCleanupChunk(51)
        now = 6_000L
        tracker.onCleanupChunk(81)
        val later = tracker.snapshot()
        assertEquals(30.0, later.perUtteranceTokPerSec!!, 0.1)
        assertEquals("Cleaning the whole utterance at once · ~30 tok/s", later.formatPerUtteranceLabel())

        // End of pass: corrected token count from CleanupPassTelemetry
        tracker.onCleanupPass(
            CleanupPassTelemetry(
                index = 1,
                unit = "raw",
                cleanedText = "cleaned",
                cleaned = true,
                tokensBefore = 0,
                tokensAfter = 120,
                turnsInConversation = 0,
                rebuiltAfter = false,
                rebuildReason = null,
                activeMs = 4_000L,
                ttftMs = 150.0,
                decodeTimeMs = 3_850.0,
                promptTokens = 26L,
                generatedTokens = 94L,
                note = "ok",
            ),
        )
        tracker.onUnitCommitted()
        val done = tracker.snapshot()
        assertTrue(done.perUtteranceDone)
        assertEquals("1 / 1", done.formatCleanupSummary())
        assertNull(done.perUtteranceTokPerSec)

        val log = tracker.cleanupCompletionLog()
        assertTrue(log, log.contains("mode=per_utterance"))
        assertTrue(log, log.contains("liveChunks=81"))
        assertTrue(log, log.contains("correctedTokens=94"))
    }
}
