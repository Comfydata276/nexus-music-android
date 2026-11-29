package org.medianexus.music.ui.requests

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** What heads the Requests page ([heads]): the warnings hold whether or not a list was read. */
class PageHeadsTest {
    @get:Rule val limit: Timeout = Timeout.seconds(10)

    private val putBack = "An artist's setting couldn't be put back on Lidarr."

    @Test
    fun failuresDistinguishInitialReadAndRefresh() {
        assertEquals(listOf(Head.Why("away")), heads(false, "away"))
        assertEquals(listOf(Head.Failed("away")), heads(true, "away"))
        assertEquals(listOf(Head.Loading), heads(false, null))
        assertEquals(emptyList<Head>(), heads(true, null))
    }
}
