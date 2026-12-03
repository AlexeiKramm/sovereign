package io.github.alexeikramm.sovereign.text

import io.github.alexeikramm.sovereign.data.DictionaryEntry
import java.util.Locale

/**
 * Deterministic, pre-LLM dictionary replacement for known ASR mishearings and unmistakable
 * technical tokens.
 *
 * Works alongside the LLM spelling list (`CleanupPrompt.build`):
 * - Every explicit `incorrect -> correct` mapping is replaced deterministically (case-insensitive
 *   match, exact `correct` casing output), so repeat ASR errors are fixed 100% reliably before
 *   cleanup — and even when LLM cleanup is off.
 * - Bare `correct` entries are normalized for casing **only** when the term is an unmistakable
 *   non-ordinary token (mixed case like `LiteRT`/`iPhone`, digits like `Gemma4`, or symbols like
 *   `C++`/`sherpa-onnx`). Plain title-case or lowercase words (`Go`, `Rust`, `Apple`) are never
 *   rewritten deterministically from bare entries and remain LLM-only spelling hints.
 *
 * Matching uses Unicode-safe word boundaries (`(?<![\p{L}\p{N}_])` / `(?![\p{L}\p{N}_])`),
 * longest-first single-pass alternation (so replacements never chain), and deterministic
 * alphabetical-by-`correct` tie-breaking when two entries share an `incorrect` phrase.
 */
object DictionaryReplacer {

    private val WHITESPACE = Regex("\\s+")

    /** Pre-compiled replacement table, snapshotted once per utterance for zero per-unit I/O. */
    class Compiled internal constructor(
        private val regex: Regex?,
        private val replacements: Map<String, String>,
    ) {
        val isEmpty: Boolean get() = regex == null

        fun apply(text: String): String {
            val activeRegex = regex ?: return text
            if (text.isEmpty()) return text
            return activeRegex.replace(text) { match ->
                replacements[normalizeKey(match.value)] ?: match.value
            }
        }

        companion object {
            val EMPTY = Compiled(regex = null, replacements = emptyMap())
        }
    }

    /** Compiles [entries] into a single-pass matcher. Safe to reuse across an utterance. */
    fun compile(entries: List<DictionaryEntry>): Compiled {
        if (entries.isEmpty()) return Compiled.EMPTY

        val candidates = ArrayList<Pair<String, String>>()
        for (entry in entries) {
            val correct = entry.correct.trim()
            if (correct.isEmpty()) continue
            for (inc in entry.incorrect) {
                val key = normalizeKey(inc)
                if (key.isNotEmpty()) {
                    candidates.add(key to correct)
                }
            }
            if (isUnmistakableBareTerm(correct)) {
                val key = normalizeKey(correct)
                if (key.isNotEmpty()) {
                    candidates.add(key to correct)
                }
            }
        }
        if (candidates.isEmpty()) return Compiled.EMPTY

        // Longest pattern wins; ties break deterministically alphabetically by `correct`.
        candidates.sortWith(
            compareByDescending<Pair<String, String>> { it.first.length }
                .thenBy { it.second.lowercase(Locale.ROOT) }
                .thenBy { it.second },
        )

        val replacements = LinkedHashMap<String, String>()
        for ((key, correct) in candidates) {
            replacements.putIfAbsent(key, correct)
        }

        val alternation = replacements.keys.joinToString("|") { key ->
            key.split(' ').joinToString("\\s+") { Regex.escape(it) }
        }
        val regex = Regex(
            pattern = "(?<![\\p{L}\\p{N}_])(?:$alternation)(?![\\p{L}\\p{N}_])",
            option = RegexOption.IGNORE_CASE,
        )
        return Compiled(regex = regex, replacements = replacements)
    }

    /** Convenience one-shot replacement (used by `reprocess` and tests). */
    fun apply(text: String, entries: List<DictionaryEntry>): String =
        compile(entries).apply(text)

    /**
     * True only for tokens that cannot be ordinary dictionary words:
     * - contains a digit (`Gemma4`, `v3`), OR
     * - contains a non-letter, non-whitespace symbol (`C++`, `sherpa-onnx`, `.NET`, `LiteRT-LM`), OR
     * - has mixed case with an internal uppercase letter (`LiteRT`, `iPhone`, `GitHub`, `OpenAI`).
     *
     * Plain title-case (`Go`, `Rust`, `Apple`), lowercase (`parakeet`), or all-caps (`IT`, `US`)
     * single words return false so they never corrupt ordinary prose.
     */
    internal fun isUnmistakableBareTerm(term: String): Boolean {
        val trimmed = term.trim()
        if (trimmed.isEmpty()) return false
        var hasUpper = false
        var hasLower = false
        var hasInternalUpper = false
        for (i in trimmed.indices) {
            val c = trimmed[i]
            if (c.isDigit()) return true
            if (!c.isLetter() && !c.isWhitespace()) return true
            if (c.isUpperCase()) {
                hasUpper = true
                if (i > 0 && trimmed[i - 1].isLetter()) {
                    hasInternalUpper = true
                }
            } else if (c.isLowerCase()) {
                hasLower = true
            }
        }
        return hasUpper && hasLower && hasInternalUpper
    }

    private fun normalizeKey(text: String): String =
        text.trim().replace(WHITESPACE, " ").lowercase(Locale.ROOT)
}
