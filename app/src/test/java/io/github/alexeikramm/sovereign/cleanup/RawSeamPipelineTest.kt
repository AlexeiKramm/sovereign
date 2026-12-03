package io.github.alexeikramm.sovereign.cleanup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RawSeamPipelineTest {

    private class ScriptedEngine(
        private val responder: (input: String) -> CleanupPass,
    ) : CleanupEngine {
        override val isLoaded: Boolean = true
        override val lastLoadMs: Long = 0L
        override val contextTokens: Int = 4096
        override val tokenCount: Int = 100
        val receivedInputs = mutableListOf<String>()

        override suspend fun load(): Result<Unit> = Result.success(Unit)
        override suspend fun clean(unit: String, rules: String): CleanupPass {
            receivedInputs.add(unit)
            return responder(unit)
        }
        override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass =
            CleanupPass.failed(messages.user, "unused")

        override fun unload() {}
    }

    @Test
    fun `state tracks rawTail across success and failure and clears on reset`() {
        val state = UtteranceCleanupState()
        state.seed("Seeded intro.")
        assertEquals("Seeded intro.".length, state.seedLength)
        assertEquals("", state.rawTail)

        // Successful healed pass: pass.unit carries textToClean (overlap + new unit), rawUnit is new unit only.
        val pass1 = CleanupPass(
            unit = "Seeded intro um first unit",
            text = "Seeded intro. First unit.",
            cleaned = true,
            note = "ok",
        )
        state.onPass(pass1, SeamHealer.split(state.carriedTail, 1), rawUnit = "um first unit")
        assertEquals("um first unit", state.rawTail)

        // Failed pass: rawTail still gains the new unit once.
        val pass2 = CleanupPass.failed("uh second unit", "timeout")
        state.onPass(pass2, seam = null, rawUnit = "uh second unit")
        assertEquals("um first unit uh second unit", state.rawTail)

        state.reset()
        assertEquals("", state.rawTail)
        assertEquals(0, state.seedLength)
    }

    @Test
    fun `option off sends cleaned overlap and reports CLEANED source`() = runBlocking {
        val engine = ScriptedEngine { input ->
            when {
                input.startsWith("um I think") -> CleanupPass(
                    unit = input,
                    text = "I think we should move the deadline. It is late.",
                    cleaned = true,
                    note = "ok",
                )
                else -> CleanupPass(
                    unit = input,
                    text = "It is late and we need more time.",
                    cleaned = true,
                    note = "ok",
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commits = mutableListOf<CleanupCommit>()
        val telemetry = mutableListOf<CleanupPassTelemetry>()

        val pipeline = CleanupPipeline(
            engine = engine,
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            rules = { "" },
            healingSentencesCount = { 1 },
            rawSeamContext = { false },
            onCommitted = { commits.add(it) },
            onPass = { telemetry.add(it) },
        )

        pipeline.begin()
        pipeline.submit("um I think we should move the deadline uh it is late")
        pipeline.submit("and we need more time")
        pipeline.drain()
        scope.cancel()

        assertEquals(2, engine.receivedInputs.size)
        assertEquals("It is late and we need more time", engine.receivedInputs[1])
        assertEquals(SeamSource.NONE, telemetry[0].seamSource)
        assertEquals(SeamSource.CLEANED, telemetry[1].seamSource)
        assertNull(telemetry[1].seamFallbackReason)
        assertEquals("It is late.", commits[1].overlapToDelete)
    }

    @Test
    fun `option on maps raw overlap while keeping screen overlapToDelete identical`() = runBlocking {
        val engine = ScriptedEngine { input ->
            when {
                input.startsWith("um I think") -> CleanupPass(
                    unit = input,
                    text = "I think we should move the deadline. It is late.",
                    cleaned = true,
                    note = "ok",
                )
                else -> CleanupPass(
                    unit = input,
                    text = "It is late and we need more time.",
                    cleaned = true,
                    note = "ok",
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commits = mutableListOf<CleanupCommit>()
        val telemetry = mutableListOf<CleanupPassTelemetry>()

        val pipeline = CleanupPipeline(
            engine = engine,
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            rules = { "" },
            healingSentencesCount = { 1 },
            rawSeamContext = { true },
            onCommitted = { commits.add(it) },
            onPass = { telemetry.add(it) },
        )

        pipeline.begin()
        pipeline.submit("um I think we should move the deadline uh it is late")
        pipeline.submit("and we need more time")
        pipeline.drain()
        scope.cancel()

        assertEquals(2, engine.receivedInputs.size)
        assertEquals("uh it is late and we need more time", engine.receivedInputs[1])
        assertEquals(SeamSource.NONE, telemetry[0].seamSource)
        assertEquals(SeamSource.RAW, telemetry[1].seamSource)
        assertNull(telemetry[1].seamFallbackReason)
        assertEquals("It is late", telemetry[1].cleanedOverlap)
        // Screen invariance: deletion is still the cleaned overlap from SeamHealer.
        assertEquals("It is late.", commits[1].overlapToDelete)
    }

    @Test
    fun `per-pass fallback on seeded prefix followed by mapped pass once past seed`() = runBlocking {
        var call = 0
        val engine = ScriptedEngine { input ->
            call++
            when (call) {
                1 -> CleanupPass(
                    unit = input,
                    text = "Seeded intro. We should move the deadline. It is late.",
                    cleaned = true,
                    note = "ok",
                )
                else -> CleanupPass(
                    unit = input,
                    text = "It is late and we should reschedule.",
                    cleaned = true,
                    note = "ok",
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val telemetry = mutableListOf<CleanupPassTelemetry>()

        val pipeline = CleanupPipeline(
            engine = engine,
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            rules = { "" },
            healingSentencesCount = { 1 },
            rawSeamContext = { true },
            onCommitted = {},
            onPass = { telemetry.add(it) },
        )

        // Seeded with no raw text yet -> pass 1 falls back with NO_RAW.
        pipeline.begin(initialTail = "Seeded intro.")
        pipeline.submit("um we should move the deadline uh it is late")
        pipeline.submit("and we should reschedule")
        pipeline.drain()
        scope.cancel()

        assertEquals(2, telemetry.size)
        // Pass 1: rawTail is empty -> NO_RAW fallback, cleaned overlap sent.
        assertEquals(SeamSource.CLEANED, telemetry[0].seamSource)
        assertEquals(FallbackReason.NO_RAW, telemetry[0].seamFallbackReason)
        assertEquals("Seeded intro um we should move the deadline uh it is late", engine.receivedInputs[0])

        // Pass 2: boundary is at "It is late.", well past seedLength -> maps to raw.
        assertEquals(SeamSource.RAW, telemetry[1].seamSource)
        assertNull(telemetry[1].seamFallbackReason)
        assertEquals("uh it is late and we should reschedule", engine.receivedInputs[1])
    }

    @Test
    fun `failed pass still appends new unit once to rawTail without overlap`() = runBlocking {
        var call = 0
        val engine = ScriptedEngine { input ->
            call++
            when (call) {
                1 -> CleanupPass(unit = input, text = "First sentence here.", cleaned = true, note = "ok")
                else -> CleanupPass.failed(input, "simulated failure")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pipeline = CleanupPipeline(
            engine = engine,
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            rules = { "" },
            healingSentencesCount = { 1 },
            rawSeamContext = { true },
            onCommitted = {},
        )

        pipeline.begin()
        pipeline.submit("um first sentence here")
        pipeline.submit("uh second sentence")
        pipeline.drain()
        scope.cancel()

        assertEquals("um first sentence here uh second sentence", pipeline.state.rawTail)
    }
}
