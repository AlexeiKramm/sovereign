package io.github.alexeikramm.sovereign.cleanup

import io.github.alexeikramm.sovereign.data.WordDiffCalculator

/** Where the overlap handed to the cleanup model came from on a given pass. */
enum class SeamSource {
    /** No seam overlap was sent (first unit or healing disabled). */
    NONE,
    /** Overlap came from the cleaned committed tail (`SeamSplit.strippedOverlap`). */
    CLEANED,
    /** Overlap came from the utterance's raw ASR tail mapped via [RawSeamMapper]. */
    RAW,
}

/** Why [RawSeamMapper.map] fell back to the cleaned overlap on a pass. */
enum class FallbackReason {
    /** No raw ASR words have been recorded for this utterance yet. */
    NO_RAW,
    /** The cleaned boundary falls inside text seeded before this utterance's raw tracking began. */
    SEEDED,
    /** Token alignment around the boundary did not satisfy the confidence rule. */
    LOW_CONFIDENCE,
}

sealed class RawSeamResult {
    data class Mapped(val rawOverlap: String) : RawSeamResult()
    data class Fallback(val reason: FallbackReason) : RawSeamResult()
}

/**
 * Maps a seam-healing boundary found in the **cleaned** committed text back to a word position in
 * the utterance's **raw** ASR text.
 *
 * The boundary is always chosen on cleaned text (where punctuation is reliable) and projected onto
 * raw words via bounded word-level LCS. When alignment around the boundary is not confident, the
 * caller falls back to the cleaned overlap for that pass.
 *
 * Constants mirror `tools/raw_seam_alignment_probe.py`.
 */
object RawSeamMapper {

    /** Cleaned tokens examined on each side of the boundary. */
    const val ANCHOR_WINDOW = 3

    /** Minimum aligned tokens required on each side of the boundary. */
    const val ANCHOR_MIN = 2

    /** Maximum raw token gap allowed between the last anchor before and first anchor after. */
    const val MAX_RAW_GAP = 6

    /** Tail window cap on each sequence so alignment cost stays flat on long utterances. */
    const val MAX_ALIGN_TOKENS = 400

    private val TOKEN_REGEX = Regex("[^\\s\\-–—/]+")
    private val ORDINAL_OR_DIGITS = Regex("\\d+(st|nd|rd|th)?")

    private val NUMBER_WORDS = setOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
        "nineteen", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
        "hundred", "thousand", "million", "billion", "first", "second", "third", "fourth", "fifth",
        "sixth", "seventh", "eighth", "ninth", "tenth", "eleventh", "twelfth", "eighteenth",
        "twentieth", "thirtieth",
    )

    private data class SpanToken(
        val start: Int,
        val endInclusive: Int,
        val normalized: String?,
    )

    fun map(
        cleanedTail: String,
        cleanedBoundary: Int,
        rawTail: String,
        seedLength: Int,
    ): RawSeamResult {
        if (rawTail.isBlank()) {
            return RawSeamResult.Fallback(FallbackReason.NO_RAW)
        }
        if (seedLength > 0 && cleanedBoundary < seedLength) {
            return RawSeamResult.Fallback(FallbackReason.SEEDED)
        }
        if (cleanedBoundary <= 0) {
            return RawSeamResult.Mapped(rawTail.trim())
        }
        if (cleanedTail.isBlank() || cleanedBoundary >= cleanedTail.length) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }

        val cleanedTokens = tokenize(cleanedTail)
        val rawTokens = tokenize(rawTail)
        if (cleanedTokens.isEmpty() || rawTokens.isEmpty()) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }

        val c = cleanedTokens.indexOfFirst { it.endInclusive >= cleanedBoundary }
        if (c < 0) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }
        if (c == 0) {
            return RawSeamResult.Mapped(rawTail.trim())
        }

        val rawOffset = (rawTokens.size - MAX_ALIGN_TOKENS).coerceAtLeast(0)
        val cleanedOffset = (cleanedTokens.size - MAX_ALIGN_TOKENS).coerceAtLeast(0)
        if (c < cleanedOffset + ANCHOR_MIN) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }

        val rawSlice = rawTokens.subList(rawOffset, rawTokens.size)
        val cleanedSlice = cleanedTokens.subList(cleanedOffset, cleanedTokens.size)
        val c2r = alignLcs(rawSlice, cleanedSlice, rawOffset, cleanedOffset)

        val beforeStart = (c - ANCHOR_WINDOW).coerceAtLeast(0)
        val before = (beforeStart until c).mapNotNull { c2r[it] }
        val afterEnd = (c + ANCHOR_WINDOW).coerceAtMost(cleanedTokens.size)
        val after = (c until afterEnd).mapNotNull { c2r[it] }

        if (before.size < ANCHOR_MIN || after.size < ANCHOR_MIN) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }
        val lastBefore = before.last()
        val firstAfter = after.first()
        if (firstAfter <= lastBefore || firstAfter - lastBefore > MAX_RAW_GAP) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }

        // Raw words between the anchors (usually fillers) go into the re-cleaned window.
        val rawBoundaryToken = lastBefore + 1
        if (rawBoundaryToken !in rawTokens.indices) {
            return RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        }
        val rawOverlap = rawTail.substring(rawTokens[rawBoundaryToken].start).trim()
        return if (rawOverlap.isEmpty()) {
            RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE)
        } else {
            RawSeamResult.Mapped(rawOverlap)
        }
    }

    private fun tokenize(text: String): List<SpanToken> =
        TOKEN_REGEX.findAll(text).map { match ->
            SpanToken(
                start = match.range.first,
                endInclusive = match.range.last,
                normalized = normalizeAnchor(match.value),
            )
        }.toList()

    /**
     * Normalises a token for alignment. Digits and number words return `null` (non-anchors) so
     * spoken vs formatted forms like "forty-five" and "45" never create or break a match.
     */
    internal fun normalizeAnchor(token: String): String? {
        val norm = WordDiffCalculator.normalizeForDiff(token)
        if (norm.isEmpty() || norm in NUMBER_WORDS || ORDINAL_OR_DIGITS.matches(norm)) {
            return null
        }
        return norm
    }

    private fun alignLcs(
        rawSlice: List<SpanToken>,
        cleanedSlice: List<SpanToken>,
        rawOffset: Int,
        cleanedOffset: Int,
    ): Map<Int, Int> {
        val m = rawSlice.size
        val n = cleanedSlice.size
        val lcs = Array(m + 1) { IntArray(n + 1) }

        for (i in 1..m) {
            val r = rawSlice[i - 1].normalized
            for (j in 1..n) {
                val cl = cleanedSlice[j - 1].normalized
                if (r != null && r == cl) {
                    lcs[i][j] = lcs[i - 1][j - 1] + 1
                } else {
                    lcs[i][j] = maxOf(lcs[i - 1][j], lcs[i][j - 1])
                }
            }
        }

        val c2r = HashMap<Int, Int>()
        var i = m
        var j = n
        while (i > 0 && j > 0) {
            val r = rawSlice[i - 1].normalized
            val cl = cleanedSlice[j - 1].normalized
            if (r != null && r == cl && lcs[i][j] == lcs[i - 1][j - 1] + 1) {
                c2r[cleanedOffset + j - 1] = rawOffset + i - 1
                i--
                j--
            } else if (lcs[i - 1][j] >= lcs[i][j - 1]) {
                i--
            } else {
                j--
            }
        }
        return c2r
    }
}
