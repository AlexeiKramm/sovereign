package io.github.alexeikramm.sovereign.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

class TokenEstimateTest {

    @Test
    fun `streaming word count matches whole-text count across arbitrary chunk splits`() {
        val text = "Send the draft to the product team before 3:30 PM, please."
        val streaming = TokenEstimate.Streaming()
        // Split mid-word and on whitespace, as a speculative stream does.
        listOf("Send th", "e draft to", " the ", "product team bef", "ore 3:30 PM,", " please.")
            .forEach(streaming::append)

        assertEquals(11, streaming.words)
        assertEquals(TokenEstimate.fromText(text).toInt(), streaming.tokens(chunks = 6))
    }

    @Test
    fun `multi-token chunks are estimated from words, not counted as one token each`() {
        val streaming = TokenEstimate.Streaming()
        // 4 callbacks carrying 20 words: a callback count would claim 4 tokens.
        repeat(4) { streaming.append("one two three four five ") }

        assertEquals(26, streaming.tokens(chunks = 4)) // 20 words * 1.32
    }

    @Test
    fun `estimate never drops below the callback count`() {
        val streaming = TokenEstimate.Streaming()
        streaming.append("ab")
        assertEquals(10, streaming.tokens(chunks = 10))
        assertEquals(3, TokenEstimate.Streaming().tokens(chunks = 3))
    }
}
