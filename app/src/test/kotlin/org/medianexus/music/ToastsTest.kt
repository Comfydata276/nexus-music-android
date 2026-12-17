package org.medianexus.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToastsTest {
    /**
     * P80 closing round (C3): a delete's end said for the account just signed out of stays when
     * the account changes before it is painted, and is painted then; the old account's other
     * toasts go, as before.
     */
    @Test
    fun aToastKeptAcrossAccountsIsPaintedAfterTheAccountChanges() {
        var account: String? = "wren"
        val toasts = Toasts(account = { account })
        toasts.show("Old account's notice")
        toasts.show("The listening history of the account you signed out of was deleted.", acrossAccounts = true)
        account = null
        toasts.accountChanged()
        val activity = Any()
        toasts.open(activity, modal = false)
        val shown = checkNotNull(toasts.presentation.value) { "the delete's end was thrown away with the account" }
        assertEquals("The listening history of the account you signed out of was deleted.", shown.toast.text)
        assertTrue(toasts.painted(shown))
        assertTrue(toasts.finish(shown))
        assertNull(toasts.presentation.value)
    }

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

    @Test
    fun accountScopedToastShowsOnlyForItsOwnerAndDropsAtSignOutOrSwitch() {
        var account: String? = "wren"
        val toasts = Toasts(account = { account })
        val activity = Any()
        toasts.open(activity, modal = false)

        // Dropped when signed out or targeting another account.
        toasts.showForAccount("Wrong owner", "other")
        assertNull(toasts.presentation.value)

        // Shown for its own account, and retired immediately on sign-out.
        toasts.showForAccount("Your listening history was deleted again.", "wren")
        assertEquals("Your listening history was deleted again.", toasts.presentation.value?.toast?.text)
        account = null
        toasts.accountChanged()
        assertNull(toasts.presentation.value)

        // Dropped if offered while signed out.
        toasts.showForAccount("Your listening history was kept.", "wren")
        assertNull(toasts.presentation.value)

        // Queued behind an across-accounts message: dropped on account switch while the first stays.
        account = "wren"
        toasts.accountChanged()
        toasts.show("The listening history of the account you signed out of was deleted.", acrossAccounts = true)
        toasts.showForAccount("That has been answered. Your listening is being added to your history again.", "wren")
        account = "other"
        toasts.accountChanged()
        val head = checkNotNull(toasts.presentation.value)
        assertEquals("The listening history of the account you signed out of was deleted.", head.toast.text)
        assertTrue(toasts.finish(head))
        assertNull(toasts.presentation.value)
    }
}
