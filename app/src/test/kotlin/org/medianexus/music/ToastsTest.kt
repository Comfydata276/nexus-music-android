package org.medianexus.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToastsTest {
    @Test
    fun theSameNoticeGetsAFullPresentationWhenItsWindowCloses() {
        var recorded = 0
        var seen = 0
        var actions = 0
        val activity = Any()
        val sheet = Any()
        val dialog = Any()
        val toasts = Toasts(onNotice = { recorded++ })
        toasts.open(activity, modal = false)
        val closeSheet = toasts.open(sheet, modal = true)
        val closeDialog = toasts.open(dialog, modal = true)

        toasts.show("First notice", "Undo", onAction = { actions++ }, shown = { seen++ })
        toasts.show("Second notice")
        val inDialog = checkNotNull(toasts.presentation.value)
        assertEquals(dialog, inDialog.window)
        assertTrue(toasts.painted(inDialog))
        assertTrue(toasts.takeAction(inDialog))
        assertEquals(inDialog, toasts.presentation.value)

        closeDialog()
        val inSheet = checkNotNull(toasts.presentation.value)
        assertEquals(sheet, inSheet.window)
        assertEquals(inDialog.toast, inSheet.toast)
        assertFalse(toasts.finish(inDialog))
        assertTrue(toasts.painted(inSheet))
        assertTrue(inSheet.actionTaken)
        assertFalse(toasts.takeAction(inSheet))

        closeSheet()
        val inActivity = checkNotNull(toasts.presentation.value)
        assertEquals(activity, inActivity.window)
        assertEquals(inDialog.toast, inActivity.toast)
        assertFalse(toasts.finish(inSheet))
        assertTrue(toasts.painted(inActivity))
        assertTrue(toasts.finish(inActivity))
        assertEquals("Second notice", toasts.presentation.value?.toast?.text)
        assertTrue(toasts.finish(checkNotNull(toasts.presentation.value)))
        assertNull(toasts.presentation.value)
        assertEquals(2, recorded)
        assertEquals(1, seen)
        assertEquals(1, actions)
    }
}
