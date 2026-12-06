package org.medianexus.music.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Settings' words for the yearly recap say what Windows says. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RecapWordsTest {
    @Test
    fun aFullAccountReadsAsOnWindows() {
        // Windows: ui/pages.slint, the recording row's detail when the account is full.
        assertEquals("Your listening history on this server is full",
            RuntimeEnvironment.getApplication().getString(R.string.nexus_recap_full))
    }
}
