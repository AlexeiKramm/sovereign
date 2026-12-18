package io.github.alexeikramm.sovereign.cleanup

/**
 * One cleanup pass over one unit — the unit in, the cleaned text out, and the numbers that say what
 * it cost.
 *
 * `cleaned = false` is not an error path to be hidden: it means the pass failed and the **recogniser's
 * own text stands**, verbatim, with `note` saying why. Failing closed is the whole reason a failed
 * pass is representable at all (D-024's rule about parsers: fail closed, never apply part of a
 * generation), and a truncated or empty generation is exactly a failure rather than a short answer.
 */
data class CleanupPass(
    val unit: String,
    val text: String,
    val cleaned: Boolean,
    val note: String,
    val loadMs: Long = 0L,
    val ttftMs: Double = 0.0,
    val promptTimeMs: Double = 0.0,
    val decodeTimeMs: Double = 0.0,
    val promptTokens: Long = 0L,
    val generatedTokens: Long = 0L,
    val promptSent: String = "",
    val activeMs: Long = 0L,
) {
    companion object {
        /** The fail-closed pass: the unit is returned untouched, and the reason is always stated. */
        fun failed(unit: String, note: String, promptSent: String = "", activeMs: Long = 0L) =
            CleanupPass(unit = unit, text = unit, cleaned = false, note = note, promptSent = promptSent, activeMs = activeMs)
    }
}

/**
 * The cleanup stage behind an interface, because the runtime hosting it was chosen by measurement
 * (D-030) and the choice is deliberately reversible (D-029 item 2): GenieX is the implementation,
 * LiteRT-LM would be another, and the streaming pipeline (chunk 5c) must not care which one it has.
 */
interface CleanupEngine {

    /** True once the model is loaded and resident. Residency is sticky by design (D-010, D-028). */
    val isLoaded: Boolean

    /** Cold-load time of the current instance, 0 before the first successful load. */
    val lastLoadMs: Long

    /** Loads once and keeps it; safe to call before every pass. */
    suspend fun load(): Result<Unit>

    /**
     * Cleans one pause-delimited unit (D-032). Never throws: a pass that fails comes back with
     * `cleaned = false` and the unit untouched.
     */
    suspend fun clean(
        unit: String,
        rules: String,
    ): CleanupPass

    /**
     * Same as [clean], with an optional per-stream-chunk callback invoked as the model emits text:
     * the callbacks so far and a word-based token estimate ([TokenEstimate]). The two differ under
     * speculative decoding, where one callback carries several tokens.
     * Defaults to delegating to [clean] so test fakes and non-streaming engines compile unchanged.
     *
     * Delegating wrappers (e.g. `DictationSession.CurrentCleanupEngine`) MUST override and forward
     * this explicitly so live chunk progress is not silently dropped.
     */
    suspend fun clean(
        unit: String,
        rules: String,
        onChunk: (chunksEmitted: Int, estimatedTokens: Int) -> Unit,
    ): CleanupPass = clean(unit, rules)

    /** Releases the model. Called on teardown and by the settings screen's explicit release. */
    fun unload()

    /** True when this engine instance serves the model and backend requested in settings. */
    fun isServing(settings: io.github.alexeikramm.sovereign.data.AppSettings): Boolean = true

    /** Optional: opens a session for the current utterance to reuse KV cache across units. */
    fun startSession(rules: String) {}

    /** Optional: closes the session and releases conversation KV cache. */
    fun closeSession() {}

    /**
     * Tokens currently held in the session's KV cache. The pipeline uses it to rebuild the
     * conversation before it overflows. Engines with no cache model report 0 and are never rebuilt.
     *
     * **Abstract, deliberately: no interface default.** A default here is inherited by any wrapper
     * that forgets to forward it, and a production wrapper that silently returned 0 made the rebuild
     * trigger unreachable for months (the KV-overflow bug).
     * A compiler error beats a silent zero, so every implementation — including delegating ones — must
     * supply this explicitly.
     */
    val tokenCount: Int

    /**
     * The KV-cache size this engine loaded with, the denominator for the rebuild trigger. Abstract for
     * the same reason as [tokenCount]: a wrapper must not be able to inherit a silent 0.
     */
    val contextTokens: Int

    /**
     * Optional: the pipeline rebuilt the session because the cache neared full. The engine logs it
     * (it is the Android-aware layer); the token figures are the only ground truth for the effective
     * KV ceiling, which the SDK does not expose.
     */
    fun onConversationRebuilt(usedTokens: Int, capTokens: Int) {}
}
