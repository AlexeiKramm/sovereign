package io.github.alexeikramm.sovereign.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditModeDetectorTest {

    @Test
    fun `standalone edit mode enters sticky mode`() {
        assertEquals(EditTrigger.EnterSticky, EditModeDetector.detectTrigger("edit mode"))
        assertEquals(EditTrigger.EnterSticky, EditModeDetector.detectTrigger("Edit Mode."))
        assertEquals(EditTrigger.EnterSticky, EditModeDetector.detectTrigger("  EDIT   MODE,  "))
        assertEquals(EditTrigger.EnterSticky, EditModeDetector.detectTrigger("Edit mode!"))
    }

    @Test
    fun `punctuation-delimited edit mode triggers one-shot with instruction`() {
        assertEquals(
            EditTrigger.OneShot("delete the last sentence."),
            EditModeDetector.detectTrigger("Edit mode, delete the last sentence."),
        )
        assertEquals(
            EditTrigger.OneShot("replace bad with VAD"),
            EditModeDetector.detectTrigger("edit mode. replace bad with VAD"),
        )
        assertEquals(
            EditTrigger.OneShot("undo"),
            EditModeDetector.detectTrigger("Edit mode: undo"),
        )
    }

    @Test
    fun `ordinary prose starting with edit mode without punctuation does not trigger`() {
        assertEquals(EditTrigger.None, EditModeDetector.detectTrigger("Edit mode is broken"))
        assertEquals(EditTrigger.None, EditModeDetector.detectTrigger("edit mode doesn't work yet"))
        assertEquals(EditTrigger.None, EditModeDetector.detectTrigger("I like edit mode, it helps"))
        assertEquals(EditTrigger.None, EditModeDetector.detectTrigger(""))
    }

    @Test
    fun `exit and undo commands match cleanly with optional punctuation`() {
        assertTrue(EditModeDetector.isExitCommand("exit edit"))
        assertTrue(EditModeDetector.isExitCommand("Exit Edit."))
        assertTrue(EditModeDetector.isExitCommand("exit edit mode"))
        assertTrue(EditModeDetector.isExitCommand("Exit Edit Mode."))
        assertFalse(EditModeDetector.isExitCommand("please exit edit mode now"))

        assertTrue(EditModeDetector.isUndoCommand("undo"))
        assertTrue(EditModeDetector.isUndoCommand("Undo."))
        assertTrue(EditModeDetector.isUndoCommand("undo that!"))
        assertFalse(EditModeDetector.isUndoCommand("undo the last two words"))
    }

    @Test
    fun `startsWithTrigger lights up on trigger and drops back to false on prose`() {
        assertTrue(EditModeDetector.startsWithTrigger("Edit mode"))
        assertTrue(EditModeDetector.startsWithTrigger("Edit mode, delete"))
        assertFalse(EditModeDetector.startsWithTrigger("Edit mode is"))
        assertFalse(EditModeDetector.startsWithTrigger("Hello world"))
    }
}
