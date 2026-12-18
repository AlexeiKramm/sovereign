package io.github.alexeikramm.sovereign.cleanup

/**
 * Word-based token estimate for Gemma output, shared by the end-of-pass fallback (when LiteRT-LM's
 * native counter is unavailable) and the live per-utterance speed readout.
 *
 * The live readout cannot count stream callbacks as tokens: with speculative decoding (MTP) one
 * callback carries several accepted tokens — measured ~2.5 on Gemma 4 E4B (690 callbacks vs 1706
 * native tokens), so a callback count under-reports speed by that factor.
 */
object TokenEstimate {

    /** Cleaned English text averages ~1.3 Gemma tokens per word. */
    private const val TOKENS_PER_WORD = 1.32

    fun fromWords(words: Int): Long = (words * TOKENS_PER_WORD).toLong().coerceAtLeast(1L)

    fun fromText(text: String): Long =
        fromWords(text.trim().split(Regex("\\s+")).count { it.isNotBlank() })

    /** Counts words incrementally as text streams in, so a long pass is never rescanned per chunk. */
    class Streaming {
        var words: Int = 0
            private set
        private var inWord = false

        fun append(text: String) {
            for (c in text) {
                if (c.isWhitespace()) {
                    inWord = false
                } else if (!inWord) {
                    inWord = true
                    words++
                }
            }
        }

        /** Estimated tokens so far; never below [chunks], since every callback carries at least one. */
        fun tokens(chunks: Int): Int =
            if (words == 0) chunks else maxOf(chunks.toLong(), fromWords(words)).toInt()
    }
}
