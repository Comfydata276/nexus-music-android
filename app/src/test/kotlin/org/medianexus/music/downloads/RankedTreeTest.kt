package org.medianexus.music.downloads

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class RankedTreeTest {
    @Test
    fun rankedRowsMatchAnOrdinarySortedMapThroughReplacementsAndRemovals() {
        var tree = RankedTree<Int, String>()
        val expected = sortedMapOf<Int, String>()
        val random = Random(51)
        repeat(2_000) { step ->
            val id = random.nextInt(300)
            val before = tree
            val oldValues = expected.values.toList()
            if (random.nextBoolean()) {
                val value = "row $step"
                tree = tree.put(id, value)
                expected[id] = value
            } else {
                tree = tree.remove(id)
                expected.remove(id)
            }
            assertEquals(oldValues, before.rows().asSequence().toList())
            val rows = expected.values.toList()
            assertEquals(rows, tree.asList())
            assertEquals(rows.hashCode(), tree.asList().hashCode())
            assertEquals(expected.values.reversed(), tree.rows(reverse = true).asSequence().toList())
            expected.values.forEachIndexed { index, value -> assertEquals(value, tree.at(index)) }
        }
    }

    @Test
    fun removingAndAddingAgainPlacesTheSongLastWithoutChangingOldSnapshots() {
        val first = SongMap<String>().put("g", "one").put("a", "two").put("x", "three")
        val edited = first.put("a", "updated").remove("g").put("g", "one")
        assertEquals(listOf("g", "a", "x"), first.keys.toList())
        assertEquals(listOf("a", "x", "g"), edited.keys.toList())
        assertEquals(listOf("one", "three", "updated"), edited.reversedValues)
        val same = linkedMapOf("g" to "one", "a" to "updated", "x" to "three")
        assertEquals(same, edited)
        assertEquals(same.hashCode(), edited.hashCode())
    }
}
