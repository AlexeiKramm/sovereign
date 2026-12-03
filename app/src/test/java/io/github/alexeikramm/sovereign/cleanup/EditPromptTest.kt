package io.github.alexeikramm.sovereign.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditPromptTest {

    @Test
    fun `build wraps text and instruction in dedicated tags`() {
        val built = EditPrompt.build("Fix the bad detection.", "replace bad with VAD")
        assertTrue(built.system.contains("text editor"))
        assertTrue(built.system.contains(EditPrompt.EMPTY_SENTINEL))
        assertEquals(
            "<text>\nFix the bad detection.\n</text>\n<instruction>\nreplace bad with VAD\n</instruction>",
            built.user,
        )
    }

    @Test
    fun `parse returns empty string on EMPTY sentinel and null on blank`() {
        assertEquals("", EditPrompt.parse("<EMPTY>"))
        assertEquals("", EditPrompt.parse("  <empty>  "))
        assertEquals("", EditPrompt.parse("Updated text: <EMPTY>"))
        assertNull(EditPrompt.parse(""))
        assertNull(EditPrompt.parse("   \n  "))
    }

    @Test
    fun `parse strips tags fences labels and outer quotes`() {
        assertEquals("Fix the VAD detection.", EditPrompt.parse("<text>\nFix the VAD detection.\n</text>"))
        assertEquals("Fix the VAD detection.", EditPrompt.parse("```\nFix the VAD detection.\n```"))
        assertEquals("Fix the VAD detection.", EditPrompt.parse("Edited text: Fix the VAD detection."))
        assertEquals("Fix the VAD detection.", EditPrompt.parse("\"Fix the VAD detection.\""))
    }
}
