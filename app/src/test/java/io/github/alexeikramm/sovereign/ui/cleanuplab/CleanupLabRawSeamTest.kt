package io.github.alexeikramm.sovereign.ui.cleanuplab

import io.github.alexeikramm.sovereign.cleanup.CleanupEngine
import io.github.alexeikramm.sovereign.cleanup.CleanupPass
import io.github.alexeikramm.sovereign.cleanup.CleanupPassTelemetry
import io.github.alexeikramm.sovereign.cleanup.CleanupPipeline
import io.github.alexeikramm.sovereign.cleanup.CleanupPrompt
import io.github.alexeikramm.sovereign.cleanup.FallbackReason
import io.github.alexeikramm.sovereign.cleanup.SeamSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanupLabRawSeamTest {

    private fun sampleConfig(rawSeam: Boolean = false) = LabConfig(
        fixtureId = "d09_long_dictation",
        fixtureName = "d09",
        asrModelId = "nemotron_320ms",
        pauseSeconds = 1.0f,
        llmModelId = "gemma4_e2b",
        llmLabel = "Gemma 4 E2B",
        maxTurns = 1,
        healingSentences = 3,
        profileId = "smart_clean",
        profileName = "Smart Clean",
        rules = "",
        rawSeam = rawSeam,
    )

    @Test
    fun `LabConfig defaults rawSeam to false and appends rawseam label suffix when true`() {
        val cleaned = sampleConfig(rawSeam = false)
        val raw = sampleConfig(rawSeam = true)
        assertFalse(cleaned.label.contains("rawseam"))
        assertTrue(raw.label.endsWith(" · rawseam"))

        val legacyJson = """{"fixtureId":"f","fixtureName":"f","asrModelId":"a","pauseSeconds":1.0,"llmModelId":"l","llmLabel":"L","maxTurns":1,"healingSentences":3,"profileId":"p","profileName":"P","rules":""}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<LabConfig>(legacyJson)
        assertFalse(decoded.rawSeam)
    }

    @Test
    fun `isOverlapRevised detects word changes and ignores case or punctuation differences`() {
        // Identical prefix -> false
        assertFalse(
            CleanupLabMetrics.isOverlapRevised(
                cleanedOverlap = "It is late",
                cleanedUnit = "It is late and we should stop.",
                cleanedOk = true,
            ),
        )
        // Case and punctuation-only differences -> false
        assertFalse(
            CleanupLabMetrics.isOverlapRevised(
                cleanedOverlap = "It is late",
                cleanedUnit = "it is, late! And we should stop.",
                cleanedOk = true,
            ),
        )
        // Changed first overlap sentence -> true
        assertTrue(
            CleanupLabMetrics.isOverlapRevised(
                cleanedOverlap = "It is late",
                cleanedUnit = "It was late and we should stop.",
                cleanedOk = true,
            ),
        )
        // Blank overlap or failed pass -> false
        assertFalse(CleanupLabMetrics.isOverlapRevised("", "Anything here.", cleanedOk = true))
        assertFalse(CleanupLabMetrics.isOverlapRevised("It is late", "Different text.", cleanedOk = false))
    }

    @Test
    fun `CSV round-trips new raw-seam columns and parses legacy CSVs without them`() {
        val cfg = sampleConfig(rawSeam = true)
        val unit1 = LabUnitResult(
            index = 1,
            rawUnit = "um hello there",
            modelInput = "um hello there",
            cleanedUnit = "Hello there.",
            cleanedOk = true,
            note = "ok",
            tokensBefore = 100,
            tokensAfter = 120,
            turnsInConversation = 0,
            rebuiltAfter = false,
            rebuildReason = null,
            audioStartSeconds = 0f,
            audioEndSeconds = 2f,
            activeMs = 200L,
            ttftMs = 50.0,
            decodeTimeMs = 150.0,
            promptTokens = 100L,
            generatedTokens = 10L,
            seamSource = SeamSource.NONE.name,
            seamFallbackReason = null,
            overlapRevised = false,
        )
        val unit2 = unit1.copy(
            index = 2,
            rawUnit = "uh how are you",
            modelInput = "um hello there uh how are you",
            cleanedUnit = "Hi there, how are you?",
            seamSource = SeamSource.RAW.name,
            seamFallbackReason = null,
            overlapRevised = true,
        )
        val unit3 = unit1.copy(
            index = 3,
            seamSource = SeamSource.CLEANED.name,
            seamFallbackReason = FallbackReason.LOW_CONFIDENCE.name,
            overlapRevised = false,
        )
        val run = LabRunResult(
            config = cfg,
            units = listOf(unit1, unit2, unit3),
            rawText = "um hello there uh how are you",
            cleanedText = "Hi there, how are you?",
            wallMs = 1000L,
            asrActiveMs = 0L,
            llmActiveMs = 600L,
            metrics = CleanupLabMetrics.compute("um hello there uh how are you", "Hi there, how are you?", listOf(unit1, unit2, unit3)),
            positions = emptyList(),
        )

        val runsCsv = "${CleanupLabCsv.RUN_HEADER}\n${CleanupLabCsv.encodeRun(run)}\n"
        val parsedRuns = CleanupLabCsv.parseRuns(runsCsv)
        assertEquals(1, parsedRuns.size)
        assertTrue(parsedRuns[0].rawSeam)
        assertEquals("d09_long_dictation", parsedRuns[0].fixtureId)

        val unitsCsv = buildString {
            appendLine(CleanupLabCsv.UNIT_HEADER)
            run.units.forEach { appendLine(CleanupLabCsv.encodeUnit(run, it)) }
        }
        val parsedUnits = CleanupLabCsv.parseUnits(unitsCsv)
        assertEquals(3, parsedUnits.size)
        assertTrue(parsedUnits[1].rawSeam)
        assertEquals("RAW", parsedUnits[1].seamSource)
        assertNull(parsedUnits[1].seamFallbackReason)
        assertTrue(parsedUnits[1].overlapRevised)
        assertEquals("CLEANED", parsedUnits[2].seamSource)
        assertEquals("LOW_CONFIDENCE", parsedUnits[2].seamFallbackReason)
        assertFalse(parsedUnits[2].overlapRevised)

        // Legacy runs & units CSVs without raw_seam / seam_source / seam_fallback_reason / overlap_revised
        val legacyRunsCsv = """
            timestamp,fixture_id,asr_model,pause_s,llm_model,max_turns,healing,profile,units,failed_units,raw_words,cleaned_words,removed,changed,added,raw_fillers,leftover_fillers,filler_removal,raw_stutters,leftover_stutters,content_removed,digits_cleaned,wall_ms,asr_active_ms,llm_active_ms,raw_text,cleaned_text
            2026-10-05T12:00:00,d09,nemotron,1.0000,gemma4_e2b,2,3,Smart Clean,1,0,3,2,1,0,0,1,0,1.0000,0,0,0,0,500,0,400,"um hello world","Hello world."
        """.trimIndent()
        val legacyRuns = CleanupLabCsv.parseRuns(legacyRunsCsv)
        assertEquals(1, legacyRuns.size)
        assertFalse(legacyRuns[0].rawSeam)
        assertEquals("d09", legacyRuns[0].fixtureId)

        val legacyUnitsCsv = """
            timestamp,fixture_id,asr_model,pause_s,llm_model,max_turns,healing,profile,unit_index,audio_start_s,audio_end_s,tokens_before,tokens_after,turns_in_context,rebuilt_after,rebuild_reason,cleaned_ok,note,active_ms,ttft_ms,decode_ms,prompt_tokens,generated_tokens,raw_unit,model_input,cleaned_unit
            2026-10-05T12:00:00,d09,nemotron,1.0000,gemma4_e2b,2,3,Smart Clean,1,0.0,2.0,100,120,0,false,,true,ok,200,50.0,150.0,100,10,"um hello","um hello","Hello."
        """.trimIndent()
        val legacyUnits = CleanupLabCsv.parseUnits(legacyUnitsCsv)
        assertEquals(1, legacyUnits.size)
        assertFalse(legacyUnits[0].rawSeam)
        assertEquals("NONE", legacyUnits[0].seamSource)
        assertNull(legacyUnits[0].seamFallbackReason)
        assertFalse(legacyUnits[0].overlapRevised)
    }

    @Test
    fun `rawSeam pipeline pass records raw overlap words and overlapRevised signal`() = runBlocking {
        val engine = object : CleanupEngine {
            override val isLoaded: Boolean = true
            override val lastLoadMs: Long = 0L
            override val contextTokens: Int = 4096
            override val tokenCount: Int = 100
            override suspend fun load(): Result<Unit> = Result.success(Unit)
            override suspend fun clean(unit: String, rules: String): CleanupPass =
                if (unit.startsWith("um I think")) {
                    CleanupPass(unit, "I think we should move the deadline. It is late.", true, "ok")
                } else {
                    // Model revises "It is late" -> "It is too late"
                    CleanupPass(unit, "It is too late and we need more time.", true, "ok")
                }
            override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass =
            CleanupPass.failed(messages.user, "unused")

        override fun unload() {}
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

        pipeline.begin()
        pipeline.submit("um I think we should move the deadline uh it is late")
        pipeline.submit("and we need more time")
        pipeline.drain()
        scope.cancel()

        assertEquals(2, telemetry.size)
        val pass2 = telemetry[1]
        assertEquals("uh it is late and we need more time", pass2.unit)
        assertEquals(SeamSource.RAW, pass2.seamSource)
        assertTrue(
            CleanupLabMetrics.isOverlapRevised(
                cleanedOverlap = pass2.cleanedOverlap,
                cleanedUnit = pass2.cleanedText,
                cleanedOk = pass2.cleaned,
            ),
        )
    }
}
