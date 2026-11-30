package io.github.alexeikramm.sovereign.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RawSeamMapperTest {

    @Test
    fun `constants match raw_seam_alignment_probe`() {
        assertEquals(3, RawSeamMapper.ANCHOR_WINDOW)
        assertEquals(2, RawSeamMapper.ANCHOR_MIN)
        assertEquals(6, RawSeamMapper.MAX_RAW_GAP)
    }

    @Test
    fun `maps sentence boundary with leading filler included in raw window`() {
        val cleaned = "I think we should move the deadline. It is late."
        val raw = "um I think we should move the deadline uh it is late"
        val seam = SeamHealer.split(cleaned, sentenceCount = 1)
        val boundary = cleaned.length - seam.overlapText.length

        val result = RawSeamMapper.map(cleaned, boundary, raw, seedLength = 0)
        assertEquals(RawSeamResult.Mapped("uh it is late"), result)
    }

    @Test
    fun `whole tail overlap with no seed maps to start of raw tail`() {
        val cleaned = "It is late."
        val raw = "uh it is late"
        val result = RawSeamMapper.map(cleaned, cleanedBoundary = 0, rawTail = raw, seedLength = 0)
        assertEquals(RawSeamResult.Mapped("uh it is late"), result)
    }

    @Test
    fun `boundary inside seeded prefix falls back with SEEDED`() {
        val cleaned = "Previously committed text. New sentence here."
        val raw = "new sentence here"
        val result = RawSeamMapper.map(
            cleanedTail = cleaned,
            cleanedBoundary = 0,
            rawTail = raw,
            seedLength = "Previously committed text.".length,
        )
        assertEquals(RawSeamResult.Fallback(FallbackReason.SEEDED), result)
    }

    @Test
    fun `empty raw tail falls back with NO_RAW`() {
        val cleaned = "First sentence. Second sentence."
        val boundary = cleaned.indexOf("Second")
        assertEquals(
            RawSeamResult.Fallback(FallbackReason.NO_RAW),
            RawSeamMapper.map(cleaned, boundary, rawTail = "", seedLength = 0),
        )
        assertEquals(
            RawSeamResult.Fallback(FallbackReason.NO_RAW),
            RawSeamMapper.map(cleaned, boundary, rawTail = "   ", seedLength = 0),
        )
    }

    @Test
    fun `heavily reworded anchors fall back with LOW_CONFIDENCE`() {
        val cleaned = "The quarterly budget review concluded early. Subsequent action items follow."
        val raw = "we finished talking about money soon after that more stuff came up"
        val boundary = cleaned.indexOf("Subsequent")

        val result = RawSeamMapper.map(cleaned, boundary, raw, seedLength = 0)
        assertEquals(RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE), result)
    }

    @Test
    fun `numbers are non-anchors and neither create nor break a match`() {
        // Non-anchor normalization check
        assertNull(RawSeamMapper.normalizeAnchor("45"))
        assertNull(RawSeamMapper.normalizeAnchor("forty"))
        assertNull(RawSeamMapper.normalizeAnchor("five"))
        assertNull(RawSeamMapper.normalizeAnchor("3rd"))
        assertNull(RawSeamMapper.normalizeAnchor("third"))

        // With 2 surrounding non-number words on each side, "forty-five" vs "45" does not break the match.
        val cleaned = "We waited 45 minutes. The 3rd train arrived."
        val raw = "we waited forty-five minutes um the third train arrived"
        val boundary = cleaned.indexOf("The")
        val mapped = RawSeamMapper.map(cleaned, boundary, raw, seedLength = 0)
        assertEquals(RawSeamResult.Mapped("um the third train arrived"), mapped)

        // When only numbers match across the boundary (only 1 non-number anchor on a side), it must NOT match.
        val cleanedNumOnly = "It was 45. 3rd time."
        val rawNumOnly = "it was forty-five third time"
        val boundaryNumOnly = cleanedNumOnly.indexOf("3rd")
        val fallback = RawSeamMapper.map(cleanedNumOnly, boundaryNumOnly, rawNumOnly, seedLength = 0)
        assertEquals(RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE), fallback)
    }

    @Test
    fun `raw gap larger than MAX_RAW_GAP falls back with LOW_CONFIDENCE`() {
        val cleaned = "Alpha beta gamma. Delta epsilon zeta."
        // 7 raw tokens between gamma and delta -> gap = 8 > MAX_RAW_GAP (6)
        val raw = "alpha beta gamma um uh like you know well actually delta epsilon zeta"
        val boundary = cleaned.indexOf("Delta")

        val result = RawSeamMapper.map(cleaned, boundary, raw, seedLength = 0)
        assertEquals(RawSeamResult.Fallback(FallbackReason.LOW_CONFIDENCE), result)
    }

    @Test
    fun `long utterance beyond 400 tokens still maps tail boundary cleanly`() {
        val prefix = (1..450).joinToString(" ") { "word$it" }
        val cleaned = "$prefix. We should move the deadline. It is late."
        val raw = "$prefix we should move the deadline uh it is late"
        val boundary = cleaned.indexOf("It is late.")

        val result = RawSeamMapper.map(cleaned, boundary, raw, seedLength = 0)
        assertTrue("Expected Mapped, got $result", result is RawSeamResult.Mapped)
        assertEquals("uh it is late", (result as RawSeamResult.Mapped).rawOverlap)
    }
}
