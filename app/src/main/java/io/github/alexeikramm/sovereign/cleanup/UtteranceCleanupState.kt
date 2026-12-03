package io.github.alexeikramm.sovereign.cleanup

import io.github.alexeikramm.sovereign.text.PanelText

/** What one finished unit contributes to the utterance: the text for the cursor, and how it got there. */
data class CleanupCommit(
    val text: String,
    val cleaned: Boolean,
    val note: String,
    val prefix: String = " ",
    val overlapToDelete: String = "",
    /** When true, [text] replaces the entire committed transcript (used by Voice Edit Mode and Undo). */
    val replaceAll: Boolean = false,
)

/**
 * The carried context and the counters for one utterance — the part of the cleanup pipeline that is a
 * pure state machine, so its rules are tested on this machine rather than discovered at a cursor:
 *
 * - **Fail closed** (D-024): a pass that failed contributes the recogniser's own unit, verbatim. A
 *   mangled sentence is worse than an unpunctuated one, and a partial generation is never applied.
 * - **The tail is what was committed**, cleaned or not. Feeding only successful passes back would leave
 *   the model's context out of step with what the user is actually looking at — and on a unit where the
 *   pass failed, the raw text *is* the context.
 * - **Seam healing with overlap replacement**: when an overlap is healed across a boundary, the in-memory
 *   tail is replaced and [overlapToDelete] signals to the caller to replace it at the cursor atomically.
 */
class UtteranceCleanupState {

    private val committed = StringBuilder()
    private val rawCommitted = StringBuilder()

    /** Units finished, and how they got there. */
    var units: Int = 0
        private set

    var cleanedUnits: Int = 0
        private set

    var failedUnits: Int = 0
        private set

    /** Total active inference milliseconds spent across all passes this utterance. */
    var totalActiveCleanMs: Long = 0L
        private set

    /** The cleaned text so far: the context the next unit's pass is given (D-032 rule 5). */
    val carriedTail: String get() = committed.toString()

    /** The raw ASR words of every unit processed this utterance, joined with single spaces. */
    val rawTail: String get() = rawCommitted.toString()

    /** Character length of any text seeded before raw tracking began (no raw counterpart exists). */
    var seedLength: Int = 0
        private set

    /**
     * Starts from text that is already committed — units that went to the cursor before the cleanup stage
     * engaged, at the start of an utterance or while the model was still loading. Seeding it keeps the
     * model's context equal to what the user can see, which is rule 1 of this class applied to a partially
     * cleaned utterance.
     */
    fun seed(text: String) {
        if (text.isNotEmpty()) {
            committed.append(text)
            seedLength = committed.length
        }
    }

    fun onPass(
        pass: CleanupPass,
        seam: SeamSplit? = null,
        rawUnit: String = pass.unit,
    ): CleanupCommit {
        val raw = if (pass.cleaned) pass.text else pass.unit
        units++
        if (pass.cleaned) cleanedUnits++ else failedUnits++
        totalActiveCleanMs += pass.activeMs
        val trimmedRawUnit = rawUnit.trim()
        if (trimmedRawUnit.isNotEmpty()) {
            if (rawCommitted.isNotEmpty()) rawCommitted.append(' ')
            rawCommitted.append(trimmedRawUnit)
        }
        val body = raw.trim()
        if (body.isEmpty()) {
            return CleanupCommit(text = "", cleaned = pass.cleaned, note = pass.note, prefix = "")
        }

        if (pass.cleaned && seam != null && seam.overlapText.isNotEmpty()) {
            val overlapLen = seam.overlapText.length
            val deleted = if (committed.endsWith(seam.overlapText)) {
                committed.setLength(committed.length - overlapLen)
                true
            } else {
                false
            }
            val prefix = if (committed.isEmpty()) "" else PanelText.unitPrefix(committed.toString(), body)
            committed.append(prefix)
            committed.append(body)
            return CleanupCommit(
                text = body,
                cleaned = true,
                note = pass.note,
                prefix = prefix,
                overlapToDelete = if (deleted) seam.overlapText else "",
            )
        }

        val prefix = if (committed.isEmpty()) "" else PanelText.unitPrefix(committed.toString(), raw)
        committed.append(prefix)
        committed.append(body)
        return CleanupCommit(text = body, cleaned = pass.cleaned, note = pass.note, prefix = prefix)
    }

    fun reset() {
        committed.clear()
        rawCommitted.clear()
        seedLength = 0
        units = 0
        cleanedUnits = 0
        failedUnits = 0
        totalActiveCleanMs = 0L
    }
}
