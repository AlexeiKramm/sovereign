package io.github.alexeikramm.sovereign.cleanup

/** Result of inspecting a dictated ASR unit for the `"edit mode"` trigger phrase. */
sealed interface EditTrigger {
    /** Normal dictated prose; not an edit trigger. */
    data object None : EditTrigger

    /** Standalone `"edit mode"` — enter sticky edit mode until `"exit edit mode"`. */
    data object EnterSticky : EditTrigger

    /** `"edit mode<punct> <instruction>"` — apply one edit and return to dictation. */
    data class OneShot(val instruction: String) : EditTrigger
}

/**
 * Pure, deterministic detector for Voice Edit Mode commands (Plan B).
 *
 * Rules:
 * - Standalone `"edit mode"` (optional trailing punctuation) -> [EditTrigger.EnterSticky].
 * - Leading `"edit mode"` followed immediately by a punctuation separator (`,`, `.`, `:`, `;`,
 *   `—`, `–`, `!`, `?`) and non-empty text -> [EditTrigger.OneShot].
 * - Leading `"edit mode"` followed directly by words without punctuation (e.g. `"Edit mode is
 *   broken"`) -> [EditTrigger.None], preventing false triggers when dictating about the feature.
 * - `"exit edit mode"` exits sticky mode; `"undo"` / `"undo that"` restores the pre-edit snapshot.
 */
object EditModeDetector {

    private val ENTER_STICKY = Regex(
        pattern = "^\\s*edit\\s+mode[\\s.,!?;:—–]*$",
        option = RegexOption.IGNORE_CASE,
    )

    private val ONE_SHOT = Regex(
        pattern = "^\\s*edit\\s+mode\\s*[.,!?;:—–]+\\s*(.+)$",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val EXIT_COMMAND = Regex(
        pattern = "^\\s*exit\\s+edit(?:\\s+mode)?[\\s.,!?;:—–]*$",
        option = RegexOption.IGNORE_CASE,
    )

    private val UNDO_COMMAND = Regex(
        pattern = "^\\s*undo(?:\\s+that)?[\\s.,!?;:—–]*$",
        option = RegexOption.IGNORE_CASE,
    )

    fun detectTrigger(unit: String): EditTrigger {
        if (unit.isBlank()) return EditTrigger.None
        if (ENTER_STICKY.matches(unit)) return EditTrigger.EnterSticky
        val match = ONE_SHOT.matchEntire(unit) ?: return EditTrigger.None
        val instruction = match.groupValues[1].trim()
        return if (instruction.isNotEmpty()) EditTrigger.OneShot(instruction) else EditTrigger.EnterSticky
    }

    fun isExitCommand(unit: String): Boolean =
        unit.isNotBlank() && EXIT_COMMAND.matches(unit)

    fun isUndoCommand(unit: String): Boolean =
        unit.isNotBlank() && UNDO_COMMAND.matches(unit)

    /**
     * Live partial cue for streaming ASR (Nemotron): true while [partial] matches either a
     * standalone `"edit mode"` or a punctuation-delimited one-shot command, and automatically
     * drops back to false if the speaker continues into ordinary prose (`"Edit mode is broken"`).
     */
    fun startsWithTrigger(partial: String): Boolean =
        detectTrigger(partial) != EditTrigger.None
}
