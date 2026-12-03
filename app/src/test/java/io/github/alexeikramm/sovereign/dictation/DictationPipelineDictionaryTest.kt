package io.github.alexeikramm.sovereign.dictation

import io.github.alexeikramm.sovereign.asr.AsrEngine
import io.github.alexeikramm.sovereign.asr.ListenerTimings
import io.github.alexeikramm.sovereign.asr.LocalAsrEngine
import io.github.alexeikramm.sovereign.cleanup.CleanupEngine
import io.github.alexeikramm.sovereign.cleanup.CleanupPass
import io.github.alexeikramm.sovereign.cleanup.CleanupPassTelemetry
import io.github.alexeikramm.sovereign.cleanup.CleanupPrompt
import io.github.alexeikramm.sovereign.cleanup.SeamSource
import io.github.alexeikramm.sovereign.data.CleanupMode
import io.github.alexeikramm.sovereign.data.DictionaryEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies deterministic pre-LLM dictionary replacement inside [DictationPipeline]:
 * - `rawText` stays true unmodified ASR output for History diffs;
 * - grey `provisionalText` shows the fixed term immediately;
 * - `PER_SEGMENT`, `PER_UTTERANCE`, cleanup-OFF, and `rawSeamContext` all receive the replaced text;
 * - dictionary entries are snapshotted once in `begin()` (zero per-unit lookups).
 */
class DictationPipelineDictionaryTest {

    private class ScriptedAsrEngine(
        private val units: List<String>,
    ) : AsrEngine {
        private var index = 0
        private var pending: String? = null

        override fun load(): LocalAsrEngine.Availability = LocalAsrEngine.Availability.Loaded
        override fun startSession(language: String, hotwords: String) {
            index = 0
            pending = null
        }
        override fun accept(samples: FloatArray, count: Int): String? {
            if (index >= units.size) return null
            pending = units[index++]
            return pending
        }
        override fun isSpeechDetected(): Boolean = true
        override fun isEndpoint(): Boolean = pending != null
        override fun result(): String = pending.orEmpty()
        override fun resetSegment() { pending = null }
        override fun finish(): String = ""
        override fun abort() { pending = null }
    }

    private class RecordingCleanupEngine(
        private val transform: (String) -> String = { it.trim() },
    ) : CleanupEngine {
        override val isLoaded: Boolean = true
        override val lastLoadMs: Long = 0L
        override val tokenCount: Int get() = 0
        override val contextTokens: Int get() = 0

        val receivedUnits = mutableListOf<String>()

        override suspend fun load(): Result<Unit> = Result.success(Unit)
        override suspend fun clean(unit: String, rules: String): CleanupPass {
            receivedUnits.add(unit)
            return CleanupPass(unit = unit, text = transform(unit), cleaned = true, note = "fake")
        }
        override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass =
            CleanupPass.failed(messages.user, "unused")

        override fun unload() {}
    }

    private val frameBytes = ByteArray(320)

    @Test
    fun `per-segment hands replaced unit to cleanup, updates grey preview, keeps rawText unmodified, and reads dictionary once per utterance`() = runBlocking {
        val asr = ScriptedAsrEngine(listOf("I use Sharapa Onks daily", "with litert on device"))
        val cleaner = RecordingCleanupEngine { "$it." }
        var dictionaryReads = 0
        val entries = listOf(
            DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("Sharapa Onks")),
            DictionaryEntry(correct = "LiteRT"),
        )
        val seenProvisionals = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 0 },
            cleanupMode = { CleanupMode.PER_SEGMENT },
            dictionaryEntries = {
                dictionaryReads++
                entries
            },
            onText = { _, _, provisional ->
                if (provisional.isNotBlank()) seenProvisionals.add(provisional)
            },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val finalText = pipeline.finish()

        assertEquals(1, dictionaryReads)
        assertEquals(
            listOf("I use sherpa-onnx daily", "with LiteRT on device"),
            cleaner.receivedUnits,
        )
        assertEquals("I use Sharapa Onks daily with litert on device", pipeline.rawText)
        assertTrue(seenProvisionals.any { it.contains("sherpa-onnx") })
        assertEquals("I use sherpa-onnx daily. with LiteRT on device.", finalText)
    }

    @Test
    fun `rawSeamContext keeps deterministic dictionary replacement in rawTail across passes`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "We should keep Sharapa Onks for streaming.",
                "It runs fast on phone",
            ),
        )
        val cleaner = RecordingCleanupEngine { it.trim() }
        val telemetry = mutableListOf<CleanupPassTelemetry>()
        val entries = listOf(
            DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("Sharapa Onks")),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 3 },
            rawSeamContext = { true },
            cleanupMode = { CleanupMode.PER_SEGMENT },
            dictionaryEntries = { entries },
            onText = { _, _, _ -> },
            onCleanupPass = { telemetry.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.finish()

        assertEquals(2, telemetry.size)
        assertEquals(SeamSource.RAW, telemetry[1].seamSource)
        assertTrue(
            "Second pass raw seam should contain sherpa-onnx, not Sharapa Onks: ${cleaner.receivedUnits[1]}",
            cleaner.receivedUnits[1].contains("sherpa-onnx") &&
                !cleaner.receivedUnits[1].contains("Sharapa Onks"),
        )
    }

    @Test
    fun `per-utterance applies dictionary replacement before single-pass cleanup while keeping rawText raw`() = runBlocking {
        val asr = ScriptedAsrEngine(listOf("Testing Sharapa Onks", "and litert"))
        val cleaner = RecordingCleanupEngine { "$it." }
        val entries = listOf(
            DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("Sharapa Onks")),
            DictionaryEntry(correct = "LiteRT"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 0 },
            cleanupMode = { CleanupMode.PER_UTTERANCE },
            dictionaryEntries = { entries },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val finalText = pipeline.finish()

        assertEquals(listOf("Testing sherpa-onnx and LiteRT"), cleaner.receivedUnits)
        assertEquals("Testing Sharapa Onks and litert", pipeline.rawText)
        assertEquals("Testing sherpa-onnx and LiteRT.", finalText)
    }

    @Test
    fun `cleanup off still commits deterministically replaced dictionary terms`() = runBlocking {
        val asr = ScriptedAsrEngine(listOf("Running Sharapa Onks and go home"))
        val cleaner = RecordingCleanupEngine()
        val entries = listOf(
            DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("Sharapa Onks")),
            DictionaryEntry(correct = "Go"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 0 },
            dictionaryEntries = { entries },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = false)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        val finalText = pipeline.finish()

        assertEquals(0, cleaner.receivedUnits.size)
        assertEquals("Running Sharapa Onks and go home", pipeline.rawText)
        assertEquals("Running sherpa-onnx and go home.", finalText)
    }
}
