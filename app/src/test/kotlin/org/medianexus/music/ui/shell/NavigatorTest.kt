package org.medianexus.music.ui.shell

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorTest {
    private fun Navigator.routes() = visible.map { it.route }

    @Test
    fun backGoesThroughTheTabThenToHomeThenOut() {
        val nav = Navigator.fresh()
        assertEquals(listOf(Route.Home), nav.routes())
        assertFalse(nav.canGoBack)

        nav.select(Tab.LIBRARY)
        nav.open(Route.Settings)
        // Home's history lies under the tab's, so Back can show where it leads.
        assertEquals(listOf(Route.Home, Route.Library, Route.Settings), nav.routes())
        nav.back()
        assertEquals(listOf(Route.Home, Route.Library), nav.routes())
        nav.back()
        assertEquals(Tab.HOME, nav.tab)
        assertEquals(listOf(Route.Home), nav.routes())
        // The tab's own history was kept for coming back to.
        assertEquals(listOf(Route.Library), nav.stack(Tab.LIBRARY).map { it.route })
    }

    @Test
    fun eachTabKeepsItsOwnHistoryAndChoosingItAgainGoesToItsStart() {
        val nav = Navigator.fresh()
        nav.open(Route.Settings)
        nav.select(Tab.SEARCH)
        nav.select(Tab.HOME)
        assertEquals(listOf(Route.Home, Route.Settings), nav.routes())
        nav.select(Tab.HOME)
        assertEquals(listOf(Route.Home), nav.routes())
        assertEquals(Motion.POP, nav.motion)
    }

    @Test
    fun twoVisitsToOnePageAreToldApart() {
        val nav = Navigator.fresh()
        nav.open(Route.Settings)
        nav.select(Tab.SEARCH)
        nav.open(Route.Settings)
        val ids = (nav.stack(Tab.HOME) + nav.stack(Tab.SEARCH) + nav.stack(Tab.LIBRARY)).map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun survivesBeingSavedAndRestored() {
        val nav = Navigator.fresh()
        nav.select(Tab.SEARCH)
        nav.open(Route.Settings)
        val saved = with(Navigator.saver) { SaverScope { true }.save(nav) }!!
        val back = Navigator.saver.restore(saved)!!
        assertEquals(Tab.SEARCH, back.tab)
        assertEquals(nav.visible, back.visible)
        back.open(Route.Settings)
        assertTrue(back.visible.map { it.id }.toSet().size == back.visible.size)
        // Something that no longer reads gives a fresh start, not a crash.
        assertEquals(listOf(Route.Home), Navigator.saver.restore("{not json")!!.routes())
    }

    @Test
    fun revocationRemovesRequestsFromEveryTabAndReturnsToTheTabRoot() {
        val nav = Navigator.fresh()
        nav.select(Tab.LIBRARY)
        nav.open(Route.Requests)
        nav.open(Route.OutsideAlbum("rg-1", "Paper Tides"))
        nav.select(Tab.SEARCH)
        nav.open(Route.OutsideArtist("qv", "Quillon Vane"))
        assertTrue(nav.removeRequests())
        assertEquals(listOf(Route.Library), nav.stack(Tab.LIBRARY).map { it.route })
        assertEquals(listOf(Route.Home, Route.Search), nav.routes())
        assertFalse(nav.removeRequests())
    }

    @Test
    fun removeDecemberBeforeIdPrunesOnlyOlderPlacesAcrossTabs() {
        val nav = Navigator.fresh()
        nav.select(Tab.LIBRARY)
        nav.open(Route.Stats(0))
        nav.open(Route.December)
        val cutoff = nav.nextPlaceId
        nav.select(Tab.HOME)
        nav.open(Route.Stats(0))
        nav.open(Route.December)
        nav.open(Route.Album("al-1", "First Light"))

        assertFalse(nav.removeDecember(beforeId = cutoff))
        assertEquals(listOf(Route.Library, Route.Stats(0)), nav.stack(Tab.LIBRARY).map { it.route })
        assertEquals(
            listOf(Route.Home, Route.Stats(0), Route.December, Route.Album("al-1", "First Light")),
            nav.stack(Tab.HOME).map { it.route },
        )
        assertFalse(nav.removeDecember())
        assertEquals(listOf(Route.Home, Route.Stats(0), Route.Album("al-1", "First Light")), nav.stack(Tab.HOME).map { it.route })
    }

    private fun decemberOnTop() = Navigator.fresh().apply {
        select(Tab.LIBRARY)
        open(Route.Stats(3))
        open(Route.December)
    }

    private fun Navigator.savedBy(saver: androidx.compose.runtime.saveable.Saver<Navigator, String>) =
        with(saver) { SaverScope { true }.save(this@savedBy) }!!

    /** The screen made anew in a running app (the text size changed in Android's settings). */
    @Test
    fun decemberIsStillOnTopWhenTheScreenIsMadeAnewInTheSameRun() {
        val run = Navigator.PutAway()
        val nav = decemberOnTop()
        val saved = nav.savedBy(Navigator.saver(run) { 4L })
        val back = Navigator.saver(run) { 4L }.restore(saved)!!
        assertEquals("the same places, December on top", nav.visible, back.visible)
        assertEquals(Tab.LIBRARY, back.tab)
    }

    @Test
    fun decemberIsLeftOutOfAFreshStart() {
        val saved = decemberOnTop().savedBy(Navigator.saver(Navigator.PutAway()) { 4L })
        val back = Navigator.saver(Navigator.PutAway()) { 4L }.restore(saved)!!
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3)), back.routes())
    }

    /** Recording switched off, signed out or the history deleted between the two screens. */
    @Test
    fun decemberWithdrawnBetweenTheTwoScreensIsNotPutBack() {
        val run = Navigator.PutAway()
        val saved = decemberOnTop().savedBy(Navigator.saver(run) { 4L })
        val back = Navigator.saver(run) { 5L }.restore(saved)!!
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3)), back.routes())
    }

    /** Only the very history this run put away last is taken as its own. */
    @Test
    fun anOlderHistoryThanTheLastPutAwayComesBackWithoutDecember() {
        val run = Navigator.PutAway()
        val nav = decemberOnTop()
        val older = nav.savedBy(Navigator.saver(run) { 4L })
        nav.open(Route.Settings)
        nav.savedBy(Navigator.saver(run) { 4L })
        val back = Navigator.saver(run) { 4L }.restore(older)!!
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3)), back.routes())
    }

    /** What a page keeps while another covers it is its visit's alone, and goes when that ends. */
    @Test
    fun aPagesMemoryLastsAsLongAsItsVisit() {
        val nav = Navigator.fresh()
        nav.select(Tab.LIBRARY)
        nav.open(Route.Stats(0))
        val stats = nav.visible.last().id
        nav.open(Route.December)
        val december = nav.visible.last().id
        nav.memory(stats).keep("n") { mutableListOf(1) } += 2
        nav.memory(december).keep("n") { mutableListOf(7) }
        nav.open(Route.Artist("a"))
        nav.select(Tab.HOME)
        assertEquals("kept under another page and another tab", listOf(1, 2), nav.memory(stats).keep("n") { mutableListOf<Int>() })
        assertEquals(listOf(7), nav.memory(december).keep("n") { mutableListOf<Int>() })

        nav.removeDecember()
        assertEquals("gone with December", emptyList<Int>(), nav.memory(december).keep("n") { mutableListOf<Int>() })
        assertEquals(listOf(1, 2), nav.memory(stats).keep("n") { mutableListOf<Int>() })
        val saved = with(Navigator.saver) { SaverScope { true }.save(nav) }!!
        assertEquals("nothing of it in the saved history", emptyList<Int>(), Navigator.saver.restore(saved)!!.memory(stats).keep("n") { mutableListOf<Int>() })
    }
}
