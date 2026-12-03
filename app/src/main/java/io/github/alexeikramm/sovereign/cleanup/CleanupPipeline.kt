package io.github.alexeikramm.sovereign.cleanup

import io.github.alexeikramm.sovereign.engine.MonotonicClock
import io.github.alexeikramm.sovereign.text.PanelText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The queue between the recogniser and the cursor: D-021's design, made real — cleanup runs per unit,
 * **concurrent with the ASR**, and a unit's text reaches the cursor only after its cleanup pass.
 *
 * Shape and why:
 * - **One worker**, so passes are serial: the runtime has one model handle and D-010 rule 3 allows one
 *   decode at a time. Concurrency here is between the *stages* (ASR on the CPU, cleanup on the NPU),
 *   not within a stage — which is what D-017 named as the case where overlap actually pays.
 * - **Submitting never blocks.** The ASR worker calls [submit] between frames, so it must not wait for
 *   an LLM; the channel is unbounded (D-021's gate: cleanup should sustain faster than realtime, but a
 *   backlog must never stall the recogniser).
 * - **A crashed pass fails closed.** Anything thrown while cleaning becomes a failed pass, so the unit's
 *   own text is committed and the utterance survives; a dead worker would silently stop committing text.
 */
/** Work items processed serially by the single [CleanupPipeline] worker in strict FIFO order. */
sealed interface CleanupWork {
    data class Text(val text: String) : CleanupWork
    data class Edit(val instruction: String) : CleanupWork
    data object Undo : CleanupWork
}

/** UI-facing state for Voice Edit Mode. */
data class EditModeState(
    /** True when the breathing border should be shown (sticky mode, live trigger partial, or edit in flight). */
    val active: Boolean = false,
    /** True when in sticky edit mode until `"exit edit mode"` or tap. */
    val sticky: Boolean = false,
    /** True while an edit pass is executing on the cleanup worker. */
    val busy: Boolean = false,
    /** True when at least one pre-edit snapshot is available for Undo. */
    val canUndo: Boolean = false,
)

/**
 * What one pass did, in the terms the conversation-policy work is about: how full the cache was when it
 * ran, how many segments the conversation was already carrying, and whether the pass triggered a
 * rebuild. [index] is 1-based within the utterance. [unit] is the text handed to the engine, which for
 * a healed seam includes the overlap.
 *
 * Deliberately free of Android types so it can be recorded and analysed on the host.
 */
data class CleanupPassTelemetry(
    val index: Int,
    val unit: String,
    val cleanedText: String,
    val cleaned: Boolean,
    val tokensBefore: Int,
    val tokensAfter: Int,
    /** Segments already in the conversation when this pass ran (0 = the first of a fresh one). */
    val turnsInConversation: Int,
    val rebuiltAfter: Boolean,
    val rebuildReason: ConversationRebuildPolicy.RebuildReason?,
    val activeMs: Long,
    val ttftMs: Double,
    val decodeTimeMs: Double,
    val promptTokens: Long,
    val generatedTokens: Long,
    val note: String,
    val seamSource: SeamSource = SeamSource.NONE,
    val seamFallbackReason: FallbackReason? = null,
    /** The cleaned overlap (`SeamSplit.strippedOverlap`) this pass replaces, or empty if none. */
    val cleanedOverlap: String = "",
)

