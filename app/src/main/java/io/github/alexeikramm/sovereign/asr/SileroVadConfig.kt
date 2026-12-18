package io.github.alexeikramm.sovereign.asr

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import io.github.alexeikramm.sovereign.engine.MonotonicClock
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * Single source of truth for Silero VAD configuration across:
 * - [LocalAsrEngine] (streaming transducer: 600 s max speech),
 * - [OfflineVadAsrEngine] (offline Whisper/Parakeet: 30 s max speech),
 * - [AudioSegmenter] (explicit max speech bound), and
 * - the Transcribe File segment-count pre-pass ([countSegments]), so the pre-pass estimate cannot
 *   drift from the real cutter (D-152).
 */
object SileroVadConfig {

    const val MODEL_ASSET = "silero_vad.onnx"
    const val DEFAULT_THRESHOLD = 0.5f
    const val DEFAULT_MIN_SPEECH_SECONDS = 0.25f
    const val DEFAULT_WINDOW_SIZE = 512
    const val OFFLINE_MAX_SPEECH_SECONDS = 30.0f
    const val STREAMING_MAX_SPEECH_SECONDS = LocalAsrEngine.STREAMING_VAD_MAX_SPEECH_SECONDS
    private const val PREPASS_FRAME_SAMPLES = 1_600 // 100 ms at 16 kHz, matching file replay

    data class Params(
        val minSilenceDuration: Float,
        val maxSpeechDuration: Float,
        val sampleRate: Int = AsrModels.SAMPLE_RATE,
        val threshold: Float = DEFAULT_THRESHOLD,
        val minSpeechDuration: Float = DEFAULT_MIN_SPEECH_SECONDS,
        val windowSize: Int = DEFAULT_WINDOW_SIZE,
    )

    data class SegmentCountResult(
        val estimatedSegments: Int,
        val elapsedMs: Long,
        val audioSeconds: Float,
    ) {
        fun formatLog(): String = String.format(
            Locale.US,
            "stage=prepass audioSec=%.1f estimate=%d elapsedMs=%d",
            audioSeconds,
            estimatedSegments,
            elapsedMs,
        )
    }

    /** Pure parameter resolver, unit-tested without native sherpa-onnx libraries. */
    fun paramsFor(
        modelType: AsrModelType,
        pauseSilenceSeconds: Float,
        sampleRate: Int = AsrModels.SAMPLE_RATE,
    ): Params = Params(
        minSilenceDuration = pauseSilenceSeconds,
        maxSpeechDuration = if (modelType == AsrModelType.STREAMING_TRANSDUCER) {
            STREAMING_MAX_SPEECH_SECONDS
        } else {
            OFFLINE_MAX_SPEECH_SECONDS
        },
        sampleRate = sampleRate,
    )

    fun build(
        minSilenceDuration: Float,
        maxSpeechDuration: Float,
        sampleRate: Int = AsrModels.SAMPLE_RATE,
    ): VadModelConfig = build(
        Params(
            minSilenceDuration = minSilenceDuration,
            maxSpeechDuration = maxSpeechDuration,
            sampleRate = sampleRate,
        ),
    )

    fun build(params: Params): VadModelConfig = VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = MODEL_ASSET,
            threshold = params.threshold,
            minSilenceDuration = params.minSilenceDuration,
            minSpeechDuration = params.minSpeechDuration,
            windowSize = params.windowSize,
            maxSpeechDuration = params.maxSpeechDuration,
        ),
        sampleRate = params.sampleRate,
        numThreads = 1,
        provider = "cpu",
    )

    fun buildFor(
        modelType: AsrModelType,
        pauseSilenceSeconds: Float,
        sampleRate: Int = AsrModels.SAMPLE_RATE,
    ): VadModelConfig = build(paramsFor(modelType, pauseSilenceSeconds, sampleRate))

    /**
     * Runs a standalone Silero VAD pass over [samples] using the active model's VAD settings,
     * only to count speech segments. Never touches the live ASR pipeline.
     *
     * Returns null if VAD initialisation or execution fails (caller falls back to audio-fraction
     * progress); rethrows [CancellationException] immediately if [isCancelled] becomes true.
     */
    fun countSegments(
        samples: FloatArray,
        assetManager: AssetManager,
        modelType: AsrModelType,
        pauseSilenceSeconds: Float,
        sampleRate: Int = AsrModels.SAMPLE_RATE,
        isCancelled: () -> Boolean = { false },
    ): SegmentCountResult? {
        val startedAt = MonotonicClock.nowMs()
        val audioSeconds = samples.size.toFloat() / sampleRate
        if (samples.isEmpty()) {
            return SegmentCountResult(estimatedSegments = 0, elapsedMs = 0L, audioSeconds = 0f)
        }
        return try {
            val vad = Vad(
                assetManager = assetManager,
                config = buildFor(
                    modelType = modelType,
                    pauseSilenceSeconds = pauseSilenceSeconds,
                    sampleRate = sampleRate,
                ),
            )
            var count = 0
            try {
                var offset = 0
                while (offset < samples.size) {
                    if (isCancelled()) throw CancellationException("Segment pre-pass cancelled")
                    val end = minOf(offset + PREPASS_FRAME_SAMPLES, samples.size)
                    vad.acceptWaveform(samples.copyOfRange(offset, end))
                    while (!vad.empty()) {
                        val seg = vad.front().samples
                        vad.pop()
                        if (seg.isNotEmpty()) count++
                    }
                    offset = end
                }
                vad.flush()
                while (!vad.empty()) {
                    val seg = vad.front().samples
                    vad.pop()
                    if (seg.isNotEmpty()) count++
                }
            } finally {
                vad.release()
            }
            val elapsedMs = (MonotonicClock.nowMs() - startedAt).coerceAtLeast(0L)
            SegmentCountResult(
                estimatedSegments = count,
                elapsedMs = elapsedMs,
                audioSeconds = audioSeconds,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }
}
