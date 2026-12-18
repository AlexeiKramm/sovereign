package io.github.alexeikramm.sovereign.ui.transcribe

import io.github.alexeikramm.sovereign.cleanup.CleanupPassTelemetry
import io.github.alexeikramm.sovereign.data.CleanupMode
import io.github.alexeikramm.sovereign.engine.MonotonicClock
import java.util.Locale

/**
 * Immutable UI snapshot of a Transcribe File run.
 *
 * Both stages are reported in one unit — segments — with a shared denominator once known so the
 * visual gap between the two bars is the cleanup backlog (D-152).
 */
data class FileProgressSnapshot(
    val asrCut: Int,
    val cleanupCommitted: Int,
    val totalSegments: Int?,
    val asrFinished: Boolean,
    val audioFraction: Float,
    val asrRateSegPerSec: Double?,
    val cleanupRateSegPerSec: Double?,
    val perUtteranceTokPerSec: Double? = null,
    val cleanupEnabled: Boolean,
    val cleanupMode: CleanupMode,
) {
    val perUtteranceDone: Boolean
        get() = cleanupMode == CleanupMode.PER_UTTERANCE && cleanupCommitted >= 1

    val asrProgress: Float
        get() = when {
            asrFinished -> 1f
            totalSegments != null && totalSegments > 0 ->
                (asrCut.toFloat() / totalSegments).coerceIn(0f, 1f)
            else -> audioFraction.coerceIn(0f, 1f)
        }

    val cleanupProgress: Float
        get() {
            if (!cleanupEnabled) return 0f
            if (cleanupMode == CleanupMode.PER_UTTERANCE) {
                return if (perUtteranceDone) 1f else 0f
            }
            if (asrFinished && asrCut == 0) return 1f
            val total = totalSegments
            return if (total != null && total > 0) {
                (cleanupCommitted.toFloat() / total).coerceIn(0f, asrProgress)
            } else if (asrCut > 0) {
                ((cleanupCommitted.toFloat() / asrCut) * asrProgress).coerceIn(0f, asrProgress)
            } else {
                0f
            }
        }

    fun formatAsrSummary(): String = buildString {
        if (totalSegments != null) {
            append("$asrCut / $totalSegments segments")
        } else {
            append("$asrCut segments")
        }
        asrRateSegPerSec?.let { rate ->
            append(" · ")
            append(String.format(Locale.US, "%.1f seg/s", rate))
        }
    }

    fun formatCleanupSummary(): String {
        if (cleanupMode == CleanupMode.PER_UTTERANCE) {
            return if (perUtteranceDone) "1 / 1" else "0 / 1"
        }
        return buildString {
            if (totalSegments != null) {
                append("$cleanupCommitted / $totalSegments segments")
            } else {
                append("$cleanupCommitted segments")
            }
            cleanupRateSegPerSec?.let { rate ->
                append(" · ")
                append(String.format(Locale.US, "%.1f seg/s", rate))
            }
        }
    }

    fun formatPerUtteranceLabel(): String {
        // The single pass starts only after ASR has flushed, so do not claim it is cleaning yet.
        if (!asrFinished) return "Waiting for speech recognition"
        val tokRate = perUtteranceTokPerSec
        return if (tokRate != null && tokRate >= 0.5) {
            String.format(Locale.US, "Cleaning the whole utterance at once · ~%.0f tok/s", tokRate)
        } else {
            "Cleaning the whole utterance at once"
        }
    }
}

/**
 * Pure Kotlin progress counter and rate calculator for Transcribe File (no Android/Compose).
 *
 * Thread-safe: ASR callbacks run on the ASR worker, cleanup callbacks on the main/cleanup thread,
 * and replay fraction updates on the file coroutine.
 */
