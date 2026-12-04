package io.github.alexeikramm.sovereign.cleanup

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.SamplerConfig
import io.github.alexeikramm.sovereign.data.DictionaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Google LiteRT-LM implementation of [CleanupEngine].
 *
 * Runs mobile-optimized `.litertlm` models (Gemma 4 E2B, E4B) via the Google AI Edge LiteRT runtime
 * using GPU acceleration (with CPU fallback).
 */
@OptIn(ExperimentalApi::class)
class LiteRtLmCleanupEngine(
    private val context: Context,
    val modelSpec: LiteRtLmModelSpec,
    val processor: io.github.alexeikramm.sovereign.data.LiteRtProcessor = io.github.alexeikramm.sovereign.data.LiteRtProcessor.GPU,
    val speculativeDecoding: Boolean = true,
    /**
     * Read every time a prompt is built — at session start, and on a standalone [clean] — never
     * captured into the instance. The engine is long-lived (residency is sticky), so a snapshot
     * here would silently pin the vocabulary until the next model reload. Mirrors
     * `CleanupPipeline`'s live `rules` lambda: a dependency that can change is a function.
     */
    private val vocabulary: () -> List<DictionaryEntry> = { emptyList() },
    /**
     * The KV-cache size requested from the runtime (`EngineConfig.maxNumTokens`). Captured at
     * construction because the value is only read by the native engine at `initialize()`, so a
     * change takes effect on the next model load — which is why `isServing` compares it and the
     * Settings control unloads the engine.
     */
    val contextWindowTokens: Int = CONTEXT_TOKENS,
) : CleanupEngine {

    private val lock = Mutex()

    /**
     * KV-cache size requested from the runtime. The rebuild trigger uses this as its denominator.
     *
     * **4096 is device-verified** (test device, 2026-10-03): the cache held up to 3380 tokens with
     * no `FAILED_PRECONDITION`, and the 80% rebuild fired three times at ~3276 with a ~270 ms preface
     * re-prefill each time. This overturns D-086's "hard 2048 ceiling" reading — that crash happened
     * while the rebuild was silently disabled (the `CurrentCleanupEngine` wrapper bug), so 4096 was
     * never actually exercised. Kept at the bundle's nominal 4096 with the 80% trigger.
     */
    companion object {
        /**
         * The default KV-cache size — [LiteRtContextWindow.DEFAULT] as a compile-time constant (the
         * enum's value cannot be used directly here). Kept in sync by a unit test. The user-facing
         * choice lives in [LiteRtContextWindow]; this is only the fallback for callers that do not
         * pass one (the benchmark harnesses).
         */
        const val CONTEXT_TOKENS = 4096
        private const val TAG = "LiteRtLmCleanup"

        /**
         * Pure backend selection rule shared by engine load, [isServing], and unit tests:
         * NPU-only models always run on [EffectiveBackend.NPU] regardless of Settings; regular
         * models follow the Settings GPU/CPU preference (falling back to CPU when unsupported).
         */
        fun resolveBackend(
            modelSpec: LiteRtLmModelSpec,
            processor: io.github.alexeikramm.sovereign.data.LiteRtProcessor,
        ): EffectiveBackend = when {
            modelSpec.npuOnly -> EffectiveBackend.NPU
            !modelSpec.supportsGpu -> EffectiveBackend.CPU
            processor == io.github.alexeikramm.sovereign.data.LiteRtProcessor.CPU -> EffectiveBackend.CPU
            else -> EffectiveBackend.GPU
        }
    }

    enum class EffectiveBackend { NPU, GPU, CPU }

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var sessionConversation: Conversation? = null

    @Volatile
    private var sessionTurns: Int = 0

    @Volatile
    override var lastLoadMs: Long = 0L
        private set

    override val isLoaded: Boolean get() = engine != null

    fun uses(other: LiteRtLmModelSpec): Boolean = other.id == modelSpec.id

    val effectiveBackend: EffectiveBackend = resolveBackend(modelSpec, processor)

    val effectiveProcessor: io.github.alexeikramm.sovereign.data.LiteRtProcessor =
        if (!modelSpec.supportsGpu) io.github.alexeikramm.sovereign.data.LiteRtProcessor.CPU else processor

    private val effectiveSpeculative: Boolean =
        speculativeDecoding && modelSpec.supportsSpeculativeDecoding

    /** NPU AOT-compiled models have a fixed baked 4K KV-cache that cannot be enlarged at runtime. */
    private val effectiveContextTokens: Int =
        if (modelSpec.npuOnly) CONTEXT_TOKENS else contextWindowTokens

    override fun isServing(settings: io.github.alexeikramm.sovereign.data.AppSettings): Boolean {
        val expectedBackend = resolveBackend(settings.litertModel, settings.litertProcessor)
        val expectedSpeculative =
            settings.litertSpeculativeDecoding && settings.litertModel.supportsSpeculativeDecoding
        val expectedContext =
            if (settings.litertModel.npuOnly) CONTEXT_TOKENS else settings.litertContextTokens
        return uses(settings.litertModel) &&
            effectiveBackend == expectedBackend &&
            effectiveSpeculative == expectedSpeculative &&
            effectiveContextTokens == expectedContext
    }

    private suspend fun ensureLoaded(): Result<Engine> = withContext(Dispatchers.IO) {
        runCatching {
            val current = engine
            if (current != null) return@runCatching current

            val modelFile = LiteRtLmModelStore.getModelFile(context, modelSpec)
            if (!modelFile.exists()) {
                val hint = if (modelSpec.sideloadOnly) {
                    "push ${modelSpec.fileName} via ADB to ${modelFile.parent}"
                } else {
                    "download it in Models"
                }
                throw IllegalStateException("${modelSpec.label} is not on the device — $hint")
            }

            val started = SystemClock.elapsedRealtime()
            val (backend, activeBackendLabel) = when (effectiveBackend) {
                EffectiveBackend.NPU -> {
                    val nativeLibDir = context.applicationInfo.nativeLibraryDir
                    Log.i(TAG, "Initializing Qualcomm NPU backend: model=${modelSpec.fileName} nativeLibDir=$nativeLibDir")
                    Backend.NPU(nativeLibraryDir = nativeLibDir) to "NPU"
                }
                EffectiveBackend.GPU -> {
                    try {
                        Backend.GPU() to "GPU"
                    } catch (e: Throwable) {
                        Log.w(TAG, "GPU backend init failed (${e.message}), falling back to CPU")
                        Backend.CPU() to "CPU(fallback)"
                    }
                }
                EffectiveBackend.CPU -> Backend.CPU() to "CPU"
            }

            @Suppress("DEPRECATION")
            ExperimentalFlags.enableSpeculativeDecoding = effectiveSpeculative
            ExperimentalFlags.enableBenchmark = true

            val config = EngineConfig(
                modelPath = modelFile.absolutePath,
                backend = backend,
                cacheDir = context.cacheDir.path,
                // Pin the KV-cache size rather than accepting the runtime's prompt-derived default,
                // so the rebuild trigger has a known denominator. Logged below once the
                // engine is up, because the *effective* ceiling is not queryable and the shipped
                // Gemma 4 E2B bundle has been reported to ignore this and hold only ~2048
                // (LiteRT-LM issue #3444). The log tells us what this device/bundle really serves.
                maxNumTokens = effectiveContextTokens,
            )
            val created = Engine(config)
            try {
                created.initialize()
            } catch (t: Throwable) {
                // A failed init can still hold native resources; release them before rethrowing so a
                // failed load does not pin the model in RAM.
                runCatching { created.close() }
                    .onFailure { Log.w(TAG, "close() after failed initialize() failed: ${it.message}") }
                throw t
            }
            engine = created
            lastLoadMs = SystemClock.elapsedRealtime() - started
            Log.i(
                TAG,
                "Cleanup engine ready: ${modelSpec.label} · backend=$activeBackendLabel · " +
                    "maxNumTokens=$effectiveContextTokens · load=${lastLoadMs}ms",
            )
            created
        }
    }

    override suspend fun load(): Result<Unit> = lock.withLock {
        ensureLoaded().map { }
    }

    override fun startSession(rules: String) {
        closeSession()
        sessionTurns = 0
        val eng = engine ?: run {
            Log.i(TAG, "session start skipped: engine not loaded yet")
            return
        }
        try {
            val promptData = CleanupPrompt.build(
                unit = "",
                dictionaryEntries = vocabulary(),
                rules = rules,
                modelId = modelSpec.id,
            )
            sessionConversation = eng.createConversation(conversationConfig(promptData.system))
            Log.i(TAG, "session start: model=${modelSpec.id} preface=${promptData.system.length}ch rules=${rules.length}ch")
        } catch (e: Throwable) {
            sessionConversation = null
            Log.w(TAG, "session start failed: ${e.message}")
        }
    }

    override fun closeSession() {
        val conv = sessionConversation
        sessionConversation = null
        sessionTurns = 0
        conv?.let { runCatching { it.close() } }
    }

    /**
     * One definition of the conversation's sampler and token budget, so an in-session conversation
     * and a standalone one cannot drift apart. The sampler numbers come from the model spec — the
     * engine holds none of its own, so each model is tuned in exactly one place.
     *
     * `prefillPrefaceOnInit` computes the system preface into the KV cache at creation instead of on
     * the first message, so a segment arriving later pays only for its own tokens — and a rebuild
     * issued while the ASR is still talking warms the new conversation off the critical path.
     */
    private fun conversationConfig(system: String) = ConversationConfig(
        systemInstruction = Contents.Companion.of(system),
        samplerConfig = SamplerConfig(
            topK = modelSpec.sampling.topK,
            topP = modelSpec.sampling.topP,
            temperature = modelSpec.sampling.temperature,
            seed = modelSpec.sampling.seed,
        ),
        maxOutputToken = CleanupPrompt.MAX_TOKENS,
        prefillPrefaceOnInit = true,
    )

    /** Tokens currently held in the conversation's KV cache (prefill + decode); 0 when none. */
    override val tokenCount: Int
        get() = sessionConversation?.getTokenCount() ?: 0

    /** The KV-cache size this engine loaded with — the rebuild trigger's denominator. */
    override val contextTokens: Int get() = effectiveContextTokens

    /** Reports and logs a rebuild: the figures are the only ground truth for the effective ceiling. */
    override fun onConversationRebuilt(usedTokens: Int, capTokens: Int) {
        Log.i(
            TAG,
            "Rebuilding cleanup conversation: $usedTokens/$capTokens tokens " +
                "(${ConversationRebuildPolicy.REBUILD_AT * 100}% threshold)",
        )
    }

    override suspend fun clean(
        unit: String,
        rules: String,
    ): CleanupPass = lock.withLock {
        val eng = ensureLoaded().getOrElse { error ->
            return@withLock CleanupPass.failed(
                unit,
                "LiteRT-LM load failed: ${error.message}"
            )
        }

        val loadMs = lastLoadMs

        // The session is normally opened by startSession at the start of the utterance. On a cold
        // start the engine was not loaded then, so startSession no-op'd; now that ensureLoaded has it,
        // open the session so the rest of the utterance reuses the KV cache instead of rebuilding the
        // prompt (system + growing context) for every chunk.
        if (sessionConversation == null) {
            startSession(rules)
        }

        withContext(Dispatchers.IO) {
            val activeConv = sessionConversation
            val isSession = activeConv != null
            // One prompt builder for every path. The wording is identical for every segment; only
            // the unit differs (a continuation's first unit already carries its seam overlap).
            val promptData = CleanupPrompt.build(
                unit = unit,
                dictionaryEntries = vocabulary(),
                rules = rules,
                modelId = modelSpec.id,
            )
            // A size-only diagnostic. The transcript itself is deliberately not logged: it is user
            // content, and it is already available in the history store for tuning.
            Log.i(
                TAG,
                "pass: session=$isSession turn=$sessionTurns " +
                    "unit=${unit.length}ch user=${promptData.user.length}ch rules=${rules.length}ch",
            )
            // An active session already holds the system instruction — safety core, vocabulary and
            // rules — in its KV cache, so only the new segment's user message is sent. Without one,
            // build a fresh conversation (reading the dictionary as it is at this moment).
            val conversation: Conversation =
                if (activeConv != null) activeConv
                else eng.createConversation(conversationConfig(promptData.system))
            val messageToSend = promptData.user

            val started = SystemClock.elapsedRealtime()
            try {
                val reply = collectReply(conversation, messageToSend, started)
                val ttftMs = reply.ttftMs
                val generatedTokens = reply.generatedTokens
                var totalDecodeTimeMs = (SystemClock.elapsedRealtime() - started).toDouble()
                val rawText = reply.text
                val cleaned = CleanupPrompt.parse(rawText)

                val totalActiveMs = SystemClock.elapsedRealtime() - started
                if (cleaned.isBlank()) {
                    return@withContext CleanupPass.failed(unit, "LiteRT-LM returned empty response", messageToSend, activeMs = totalActiveMs)
                }

                if (isSession) {
                    sessionTurns++
                }

                var actualTokens = generatedTokens
                var actualTtftMs = ttftMs

                // Query native benchmark info from LiteRT-LM to get exact token counts and throughput,
                // which is critical during speculative decoding where multiple tokens are emitted per callback chunk.
                val benchInfo = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
                if (benchInfo != null && benchInfo.lastDecodeTokenCount > 0) {
                    actualTokens = benchInfo.lastDecodeTokenCount.toLong()
                    if (benchInfo.timeToFirstTokenInSecond > 0.0) {
                        actualTtftMs = benchInfo.timeToFirstTokenInSecond * 1000.0
                    }
                    if (benchInfo.lastDecodeTokensPerSecond > 0.0 && actualTokens > 0) {
                        // Calculate decode duration from native token generation speed
                        totalDecodeTimeMs = (actualTokens * 1000.0) / benchInfo.lastDecodeTokensPerSecond
                    }
                } else {
                    // Fallback token estimation when native counter is inactive or 0:
                    // In Gemma vocab, cleaned English text averages ~1.3 tokens per word.
                    val words = cleaned.trim().split(Regex("\\s+")).count { it.isNotBlank() }
                    val estimatedTokens = (words * 1.32).toLong().coerceAtLeast(1L)
                    actualTokens = maxOf(generatedTokens, estimatedTokens)
                }

                var promptTokens = 0L
                var promptDurationMs = actualTtftMs
                if (benchInfo != null && benchInfo.lastPrefillTokenCount > 0) {
                    promptTokens = benchInfo.lastPrefillTokenCount.toLong()
                    if (benchInfo.lastPrefillTokensPerSecond > 0.0 && promptTokens > 0) {
                        promptDurationMs = (promptTokens * 1000.0) / benchInfo.lastPrefillTokensPerSecond
                    }
                }

                val backendLabel = effectiveBackend.name
                val specTag = if (speculativeDecoding && modelSpec.supportsSpeculativeDecoding) ", spec: on" else ""
                val cacheTag = if (isSession) " [cached]" else ""
                CleanupPass(
                    unit = unit,
                    text = cleaned,
                    cleaned = true,
                    note = "cleaned on LiteRT-LM ($backendLabel$specTag)$cacheTag",
                    loadMs = loadMs,
                    ttftMs = actualTtftMs,
                    promptTimeMs = promptDurationMs,
                    decodeTimeMs = totalDecodeTimeMs,
                    promptTokens = promptTokens,
                    generatedTokens = actualTokens,
                    promptSent = messageToSend,
                    activeMs = totalActiveMs,
                )
            } catch (e: Exception) {
                if (isSession) {
                    closeSession()
                }
                CleanupPass.failed(unit, "LiteRT-LM error: ${e.message}", messageToSend, activeMs = SystemClock.elapsedRealtime() - started)
            } finally {
                if (!isSession) {
                    runCatching { conversation.close() }
                }
            }
        }
    }

    override suspend fun runStandalone(messages: CleanupPrompt.Messages): CleanupPass = lock.withLock {
        val eng = ensureLoaded().getOrElse { error ->
            Log.w(TAG, "edit pass aborted: engine load failed: ${error.message}")
            return@withLock CleanupPass.failed(
                messages.user,
                "LiteRT-LM load failed: ${error.message}",
            )
        }
        Log.i(TAG, "edit pass start: system=${messages.system.length}ch user=${messages.user.length}ch")
        withContext(Dispatchers.IO) {
            val conversation = eng.createConversation(conversationConfig(messages.system))
            val started = SystemClock.elapsedRealtime()
            try {
                val reply = collectReply(conversation, messages.user, started)
                val totalActiveMs = SystemClock.elapsedRealtime() - started
                val rawText = reply.text.trim()
                Log.i(
                    TAG,
                    "edit pass done: user=${messages.user.length}ch reply=${rawText.length}ch activeMs=${totalActiveMs}",
                )
                if (rawText.isEmpty()) {
                    Log.w(TAG, "edit pass failed: empty response")
                    CleanupPass.failed(messages.user, "LiteRT-LM returned empty edit response", messages.user, activeMs = totalActiveMs)
                } else {
                    CleanupPass(
                        unit = messages.user,
                        text = rawText,
                        cleaned = true,
                        note = "standalone edit on LiteRT-LM",
                        promptSent = messages.user,
                        activeMs = totalActiveMs,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "edit pass exception: ${e::class.java.simpleName}: ${e.message}")
                CleanupPass.failed(
                    messages.user,
                    "LiteRT-LM edit error: ${e.message}",
                    messages.user,
                    activeMs = SystemClock.elapsedRealtime() - started,
                )
            } finally {
                runCatching { conversation.close() }
            }
        }
    }

    private data class CollectedReply(
        val text: String,
        val ttftMs: Double,
        val generatedTokens: Long,
    )

    private suspend fun collectReply(
        conversation: Conversation,
        userMessage: String,
        startedAtMs: Long,
    ): CollectedReply {
        var ttftMs = 0.0
        var firstToken = true
        val textBuilder = StringBuilder()
        var generatedTokens = 0L

        conversation.sendMessageAsync(userMessage).collect { msg ->
            val textContent = msg.contents.contents
                .filterIsInstance<Content.Text>()
                .joinToString("") { it.text }
            if (textContent.isNotEmpty()) {
                if (firstToken) {
                    ttftMs = (SystemClock.elapsedRealtime() - startedAtMs).toDouble()
                    firstToken = false
                }
                textBuilder.append(textContent)
                generatedTokens++
            }
        }
        return CollectedReply(
            text = textBuilder.toString(),
            ttftMs = ttftMs,
            generatedTokens = generatedTokens,
        )
    }

    override fun unload() {
        closeSession()
        val current = engine
        engine = null
        if (current != null) {
            runCatching { current.close() }.onFailure {
                // Not silent: a thrown close is exactly how a native engine leaks past this call.
                Log.w(TAG, "engine.close() failed: ${it.message}")
            }
        }
        System.gc()
    }
}