class CleanupPipeline(
    private val engine: CleanupEngine,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    /** Read per unit, so a settings change applies without a rebuild. */
    private val rules: () -> String,
    /** Number of sentences to rewrite across pause boundaries for seam healing. */
    private val healingSentencesCount: () -> Int = { 0 },
    /** When true, seam healing sends mapped raw ASR words for the overlap instead of cleaned text. */
    private val rawSeamContext: () -> Boolean = { false },
    /**
     * Rebuild the conversation after this many segments even when the cache is not near full
     * (0 = no turn limit). Read per pass, like [rules], so the Cleanup Lab can vary it per run.
     */
    private val maxTurns: () -> Int = { ConversationRebuildPolicy.NO_TURN_LIMIT },
    /** Called on [dispatcher], in order, once per unit. */
    private val onCommitted: suspend (CleanupCommit) -> Unit,
    /** Measurement hook, in pass order: the conversation position and outcome of each pass. */
    private val onPass: (CleanupPassTelemetry) -> Unit = {},
    /**
     * Grace before the engine's session is opened on the worker. Opening the session creates the
     * conversation and **prefills its system preface into the KV cache** — GPU work on the default
     * processor — while the caller's start-of-utterance UI motion (the floating pill's card, ~250 ms)
     * wants the GPU first. Deferring the prefill keeps the two from fighting for it. `0` disables the
     * grace, which is what the offline replay harnesses use: they have no UI to protect and measure
     * wall-clock time.
     */
    private val sessionStartGraceMs: Long = 0L,
    /** Fired on the cleanup worker when an edit pass starts/finishes. */
    private val onEditBusyChanged: (Boolean) -> Unit = {},
    /** Fired on the cleanup worker whenever the undo stack changes between empty and non-empty. */
    private val onUndoStackChanged: (Boolean) -> Unit = {},
    /** Fired on the cleanup worker with a short user-facing status when an edit fails or makes no change. */
    private val onEditStatus: (String) -> Unit = {},
) {

    private var queue: Channel<CleanupWork>? = null
    private var worker: Job? = null
    private val undoStack = ArrayDeque<String>()

    /** Segments cleaned since the current conversation was opened; drives the [maxTurns] trigger. */
    private var turnsSinceRebuild: Int = 0

    /** Passes run this utterance; the 1-based index carried in [CleanupPassTelemetry]. */
    private var passIndex: Int = 0

    /** The carried context and counters for the utterance in progress. */
    val state = UtteranceCleanupState()

    /** Total active inference milliseconds across all units in this utterance. */
    val totalActiveLlmMs: Long get() = state.totalActiveCleanMs

    /** The last finished pass, for the status line's timings. */
    @Volatile
    var lastPass: CleanupPass? = null
        private set

    /** Units submitted this utterance, whether or not they have been cleaned yet. */
    @Volatile
    var submitted: Int = 0
        private set

    /**
     * Starts an utterance. [initialTail] is any text already committed for this utterance — cleanup can
     * engage *mid-utterance*, when the model finishes loading, so the tail must start from what the user
     * already has on screen rather than from nothing (D-037).
     *
     * The pipeline sends **no context of its own**. Continuity comes from a healed seam (which is part
     * of the unit) or the session's KV cache; a cold start's field fit is a deterministic seam in the
     * app, never a prompt block (D-095).
     */
    fun begin(initialTail: String = "") {
        abort()
        state.reset()
        state.seed(initialTail)
        lastPass = null
        submitted = 0
        turnsSinceRebuild = 0
        passIndex = 0
        undoStack.clear()
        onUndoStackChanged(false)
        val channel = Channel<CleanupWork>(Channel.UNLIMITED)
        queue = channel
        worker = scope.launch(dispatcher) {
            // Open the engine's session **on the cleanup worker**. Creating the conversation prefills
            // the system preface + rules into the KV cache — hundreds of milliseconds of LLM work —
            // and `begin` is called from the caller's (main) thread, where that would stall the UI
            // (the pill's card is shown on that same pass; measured ~294 ms for a 2.1 kB preface).
            // Units only ever `trySend` onto `channel`, and the drain below runs after this returns,
            // so submission order is unchanged.
            if (sessionStartGraceMs > 0) delay(sessionStartGraceMs)
            engine.startSession(rules())
            for (work in channel) {
                when (work) {
                    is CleanupWork.Text -> processTextUnit(work.text)
                    is CleanupWork.Edit -> processEdit(work.instruction)
                    CleanupWork.Undo -> processUndo()
                }
            }
        }
    }

    private suspend fun processTextUnit(unit: String) {
        val healingCount = healingSentencesCount()
                val carriedTail = state.carriedTail
                val seam = if (healingCount > 0 && carriedTail.isNotBlank()) {
                    SeamHealer.split(carriedTail, healingCount)
                } else null
                val hasOverlap = seam != null && seam.strippedOverlap.isNotBlank()
                val seamSource: SeamSource
                val seamFallbackReason: FallbackReason?
                val overlapForModel: String
                if (!hasOverlap) {
                    seamSource = SeamSource.NONE
                    seamFallbackReason = null
                    overlapForModel = ""
                } else if (rawSeamContext()) {
                    val cleanedBoundary = carriedTail.length - seam.overlapText.length
                    when (val mapped = RawSeamMapper.map(carriedTail, cleanedBoundary, state.rawTail, state.seedLength)) {
                        is RawSeamResult.Mapped -> {
                            seamSource = SeamSource.RAW
                            seamFallbackReason = null
                            overlapForModel = mapped.rawOverlap
                        }
                        is RawSeamResult.Fallback -> {
                            seamSource = SeamSource.CLEANED
                            seamFallbackReason = mapped.reason
                            overlapForModel = seam.strippedOverlap
                        }
                    }
                } else {
                    seamSource = SeamSource.CLEANED
                    seamFallbackReason = null
                    overlapForModel = seam.strippedOverlap
                }
                val textToClean = if (hasOverlap) "$overlapForModel ${unit.trim()}" else unit
                val tokensBefore = engine.tokenCount
                val passStart = MonotonicClock.nowMs()
                val pass = runCatching { engine.clean(textToClean, rules()) }
                    .getOrElse { error ->
                        CleanupPass.failed(
                            unit,
                            "cleanup crashed — ${error.message ?: error::class.java.simpleName}",
                        )
                    }
                val passMs = MonotonicClock.nowMs() - passStart
                val passWithActive = if (pass.activeMs <= 0L) pass.copy(activeMs = passMs) else pass

                // Fail-closed guard: if seam healing was used, but the output dropped text abnormally
                // (less than half of the overlap length), fail closed to avoid erasing user text
                val finalPass = if (hasOverlap && passWithActive.cleaned && passWithActive.text.length < seam.strippedOverlap.length / 2) {
                    CleanupPass.failed(unit, "cleanup output suspiciously short — failing closed", activeMs = passWithActive.activeMs)
                } else {
                    passWithActive
                }

                lastPass = finalPass
                // A pass that FAILED with seam healing carries `textToClean` (overlap included) as its
                // unit. Committing that with the seam dropped would append the overlap a second time, so
                // fail closed on the new unit only — the words the user just spoke, shown once.
                val settledPass = if (hasOverlap && !finalPass.cleaned) {
                    CleanupPass.failed(unit, finalPass.note, activeMs = finalPass.activeMs)
                } else {
                    finalPass
                }
                val effectiveSeam = if (settledPass.cleaned) seam else null
                onCommitted(state.onPass(settledPass, effectiveSeam, rawUnit = unit))

                // Conversation policy. `turnsInConversation` is the count *before* this pass's rebuild
                // decision, which is what a quality-vs-position plot wants on the x-axis. The turn rule
                // does not depend on token reporting; the capacity rule does.
                val tokensAfter = engine.tokenCount
                val reason = ConversationRebuildPolicy.reasonFor(
                    tokenCount = tokensAfter,
                    contextTokens = engine.contextTokens,
                    turns = turnsSinceRebuild + 1,
                    maxTurns = maxTurns(),
                )

                onPass(
                    CleanupPassTelemetry(
                        index = ++passIndex,
                        unit = textToClean,
                        cleanedText = settledPass.text,
                        cleaned = settledPass.cleaned,
                        tokensBefore = tokensBefore,
                        tokensAfter = tokensAfter,
                        turnsInConversation = turnsSinceRebuild,
                        rebuiltAfter = reason != null,
                        rebuildReason = reason,
                        activeMs = settledPass.activeMs,
                        ttftMs = settledPass.ttftMs,
                        decodeTimeMs = settledPass.decodeTimeMs,
                        promptTokens = settledPass.promptTokens,
                        generatedTokens = settledPass.generatedTokens,
                        note = settledPass.note,
                        seamSource = seamSource,
                        seamFallbackReason = seamFallbackReason,
                        cleanedOverlap = if (hasOverlap) seam.strippedOverlap else "",
                    ),
                )

                // Proactive: rebuild the conversation once the trigger fires, here on the cleanup worker
                // while the ASR keeps producing the next segment. `startSession` closes the old
                // conversation first (never two caches at once) and prefills the new system preface, so
                // the next pass finds a warm, empty conversation — the rebuild cost is paid off the
                // critical path, not when a segment is waiting.
                if (reason != null) {
                    // The engine reports it — this class stays free of Android APIs so it is
                    // host-testable. The figures are the only ground truth for the effective KV
                    // ceiling, which the SDK does not expose.
                    engine.onConversationRebuilt(tokensAfter, engine.contextTokens)
                    engine.startSession(rules())
                    turnsSinceRebuild = 0
                } else {
                    // tokensAfter == 0 means no live conversation (a failed session was closed by the
                    // engine, or the engine is not loaded); the next pass starts fresh, so the turn
                    // budget restarts too.
                    turnsSinceRebuild = if (tokensAfter > 0) turnsSinceRebuild + 1 else 0
                }
    }

    private suspend fun processEdit(instruction: String) {
        onEditBusyChanged(true)
        try {
            val current = state.carriedTail
            if (current.isBlank()) {
                onEditStatus("Nothing to edit")
                return
            }
            val healingCount = healingSentencesCount()
            val editSentences = if (healingCount > 0) healingCount else DEFAULT_EDIT_SENTENCES
            val seam = SeamHealer.split(current, editSentences)
            val targetTail = seam.overlapText.ifBlank { current }
            val prefix = current.substring(0, current.length - targetTail.length)

            // Close the active dictation session before opening the standalone edit conversation
            // so two KV caches never coexist and deleted text is evicted from model memory.
            engine.closeSession()
            val pass = runCatching {
                engine.runStandalone(EditPrompt.build(targetTail, instruction))
            }.getOrElse { error ->
                CleanupPass.failed(
                    targetTail,
                    "edit crashed — ${error.message ?: error::class.java.simpleName}",
                )
            }

            val parsed = if (pass.cleaned) EditPrompt.parse(pass.text) else null
            val maxAllowed = maxOf(targetTail.length * 2, MIN_EDIT_MAX_CHARS)
            if (parsed == null || parsed.length > maxAllowed) {
                onEditStatus("Edit couldn't be applied")
                engine.startSession(rules())
                turnsSinceRebuild = 0
                return
            }

            // A reply identical to the target tail means the request didn't match anything in the
            // window: do not record a no-op undo point or flip `hasAppliedEdit`.
            if (parsed == targetTail.trim()) {
                onEditStatus("No change")
                engine.startSession(rules())
                turnsSinceRebuild = 0
                return
            }

            if (undoStack.size >= MAX_UNDO_DEPTH) {
                undoStack.removeFirst()
            }
            undoStack.addLast(current)
            onUndoStackChanged(true)

            val newCommitted = joinPrefixAndEditedTail(prefix, parsed)
            state.reset()
            state.seed(newCommitted)
            onCommitted(
                CleanupCommit(
                    text = newCommitted,
                    cleaned = true,
                    note = NOTE_EDITED,
                    prefix = "",
                    replaceAll = true,
                ),
            )
            engine.startSession(rules())
            turnsSinceRebuild = 0
        } finally {
            onEditBusyChanged(false)
        }
    }

    private suspend fun processUndo() {
        val restored = undoStack.removeLastOrNull() ?: return
        onUndoStackChanged(undoStack.isNotEmpty())
        state.reset()
        state.seed(restored)
        onCommitted(
            CleanupCommit(
                text = restored,
                cleaned = true,
                note = NOTE_UNDO,
                prefix = "",
                replaceAll = true,
            ),
        )
        if (engine.isLoaded) {
            engine.closeSession()
            engine.startSession(rules())
            turnsSinceRebuild = 0
        }
    }

    private fun joinPrefixAndEditedTail(prefix: String, editedTail: String): String {
        val cleanPrefix = prefix.trimEnd()
        val cleanTail = editedTail.trim()
        if (cleanTail.isEmpty()) return cleanPrefix
        if (cleanPrefix.isEmpty()) return cleanTail
        return cleanPrefix + PanelText.unitPrefix(cleanPrefix, cleanTail) + cleanTail
    }

    /**
     * Hands one unit to the queue. Called from the ASR thread, between frames: `trySend` and a counter,
     * nothing that can wait for the model. The seam, when healing is on, is derived from the carried
     * tail by the worker — there is no separate context to pass.
     *
     * @param unit The new text segment from ASR.
     */
    fun submit(unit: String) {
        val channel = queue ?: return
        if (unit.isBlank()) return
        if (channel.trySend(CleanupWork.Text(unit)).isSuccess) {
            submitted++
        }
    }

    /** Enqueues a Voice Edit Mode instruction onto the same serial worker queue. */
    fun submitEdit(instruction: String) {
        val channel = queue ?: return
        if (instruction.isBlank()) return
        channel.trySend(CleanupWork.Edit(instruction))
    }

    /** Enqueues a deterministic Undo onto the same serial worker queue. Returns false if drained. */
    fun submitUndo(): Boolean {
        val channel = queue ?: return false
        return channel.trySend(CleanupWork.Undo).isSuccess
    }

    /**
     * Pops the most recent undo snapshot directly when the worker queue is closed (e.g. when the
     * user taps Undo in the Review card after recording has stopped).
     */
    fun popUndoSnapshotAfterDrain(): String? {
        if (queue != null) return null
        val restored = undoStack.removeLastOrNull() ?: return null
        onUndoStackChanged(undoStack.isNotEmpty())
        state.reset()
        state.seed(restored)
        return restored
    }

    /**
     * Closes the queue and waits for every submitted unit to be cleaned and committed — the end of an
     * utterance, where the cost of the last unit's pass is paid (D-032: ~0.4-1.3 s for a few seconds of
     * speech, which is the accepted price of never showing the model a fragment).
     */
    suspend fun drain() {
        queue?.close()
        queue = null
        worker?.join()
        worker = null
        engine.closeSession()
    }

    /** Drops the queue without cleaning it. Nothing is committed, which is what cancel means. */
    fun abort() {
        val wasActive = queue != null || worker != null
        queue?.close()
        queue = null
        worker?.cancel()
        worker = null
        submitted = 0
        lastPass = null
        undoStack.clear()
        onUndoStackChanged(false)
        if (wasActive) {
            engine.closeSession()
        }
        state.reset()
    }

    /**
     * [abort], but waits for the cleanup worker to actually stop before returning. The Cleanup Lab
     * unloads its engine immediately after a cancelled run; calling `Engine.close()` while a native
     * pass is still in flight races the decode, and a swallowed close failure leaks the model. The
     * queued units are discarded ([Channel.cancel]) rather than drained, because abort never commits.
     */
    suspend fun abortAndJoin() {
        val job = worker
        val channel = queue
        val wasActive = job != null || channel != null
        queue = null
        worker = null
        channel?.cancel()
        if (job != null) {
            job.cancel()
            job.join()
        }
        submitted = 0
        lastPass = null
        undoStack.clear()
        onUndoStackChanged(false)
        if (wasActive) {
            engine.closeSession()
        }
        state.reset()
    }

    companion object {
        const val DEFAULT_EDIT_SENTENCES = 3
        const val MAX_UNDO_DEPTH = 10
        private const val MIN_EDIT_MAX_CHARS = 500
        const val NOTE_EDITED = "edited"
        const val NOTE_UNDO = "undo"
    }
}
