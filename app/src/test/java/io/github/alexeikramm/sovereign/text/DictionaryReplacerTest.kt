package io.github.alexeikramm.sovereign.text

import io.github.alexeikramm.sovereign.data.DictionaryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryReplacerTest {

    @Test
    fun `replaces explicit multi-word mishearing case-insensitively with exact correct casing`() {
        val entries = listOf(
            DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("Sharapa Onks", "sherpa onks")),
        )
        val result = DictionaryReplacer.apply(
            "I use SHARAPA ONKS and sherpa   onks every day.",
            entries,
        )
        assertEquals("I use sherpa-onnx and sherpa-onnx every day.", result)
    }

    @Test
    fun `normalizes unmistakable bare terms with mixed case digits or symbols`() {
        val entries = listOf(
            DictionaryEntry(correct = "LiteRT"),
            DictionaryEntry(correct = "iPhone"),
            DictionaryEntry(correct = "Gemma4"),
            DictionaryEntry(correct = "C++"),
            DictionaryEntry(correct = "sherpa-onnx"),
            DictionaryEntry(correct = ".NET"),
        )
        val result = DictionaryReplacer.apply(
            "running litert and gemma4 on iphone with c++, .net, and SHERPA-ONNX.",
            entries,
        )
        assertEquals(
            "running LiteRT and Gemma4 on iPhone with C++, .NET, and sherpa-onnx.",
            result,
        )
    }

    @Test
    fun `does not rewrite ordinary bare words like Go Rust Apple or all-caps IT`() {
        val entries = listOf(
            DictionaryEntry(correct = "Go"),
            DictionaryEntry(correct = "Rust"),
            DictionaryEntry(correct = "Apple"),
            DictionaryEntry(correct = "Bash"),
            DictionaryEntry(correct = "IT"),
            DictionaryEntry(correct = "Parakeet"),
        )
        val input = "I want to go home and eat an apple while it gets rust on the parakeet."
        assertEquals(input, DictionaryReplacer.apply(input, entries))
    }

    @Test
    fun `respects word boundaries and never corrupts substrings`() {
        val entries = listOf(
            DictionaryEntry(correct = "VAD", incorrect = listOf("bad")),
        )
        val result = DictionaryReplacer.apply(
            "badly behaved badge is bad, not my_bad.",
            entries,
        )
        assertEquals("badly behaved badge is VAD, not my_bad.", result)
    }

    @Test
    fun `handles unicode letters across Finnish and Russian boundaries`() {
        val entries = listOf(
            DictionaryEntry(correct = "Helsinki", incorrect = listOf("hyv")),
            DictionaryEntry(correct = "Äänekoski", incorrect = listOf("ääne koski")),
        )
        val result = DictionaryReplacer.apply(
            "hyvä matka ääne koski!",
            entries,
        )
        assertEquals("hyvä matka Äänekoski!", result)
    }

    @Test
    fun `longest match wins before shorter prefix`() {
        val entries = listOf(
            DictionaryEntry(correct = "Nemotron", incorrect = listOf("nem tron")),
            DictionaryEntry(correct = "Nemotron 3.5", incorrect = listOf("nem tron streaming")),
        )
        val result = DictionaryReplacer.apply(
            "Using nem tron streaming and nem tron here.",
            entries,
        )
        assertEquals("Using Nemotron 3.5 and Nemotron here.", result)
    }

    @Test
    fun `tie-break on duplicate incorrect phrase is deterministic alphabetical by correct`() {
        val entries = listOf(
            DictionaryEntry(correct = "Zeta", incorrect = listOf("foo")),
            DictionaryEntry(correct = "Alpha", incorrect = listOf("foo")),
        )
        assertEquals("Alpha", DictionaryReplacer.apply("foo", entries))
        assertEquals("Alpha", DictionaryReplacer.apply("foo", entries.reversed()))
    }

    @Test
    fun `single-pass alternation does not chain replacements`() {
        val entries = listOf(
            DictionaryEntry(correct = "bar baz", incorrect = listOf("foo")),
            DictionaryEntry(correct = "qux", incorrect = listOf("bar")),
        )
        assertEquals("bar baz", DictionaryReplacer.apply("foo", entries))
    }

    @Test
    fun `dollar signs and backslashes in correct spelling are treated literally`() {
        val entries = listOf(
            DictionaryEntry(correct = "\$HOME\\bin", incorrect = listOf("home bin")),
        )
        assertEquals("open \$HOME\\bin now", DictionaryReplacer.apply("open home bin now", entries))
    }

    @Test
    fun `empty entries or empty text returns input unchanged`() {
        val entries = listOf(DictionaryEntry(correct = "sherpa-onnx", incorrect = listOf("sharapa")))
        assertEquals("hello", DictionaryReplacer.apply("hello", emptyList()))
        assertEquals("", DictionaryReplacer.apply("", entries))
    }

    @Test
    fun `isUnmistakableBareTerm classifies tokens accurately`() {
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("LiteRT"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("iPhone"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("GitHub"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("Gemma4"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("C++"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm("sherpa-onnx"))
        assertTrue(DictionaryReplacer.isUnmistakableBareTerm(".NET"))

        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("Go"))
        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("Rust"))
        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("Apple"))
        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("Parakeet"))
        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("IT"))
        assertFalse(DictionaryReplacer.isUnmistakableBareTerm("   "))
    }
}
