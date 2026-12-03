package io.github.alexeikramm.sovereign.dictation

import io.github.alexeikramm.sovereign.asr.AsrEngine
import io.github.alexeikramm.sovereign.asr.ListenerTimings
import io.github.alexeikramm.sovereign.asr.LocalAsrEngine
import io.github.alexeikramm.sovereign.cleanup.CleanupEngine
import io.github.alexeikramm.sovereign.cleanup.CleanupPass
import io.github.alexeikramm.sovereign.cleanup.CleanupPrompt
import io.github.alexeikramm.sovereign.cleanup.EditModeState
import io.github.alexeikramm.sovereign.cleanup.EditPrompt
import io.github.alexeikramm.sovereign.data.CleanupMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end host tests for Voice Edit Mode (Plan B) across [DictationPipeline] + `CleanupPipeline`:
 * - One-shot and sticky edit flows, deterministic undo, and exit;
 * - Session close -> standalone edit -> session restart lifecycle (never two KV caches);
 * - Scope respects explicit `healingSentencesCount` (1 or 2) and falls back to 3 only when 0;
 * - Full deletion (`<EMPTY>`) sets `hasAppliedEdit` and never falls back to `raw`;
 * - Command words never enter `rawText`;
 * - Inactive in `PER_UTTERANCE` mode; cleanup-OFF edit fails visibly without appending commands.
 */
class VoiceEditModePipelineTest {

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

    private class RecordingEditCleanupEngine(
        private val cleanFn: (String) -> String = { it.trim() },
        private val editFn: (CleanupPrompt.Messages) -> String = { EditPrompt.EMPTY_SENTINEL },
    ) : CleanupEngine {
        override val isLoaded: Boolean = true
        override val lastLoadMs: Long = 0L
        override val tokenCount: Int get() = 0
        override val contextTokens: Int get() = 0

        val events = mutableListOf<String>()
        val editMessages = mutableListOf<CleanupPrompt.Messages>()
        var sessionOpen = false
        var concurrentCacheViolation = false

        override suspend fun load(): Result<Unit> = Result.success(Unit)
        override fun startSession(rules: String) {
            sessionOpen = true
            events.add("startSession")
        }
        override fun closeSession() {
            sessionOpen = false
            events.add("closeSession")
        }
        override suspend fun clean(unit: String, rules: String): CleanupPass {
            events.add("clean")
            return CleanupPass(unit = unit, text = cleanFn(unit), cleaned = true, note = "fake")
        }
        override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass {
            if (sessionOpen) concurrentCacheViolation = true
            events.add("runStandalone")
            editMessages.add(messages)
            val reply = editFn(messages)
            return CleanupPass(unit = messages.user, text = reply, cleaned = true, note = "fake-edit")
        }
        override fun unload() {}
    }

    private val frameBytes = ByteArray(320)

    @Test
    fun `one-shot edit scopes to healingSentencesCount, closes and restarts session, and never pollutes rawText`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "First sentence. Second sentence. Third bad sentence.",
                "Edit mode, replace bad with VAD",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(
            editFn = { "Third VAD sentence." },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val states = mutableListOf<EditModeState>()

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 1 }, // explicit 1 must be respected, not coerced to 3
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
            onEditModeChanged = { states.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertFalse("Session must be closed before runStandalone (never two KV caches)", cleaner.concurrentCacheViolation)
        assertEquals(1, cleaner.editMessages.size)
        assertTrue(
            "Scope must be 1 sentence only: ${cleaner.editMessages[0].user}",
            cleaner.editMessages[0].user.contains("<text>\nThird bad sentence.\n</text>"),
        )
        assertEquals("First sentence. Second sentence. Third VAD sentence.", result)
        assertEquals("First sentence. Second sentence. Third bad sentence.", pipeline.rawText)
        assertTrue(pipeline.hasAppliedEdit)
        assertTrue(states.any { it.canUndo })
    }

    @Test
    fun `sticky mode handles edit, deterministic undo, and exit without appending commands`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Hello world. Bad sentence.",
                "Edit mode.",
                "Delete the last sentence.",
                "Undo.",
                "Exit edit mode.",
                "More text.",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(
            editFn = { "Hello world." },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val states = mutableListOf<EditModeState>()

        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Unconfined,
            cleanupEngine = cleaner,
            cleanupDispatcher = Dispatchers.Unconfined,
            scope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 0 }, // falls back to 3 only when 0
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
            onEditModeChanged = { states.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        repeat(6) { pipeline.onFrames(frameBytes, frameBytes.size) }
        val result = pipeline.finish()

        assertTrue(states.any { it.sticky && it.active })
        assertFalse(pipeline.editModeState.sticky)
        assertEquals("Hello world. Bad sentence. More text.", result)
        assertEquals("Hello world. Bad sentence. More text.", pipeline.rawText)
    }

    @Test
    fun `full deletion with EMPTY sentinel delivers empty string and never falls back to raw`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Delete me please.",
                "Edit mode, delete everything",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(
            editFn = { EditPrompt.EMPTY_SENTINEL },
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
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertEquals("", result)
        assertEquals("", pipeline.deliveryText)
        assertTrue(pipeline.hasAppliedEdit)
    }

