package org.medianexus.music.jam

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.playback.Repeat

/**
 * Everything the Jam machine shows and every press crosses the bridge (T-2). Two files hold both
 * sides: `jam/shown.json` is written from core's own values by `native/src/jam_guest.rs`, whose tests
 * hold it, and read here; `jam/presses.json` is what this side writes, read there. Read strictly: a
 * field core gains is one more in the file, and this fails until Kotlin has it.
 */
@OptIn(ExperimentalSerializationApi::class)
class JamBridgeTest {
    /** As `Core` has it, but for this: nothing unknown is let by. */
    private val strict = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        namingStrategy = JsonNamingStrategy.SnakeCase
        classDiscriminator = "kind"
    }

    private fun file(name: String) = javaClass.getResourceAsStream("/jam/$name")!!.use { it.readBytes().decodeToString() }
    private val shown = strict.decodeFromString(ListSerializer(Shown.serializer()), file("shown.json"))

    private val link = "https://jam.example.test/jam/0123456789abcdef0123456789abcdef0123456789abcdef"
    private fun id(n: Int) = SongId("%02x".format(n).repeat(16))
    private fun handle(n: Int) = Handle("%02x".format(n).repeat(16))
    private val sam = Name("Sam", " (2)")

    private val full = Jam(
        strip = "In a Jam · 4 people here",
        line = Line.STEADY,
        steering = true,
        rule = "You can choose what plays.",
        me = Name("Ash"),
        people = listOf(Person.Host, Person.You(Name("Ash")), Person.Guest(sam)),
        song = JamSong(
            id(1), "Title", "Artist", By.Guest(sam), durationMs = 200_000, Position(ms = 61_000, at = 9_000_000_000, runs = true),
            Picture(ByteArray(64 * 64 * 3) { (it % 251).toByte() }),
        ),
        instead = "instead",
        controls = Controls(
            playPause = Can.YES, sounding = true, skip = Can.GREY, back = Can.YES, seek = Can.HIDDEN, shuffle = Can.GREY, shuffleOn = true,
            repeat = Can.YES, repeatIs = Repeat.ONE, clear = Can.HIDDEN, rows = Can.YES, add = Can.GREY, next = Can.HIDDEN,
        ),
        queue = listOf(Row(id(2), "Two", "B", null), Row(id(3), "Three", "C", By.You, Can.YES, going = true)),
        more = 40,
        later = listOf(Row(id(4), "Four", "D", By.Gone, Can.GREY)),
        working = "Skipping…",
        room = "2 of your 5 songs waiting.",
        find = Find("ti", 7, "Searching…", true, Stands.entries.mapIndexed { at, stands -> Found(handle(5 + at), "Found ${5 + at}", "E", stands) }),
        own = Own(8, Looked.OPEN_FIND),
    )
    private val bare = full.copy(song = null, people = emptyList(), queue = emptyList(), later = emptyList(), own = null)

    @Test
    fun everyFieldOfWhatIsShownIsRead() {
        val first = shown.first()
        assertEquals(Stage.DOOR, first.stage)
        assertEquals(Door(link, "Ash", "link wrong", "name wrong", "wrong", link), first.door)
        assertEquals(full, first.jam)
        assertEquals(Ended(End.ENDED, "The Jam has ended.", again = true, browser = link), first.ended)
        assertEquals(Message(9, "Added: Title"), first.message)
        assertEquals(Shown(), shown[1])
    }

    @Test
    fun everyKindIsRead() {
        val rest = shown.drop(2).toMutableList()
        fun next() = rest.removeAt(0)
        for (stage in Stage.entries) assertEquals(Shown(stage), next())
        for (why in End.entries) assertEquals(Shown(Stage.OVER, ended = Ended(why, why.name)), next())
        for (line in Line.entries) assertEquals(Shown(Stage.IN, jam = bare.copy(line = line)), next())
        val hidden = Controls(
            Can.HIDDEN, false, Can.HIDDEN, Can.HIDDEN, Can.HIDDEN, Can.HIDDEN, false, Can.HIDDEN, Repeat.OFF, Can.HIDDEN, Can.HIDDEN, Can.HIDDEN, Can.HIDDEN,
        )
        // Each control by itself: none is read as another.
        val each = listOf(
            hidden.copy(playPause = Can.YES), hidden.copy(skip = Can.YES), hidden.copy(back = Can.YES), hidden.copy(seek = Can.YES), hidden.copy(shuffle = Can.YES),
            hidden.copy(repeat = Can.YES), hidden.copy(clear = Can.YES), hidden.copy(rows = Can.YES), hidden.copy(add = Can.YES), hidden.copy(next = Can.YES),
        )
        each.forEachIndexed { at, controls -> assertEquals("control $at", bare.copy(controls = controls.copy(repeatIs = at % 3)), next().jam) }
        for (looked in Looked.entries) assertEquals(bare.copy(own = Own(1, looked)), next().jam)
        assertTrue("all of them", rest.isEmpty())
    }

    @Test
    fun everyPressIsWrittenAsCoreTakesIt() {
        val presses = listOf(
            Press.Join(link, "Ash"), Press.Leave, Press.Dismiss, Press.Play, Press.Pause, Press.Skip, Press.Back, Press.Seek(id(1), 61_000), Press.Shuffle(true),
            Press.Repeat(Repeat.OFF), Press.Repeat(Repeat.ALL), Press.Repeat(Repeat.ONE), Press.Jump(id(2)), Press.Move(id(3), id(2)), Press.Move(id(3), null), Press.Remove(id(4)),
            Press.TakeBack(id(5)), Press.Clear, Press.Type("ti \"tle\""), Press.Search, Press.SearchAgain, Press.Choose(handle(6)), Press.Add(handle(6), When.LATER),
            Press.Add(handle(6), When.NEXT), Press.Own("Title", "Artist", When.NOW),
        )
        assertEquals(strict.parseToJsonElement(file("presses.json")), strict.encodeToJsonElement(ListSerializer(Press.serializer()), presses))
        // One kind of press more here is one more in the file.
        val kinds = Press.serializer().descriptor.getElementDescriptor(1).elementNames.toSet()
        assertEquals(kinds, strict.parseToJsonElement(file("presses.json")).jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }.toSet())
    }

    @Test
    fun coreHasAWordForEachOfOurs() {
        val words = Core.jamWords()
        for (word in JamWord.entries) assertFalse(word.name, words[word].isBlank())
        assertEquals("You're in as Sam (2).", words.inAs(sam))
        assertEquals("and 40 more after these", words.moreAfter(40))
        // A phone hosts nothing: what is said to somebody who does is no word of its own.
        assertTrue(JamWord.entries.none { it.name == "HOSTING" || it.name == "IN_ONE" })
    }
}