class FileProgressTracker(
    private val cleanupEnabled: Boolean,
    private val cleanupMode: CleanupMode,
    private val estimatedSegments: Int? = null,
    private val nowMs: () -> Long = MonotonicClock::nowMs,
) {
    private var replayStartedAtMs: Long? = null
    private var asrFinishedAtMs: Long? = null
    private var firstCleanupUnitAtMs: Long? = null
    private var lastCleanupCommitAtMs: Long? = null

    private var asrCut: Int = 0
    private var cleanupCommitted: Int = 0
    private var audioFraction: Float = 0f
    private var asrFinished: Boolean = false

    // Per-utterance live token speed: sliding windows of (timestampMs, running count). Stream
    // callbacks undercount tokens under speculative decoding (several tokens per callback), so the
    // word-based token estimate is preferred whenever the engine supplies one.
    private val chunkSamples = ArrayDeque<Pair<Long, Int>>()
    private var liveChunksEmitted: Int = 0
    private val tokenSamples = ArrayDeque<Pair<Long, Int>>()
    private var liveTokensEstimated: Int = 0
    private var correctedGeneratedTokens: Long? = null

    @Synchronized
    fun onReplayStarted() {
        if (replayStartedAtMs == null) {
            replayStartedAtMs = nowMs()
        }
    }

    @Synchronized
    fun onAudioFraction(fraction: Float) {
        if (!asrFinished) {
            audioFraction = fraction.coerceIn(0f, 1f)
        }
    }

    @Synchronized
    fun onUnitCut() {
        val now = nowMs()
        if (replayStartedAtMs == null) replayStartedAtMs = now
        asrCut++
        if (cleanupEnabled && cleanupMode == CleanupMode.PER_SEGMENT && firstCleanupUnitAtMs == null) {
            firstCleanupUnitAtMs = now
        }
    }

    @Synchronized
    fun onAsrFinished() {
        if (asrFinished) return
        val now = nowMs()
        asrFinished = true
        asrFinishedAtMs = now
        audioFraction = 1f
        if (cleanupEnabled && cleanupMode == CleanupMode.PER_UTTERANCE && firstCleanupUnitAtMs == null && asrCut > 0) {
            firstCleanupUnitAtMs = now
        }
    }

    @Synchronized
    fun onCleanupChunk(chunksEmitted: Int) {
        if (!cleanupEnabled || cleanupMode != CleanupMode.PER_UTTERANCE) return
        liveChunksEmitted = maxOf(liveChunksEmitted, chunksEmitted)
        addWindowed(chunkSamples, liveChunksEmitted)
    }

    @Synchronized
    fun onCleanupTokens(estimatedTokens: Int) {
        if (!cleanupEnabled || cleanupMode != CleanupMode.PER_UTTERANCE) return
        liveTokensEstimated = maxOf(liveTokensEstimated, estimatedTokens)
        addWindowed(tokenSamples, liveTokensEstimated)
    }

    private fun addWindowed(samples: ArrayDeque<Pair<Long, Int>>, value: Int) {
        val now = nowMs()
        samples.addLast(now to value)
        val cutoff = now - TOKEN_RATE_WINDOW_MS
        while (samples.size > 2 && samples.first().first < cutoff) {
            samples.removeFirst()
        }
    }

    private fun windowRate(samples: ArrayDeque<Pair<Long, Int>>): Double? {
        if (samples.size < 2) return null
        val first = samples.first()
        val last = samples.last()
        val dtMs = last.first - first.first
        val dCount = last.second - first.second
        return if (dtMs > 0L && dCount > 0) dCount.toDouble() / (dtMs / 1000.0) else null
    }

    @Synchronized
    fun onCleanupPass(pass: CleanupPassTelemetry) {
        if (!cleanupEnabled || cleanupMode != CleanupMode.PER_UTTERANCE) return
        correctedGeneratedTokens = pass.generatedTokens
    }

    @Synchronized
    fun onUnitCommitted() {
        if (!cleanupEnabled) return
        val now = nowMs()
        if (cleanupMode == CleanupMode.PER_UTTERANCE) {
            cleanupCommitted = 1
            lastCleanupCommitAtMs = now
        } else {
            cleanupCommitted = (cleanupCommitted + 1).coerceAtMost(asrCut)
            lastCleanupCommitAtMs = now
        }
    }

    @Synchronized
    fun snapshot(): FileProgressSnapshot {
        val now = nowMs()
        val total = when {
            asrFinished -> asrCut
            estimatedSegments != null && estimatedSegments > 0 -> maxOf(estimatedSegments, asrCut)
            else -> null
        }

        val asrElapsedMs = replayStartedAtMs?.let { start ->
            ((asrFinishedAtMs ?: now) - start).coerceAtLeast(0L)
        } ?: 0L
        val asrRate = if (asrCut > 0 && asrElapsedMs > 0L) {
            asrCut.toDouble() / (asrElapsedMs / 1000.0)
        } else {
            null
        }

        val cleanupRate = if (cleanupEnabled && cleanupMode == CleanupMode.PER_SEGMENT) {
            val cleanupDone = asrFinished && cleanupCommitted >= asrCut
            val endMs = if (cleanupDone && lastCleanupCommitAtMs != null) lastCleanupCommitAtMs!! else now
            val cleanupElapsedMs = firstCleanupUnitAtMs?.let { start ->
                (endMs - start).coerceAtLeast(0L)
            } ?: 0L
            if (cleanupCommitted > 0 && cleanupElapsedMs > 0L) {
                cleanupCommitted.toDouble() / (cleanupElapsedMs / 1000.0)
            } else {
                null
            }
        } else {
            null
        }

        val perUtteranceTokRate = if (
            cleanupEnabled &&
            cleanupMode == CleanupMode.PER_UTTERANCE &&
            cleanupCommitted == 0
        ) {
            if (tokenSamples.isNotEmpty()) windowRate(tokenSamples) else windowRate(chunkSamples)
        } else {
            null
        }

        return FileProgressSnapshot(
            asrCut = asrCut,
            cleanupCommitted = cleanupCommitted,
            totalSegments = total,
            asrFinished = asrFinished,
            audioFraction = audioFraction,
            asrRateSegPerSec = asrRate,
            cleanupRateSegPerSec = cleanupRate,
            perUtteranceTokPerSec = perUtteranceTokRate,
            cleanupEnabled = cleanupEnabled,
            cleanupMode = cleanupMode,
        )
    }

    @Synchronized
    fun asrCompletionLog(): String {
        val elapsedMs = replayStartedAtMs?.let { start ->
            ((asrFinishedAtMs ?: nowMs()) - start).coerceAtLeast(0L)
        } ?: 0L
        val rate = if (asrCut > 0 && elapsedMs > 0L) asrCut.toDouble() / (elapsedMs / 1000.0) else 0.0
        val estimatePart = estimatedSegments?.let { est ->
            " estimate=$est drift=${asrCut - est}"
        } ?: ""
        return String.format(
            Locale.US,
            "stage=asr segments=%d%s elapsedMs=%d rate=%.2f seg/s",
            asrCut,
            estimatePart,
            elapsedMs,
            rate,
        )
    }

    @Synchronized
    fun cleanupCompletionLog(): String {
        val endMs = lastCleanupCommitAtMs ?: nowMs()
        val elapsedMs = firstCleanupUnitAtMs?.let { start ->
            (endMs - start).coerceAtLeast(0L)
        } ?: 0L
        if (cleanupMode == CleanupMode.PER_UTTERANCE) {
            val estimatePart = if (liveTokensEstimated > 0) " liveTokensEst=$liveTokensEstimated" else ""
            val correctedPart = correctedGeneratedTokens?.let { " correctedTokens=$it" } ?: ""
            return String.format(
                Locale.US,
                "stage=cleanup mode=per_utterance committed=%d liveChunks=%d%s%s elapsedMs=%d",
                cleanupCommitted,
                liveChunksEmitted,
                estimatePart,
                correctedPart,
                elapsedMs,
            )
        }
        val rate = if (cleanupCommitted > 0 && elapsedMs > 0L) {
            cleanupCommitted.toDouble() / (elapsedMs / 1000.0)
        } else {
            0.0
        }
        return String.format(
            Locale.US,
            "stage=cleanup segments=%d elapsedMs=%d rate=%.2f seg/s",
            cleanupCommitted,
            elapsedMs,
            rate,
        )
    }

    companion object {
        private const val TOKEN_RATE_WINDOW_MS = 2_000L
    }
}
