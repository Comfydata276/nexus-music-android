package org.medianexus.music.ui.jam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.jam.Press
import org.medianexus.music.jam.Row
import org.medianexus.music.jam.SongId

/** A row of a Jam's queue under a finger: what is drawn meanwhile, and the one press it ends in. */
class JamDragTest {
    private fun rows(vararg names: String) = names.map { Row(SongId(it), it, "", null) }
    private fun JamDrag.names() = rows.joinToString("") { it.title }
    private val drag = JamDrag().apply { show(rows("a", "b", "c", "d")) }

    @Test
    fun letGoSomewhereElseItIsAskedForAndTheRowsAreTheJamsAgain() {
        drag.start(SongId("a"))
        assertTrue(drag.over(SongId("b")))
        assertTrue(drag.over(SongId("c")))
        assertEquals("bcad", drag.names())
        assertEquals(Press.Move(SongId("a"), SongId("c")), drag.drop())
        // Nothing moves by itself: the row moves when the Jam says it has.
        assertEquals("abcd", drag.names())
        assertNull(drag.lifted)
    }

    @Test
    fun broughtToTheTopItIsAfterNothing() {
        drag.start(SongId("c"))
        drag.over(SongId("b"))
        drag.over(SongId("a"))
        assertEquals("cabd", drag.names())
        assertEquals(Press.Move(SongId("c"), null), drag.drop())
    }

    @Test
    fun letGoWhereItWasNothingIsAsked() {
        drag.start(SongId("b"))
        drag.over(SongId("c"))
        drag.over(SongId("c"))
        assertEquals("abcd", drag.names())
        assertNull(drag.drop())
        assertNull("nothing lifted", drag.drop())
        drag.start(SongId("gone"))
        assertNull(drag.lifted)
    }

    @Test
    fun whatTheJamSaysMeanwhileIsHeldUntilTheFingerGoes() {
        drag.start(SongId("a"))
        drag.over(SongId("b"))
        drag.show(rows("b", "d"))
        assertEquals("bacd", drag.names())
        drag.start(SongId("c"))
        assertEquals("the first finger's", SongId("a"), drag.lifted)
        drag.cancel()
        assertEquals("bd", drag.names())
        // Its own row has gone meanwhile: asked for all the same, and the Jam answers for it.
        drag.show(rows("a", "b"))
        drag.start(SongId("a"))
        drag.over(SongId("b"))
        drag.show(rows("b"))
        assertEquals(Press.Move(SongId("a"), SongId("b")), drag.drop())
        assertEquals("b", drag.names())
    }

    /** The host takes the choosing back under the finger: the handle goes, and with it any word of
     *  the drag's end. The queue is not left standing as it was. */
    @Test
    fun theHostTakingTheChoosingBackEndsTheDrag() {
        drag.start(SongId("a"))
        drag.over(SongId("b"))
        drag.show(rows("a", "b", "c", "d"), moves = false)
        assertNull(drag.lifted)
        assertEquals("abcd", drag.names())
        assertNull(drag.drop())
        drag.show(rows("c"), moves = true)
        assertEquals("c", drag.names())
    }
}