    @Test
    fun `cleanup off edit fails visibly via onEditStatus and does not append command text`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Keep this sentence.",
                "Edit mode, delete the last sentence",
            ),
        )
        val cleaner = RecordingEditCleanupEngine()
        val editStatuses = mutableListOf<String>()
        var unavailableCount = 0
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
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
            onCleanupUnavailable = { unavailableCount++ },
            onEditStatus = { editStatuses.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = false)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertEquals("Keep this sentence.", result)
        assertEquals("Keep this sentence.", pipeline.rawText)
        assertEquals(0, unavailableCount)
        assertEquals(listOf("Edit requires LLM cleanup"), editStatuses)
    }

    @Test
    fun `edit queued behind an in-flight text unit runs strictly in FIFO order without duplication`() = runBlocking {
        val firstCleanStarted = CompletableDeferred<Unit>()
        val releaseFirstClean = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val gatedCleaner = object : CleanupEngine {
            override val isLoaded: Boolean = true
            override val lastLoadMs: Long = 0L
            override val tokenCount: Int get() = 0
            override val contextTokens: Int get() = 0

            override suspend fun load(): Result<Unit> = Result.success(Unit)
            override suspend fun clean(unit: String, rules: String): CleanupPass {
                order.add("clean:$unit")
                firstCleanStarted.complete(Unit)
                releaseFirstClean.await()
                return CleanupPass(unit = unit, text = "First bad sentence.", cleaned = true, note = "fake")
            }
            override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass {
                order.add("edit:${messages.user}")
                return CleanupPass(unit = messages.user, text = "First good sentence.", cleaned = true, note = "fake-edit")
            }
            override fun unload() {}
        }

        val asr = ScriptedAsrEngine(
            listOf(
                "first bad sentence",
                "Edit mode, change bad to good",
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pipeline = DictationPipeline(
            asrEngine = asr,
            asrDispatcher = Dispatchers.Default,
            cleanupEngine = gatedCleaner,
            cleanupDispatcher = Dispatchers.Default,
            scope = scope,
            mainDispatcher = Dispatchers.Default,
            timings = { ListenerTimings() },
            cleanupRules = { CleanupPrompt.DEFAULT_RULES },
            healingSentencesCount = { 3 },
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        firstCleanStarted.await()
        // Enqueue edit while the first text unit is still suspended inside clean().
        pipeline.onFrames(frameBytes, frameBytes.size)
        val finishDeferred = async { pipeline.finish() }
        releaseFirstClean.complete(Unit)
        val result = finishDeferred.await()

        assertEquals(2, order.size)
        assertTrue(order[0].startsWith("clean:"))
        assertTrue(order[1].startsWith("edit:"))
        assertTrue("Edit must see the settled first unit: ${order[1]}", order[1].contains("First bad sentence."))
        assertEquals("First good sentence.", result)
    }

    @Test
    fun `failed edit leaves text untouched, does not trigger cleanupUnavailable, and keeps hasAppliedEdit false`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Keep this intact.",
                "Edit mode, change something",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(editFn = { "" })
        val editStatuses = mutableListOf<String>()
        var unavailableCount = 0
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
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
            onCleanupUnavailable = { unavailableCount++ },
            onEditStatus = { editStatuses.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertEquals("Keep this intact.", result)
        assertFalse(pipeline.hasAppliedEdit)
        assertEquals(0, unavailableCount)
        assertEquals(listOf("Edit couldn't be applied"), editStatuses)
    }

    @Test
    fun `no-change edit does not push undo snapshot or flip hasAppliedEdit`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Unchanged sentence.",
                "Edit mode, change Tuesday to Thursday",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(editFn = { "Unchanged sentence." })
        val editStatuses = mutableListOf<String>()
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
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
            onEditStatus = { editStatuses.add(it) },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertEquals("Unchanged sentence.", result)
        assertFalse(pipeline.hasAppliedEdit)
        assertFalse(pipeline.editModeState.canUndo)
        assertEquals(listOf("No change"), editStatuses)
    }

    @Test
    fun `undo button still restores pre-edit text after finish drains the queue`() = runBlocking {
        val asr = ScriptedAsrEngine(
            listOf(
                "Original sentence.",
                "Edit mode, rewrite it",
            ),
        )
        val cleaner = RecordingEditCleanupEngine(editFn = { "Edited sentence." })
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
            cleanupMode = { CleanupMode.PER_SEGMENT },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        pipeline.onFrames(frameBytes, frameBytes.size)
        assertEquals("Edited sentence.", pipeline.finish())
        assertTrue(pipeline.editModeState.canUndo)

        // Tap Undo in Review mode after finish() has closed the cleanup queue.
        pipeline.undoLastEdit()
        assertEquals("Original sentence.", pipeline.committedText)
        assertFalse(pipeline.editModeState.canUndo)
    }

    @Test
    fun `per-utterance mode ignores edit mode triggers and treats them as prose`() = runBlocking {
        val asr = ScriptedAsrEngine(listOf("Edit mode, delete this."))
        val cleaner = RecordingEditCleanupEngine()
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
            cleanupMode = { CleanupMode.PER_UTTERANCE },
            onText = { _, _, _ -> },
        )

        pipeline.begin(fresh = true, cleanupEnabled = true)
        pipeline.beginSession()
        pipeline.open("en")
        pipeline.onFrames(frameBytes, frameBytes.size)
        val result = pipeline.finish()

        assertEquals(0, cleaner.editMessages.size)
        assertEquals("Edit mode, delete this.", result)
    }
}
