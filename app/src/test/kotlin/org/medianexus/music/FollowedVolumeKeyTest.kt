package org.medianexus.music

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowedVolumeKeyTest {
    @Test
    fun theVisibleActivityGetsTheKeyAndBackgroundLeavesItToAndroid() {
        val input = FollowedVolumeInput()
        val presses = mutableListOf<Pair<Int, Boolean>>()
        var available = true
        val adjust: (Int, Boolean) -> Boolean = { direction, repeat ->
            presses += direction to repeat
            available
        }
        val down = KeyEvent.KEYCODE_VOLUME_DOWN
        assertTrue(input.dispatch(down, KeyEvent.ACTION_DOWN, false, true, adjust))
        available = false
        assertTrue(input.dispatch(down, KeyEvent.ACTION_DOWN, true, true, adjust))
        assertTrue(input.dispatch(down, KeyEvent.ACTION_UP, false, true, adjust))
        assertFalse(input.dispatch(down, KeyEvent.ACTION_DOWN, false, false, adjust))
        assertFalse(input.dispatch(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN, false, true, adjust))
        assertEquals(listOf(-1 to false, -1 to true), presses)
    }
}
