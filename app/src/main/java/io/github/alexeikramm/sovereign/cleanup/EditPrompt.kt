package io.github.alexeikramm.sovereign.cleanup

/**
 * Dedicated, single-purpose prompt for Voice Edit Mode (Plan B).
 *
 * Kept completely separate from [CleanupPrompt] so normal dictation stays lean and unaffected,
 * and the 2B model only has to focus on applying one explicit edit instruction to a bounded tail
 * window (`SeamHealer` split).
 */
object EditPrompt {

    /**
     * Explicit sentinel returned when the edit instruction deletes the entire target text.
     * Distinguishes a deliberate full deletion (`""`) from a blank/failed model reply (`null`).
     */
    const val EMPTY_SENTINEL = "<EMPTY>"

    const val SYSTEM_INSTRUCTION =
        "You are an interactive text editor. The user gives you existing text inside <text> tags " +
            "and a spoken edit request inside <instruction> tags. The request may be casual or " +
            "conversational (\"hey, change X to Y\", \"take that word out from between A and B\", " +
            "\"delete the last sentence\"). Apply the requested edit to <text> and preserve " +
            "everything not mentioned. Output only the updated text: no greeting, notes, quotes, " +
            "or tags. If the request deletes all of <text>, output exactly $EMPTY_SENTINEL.\n\n" +
            "Example 1\n" +
            "<text>\nWe will ship the beta next Tuesday. It needs one more check.\n</text>\n" +
            "<instruction>\nhey can you change Tuesday to Thursday\n</instruction>\n" +
            "Output: We will ship the beta next Thursday. It needs one more check.\n\n" +
            "Example 2\n" +
            "<text>\nThe quick brown fox jumps over the lazy dog.\n</text>\n" +
            "<instruction>\ntake the word brown out from between quick and fox\n</instruction>\n" +
            "Output: The quick fox jumps over the lazy dog.\n\n" +
            "Example 3\n" +
            "<text>\nFirst sentence. Remove this one.\n</text>\n" +
            "<instruction>\ndelete the last sentence\n</instruction>\n" +
            "Output: First sentence."

    private val LEADING_LABEL = Regex(
        pattern = "^(updated( text)?|edited( text)?|output|result)\\s*:\\s*",
        option = RegexOption.IGNORE_CASE,
    )

    fun build(text: String, instruction: String): CleanupPrompt.Messages =
        CleanupPrompt.Messages(
            system = SYSTEM_INSTRUCTION,
            user = "<text>\n$text\n</text>\n<instruction>\n$instruction\n</instruction>",
        )

    /**
     * Parses a raw edit-pass reply.
     *
     * @return `""` when the model emitted [EMPTY_SENTINEL] (deliberate full deletion),
     *         non-blank updated text on normal edit, or `null` when the reply is blank/invalid.
     */
    fun parse(raw: String): String? {
        var text = raw.trim()
        if (text.isEmpty()) return null

        text = text.removePrefix("<text>").trim()
        text = text.removeSuffix("</text>").trim()

        if (text.startsWith("```")) {
            val afterFence = text.removePrefix("```")
            val firstNewline = afterFence.indexOf('\n')
            text = if (firstNewline >= 0) afterFence.substring(firstNewline + 1) else afterFence
            text = text.trim().removeSuffix("```").trim()
        }

        text = LEADING_LABEL.replaceFirst(text, "").trim()

        if (text.length > 1 && text.first() == '"' && text.last() == '"') {
            text = text.substring(1, text.length - 1).trim()
        }

        if (text.isEmpty()) return null
        if (text.equals(EMPTY_SENTINEL, ignoreCase = true)) return ""
        return text
    }
}
