package org.medianexus.music.jam

import org.medianexus.music.playback.Repeat

/**
 * The stand-ins the paper of the `Shown` view lists (JAM-C1), 1 to 7, and the pages before and
 * after a Jam: what the tests and the walk paint from until the machine is joined on. Made-up
 * people and songs.
 */
object JamStandIns {
    private const val NOT_ALLOWED = "The host is choosing what plays. You can still add songs."
    private const val STATION = "A station is playing: there is no queue to change."

    /** A picture that can be told the right way up: warm above, cool below, a light corner at the
     *  top left. */
    val picture = Picture(ByteArray(Picture.SIDE * Picture.SIDE * 3).also { dots ->
        for (y in 0 until Picture.SIDE) for (x in 0 until Picture.SIDE) {
            val at = (y * Picture.SIDE + x) * 3
            val (r, g, b) = when {
                x < 16 && y < 16 -> Triple(240, 236, 220)
                y < 32 -> Triple(196, 96 + x, 64)
                else -> Triple(40, 72 + x, 150)
            }
            dots[at] = r.toByte()
            dots[at + 1] = g.toByte()
            dots[at + 2] = b.toByte()
        }
    })

    fun id(n: Int) = SongId(n.toString(16).padStart(32, '0'))
    fun handle(n: Int) = Handle(n.toString(16).padStart(32, 'a'))

    private val sam = Name("Sam", " (2)")
    private val wren = Name("Wren")

    private val steering = Controls(
        playPause = Can.YES, sounding = true, skip = Can.YES, back = Can.YES, seek = Can.YES,
        shuffle = Can.YES, shuffleOn = false, repeat = Can.YES, repeatIs = Repeat.ALL,
        clear = Can.YES, rows = Can.YES, add = Can.YES, next = Can.YES,
    )

    /** 1. Steering on: a song playing, three rows, forty more, one of them a guest's. */
    val on = Jam(
        strip = "In a Jam · 4 people here", line = Line.STEADY, steering = true, rule = "You can choose what plays.",
        me = wren,
        people = listOf(Person.Host, Person.You(wren), Person.Guest(Name("Sam")), Person.Guest(sam)),
        song = JamSong(id(1), "Paper Lanterns", "Harbour Lights", By.Guest(sam), 214_000, Position(ms = 61_000, at = 0, runs = false), picture),
        instead = "", controls = steering,
        queue = listOf(
            Row(id(2), "Slow Signal", "The Long Hours", By.You, takeBack = Can.YES),
            Row(id(3), "North Arcade", "Fable", By.Gone),
            Row(id(4), "Glasshouse", "Marlow Pine", null),
        ),
        more = 40, later = listOf(Row(id(44), "Tin Roof", "Ada Quill", By.Guest(sam))),
        working = "", room = "1 of your 5 songs waiting.",
        find = Find(
            results = listOf(
                Found(handle(1), "Harbour Song", "Harbour Lights"),
                Found(handle(2), "Harbour Road", "Fable", Stands.ADDED),
                Found(handle(3), "Over the Harbour", "Ada Quill", Stands.ADDING),
            ),
        ),
    )

    /** 2. The same with steering off. */
    val offJam = on.copy(
        steering = false, rule = NOT_ALLOWED,
        controls = steering.copy(
            playPause = Can.GREY, skip = Can.GREY, back = Can.GREY, seek = Can.GREY, shuffle = Can.GREY, repeat = Can.GREY,
            clear = Can.HIDDEN, rows = Can.HIDDEN, next = Can.HIDDEN,
        ),
    )

    /** 3. Nothing has played yet: two requests wait. */
    val waiting = on.copy(
        song = null, instead = "Waiting for the first song",
        queue = listOf(on.queue[0], Row(id(5), "First Light", "Fable", By.Guest(sam))), more = 0, later = emptyList(),
        controls = steering.copy(sounding = false, skip = Can.GREY, back = Can.GREY, seek = Can.GREY, shuffle = Can.GREY, repeat = Can.GREY),
    )

    /** 4. A station. */
    val station = on.copy(
        song = null, instead = STATION, queue = emptyList(), more = 0, later = emptyList(),
        controls = steering.copy(
            skip = Can.GREY, back = Can.GREY, seek = Can.HIDDEN, shuffle = Can.GREY, repeat = Can.GREY,
            clear = Can.HIDDEN, rows = Can.HIDDEN, next = Can.HIDDEN,
        ),
    )

    private val nothing = Controls(
        playPause = Can.GREY, sounding = true, skip = Can.GREY, back = Can.GREY, seek = Can.GREY, shuffle = Can.GREY, shuffleOn = false,
        repeat = Can.GREY, repeatIs = Repeat.ALL, clear = Can.GREY, rows = Can.GREY, add = Can.GREY, next = Can.GREY,
    )

    /** 5. The line is lost: the last there was, dimmed. */
    val reconnecting = on.copy(
        strip = "Reconnecting…", line = Line.RECONNECTING, controls = nothing,
        queue = on.queue.map { it.copy(takeBack = if (it.takeBack == Can.YES) Can.GREY else it.takeBack) },
    )

    private val longName = Name("Bartholomew-Maximiliana A", " (2)")
    private val longTitle = "The Very Long and Winding Ballad of the Lighthouse Keeper Who Would Not Come Down, Part Two of Seven (Live at the Pier)"

    /** 6. Long names and titles, a title that runs the other way, no artist, no length. */
    val long = on.copy(
        me = longName,
        people = listOf(Person.Host, Person.You(longName), Person.Guest(sam)),
        song = on.song!!.copy(title = longTitle, artist = "", by = By.Guest(longName), durationMs = 0, picture = null),
        controls = steering.copy(seek = Can.HIDDEN),
        queue = listOf(
            Row(id(2), longTitle, longTitle, By.You, takeBack = Can.YES, going = true),
            Row(id(3), "שיר על הים", "להקת הנמל", By.Guest(longName)),
            Row(id(4), "أغنية المساء", "", null),
        ),
        room = "You have 5 songs waiting, the most at once. Take one back, or wait until one has played.",
        find = Find(results = listOf(Found(handle(1), longTitle, longTitle), Found(handle(2), "שיר על הים", ""))),
    )

    /** 7. Nothing at all waiting. */
    val empty = on.copy(
        queue = emptyList(), more = 0, later = emptyList(), room = "You can have 5 songs waiting at once.",
        controls = steering.copy(clear = Can.HIDDEN), find = Find(),
    )

    /** 8. As many of one's own as may wait, one being taken back, and the rows not to be touched: grey, on a steady line. */
    val full = on.copy(
        controls = steering.copy(clear = Can.GREY, rows = Can.GREY, add = Can.GREY, next = Can.GREY),
        queue = listOf(on.queue[0].copy(takeBack = Can.GREY, going = true)) + on.queue.drop(1),
        room = long.room,
    )

    val door = Shown(door = Door(name = "Wren"))
    val joining = Shown(Stage.JOINING, door = Door(link = "https://jam.example.org/jam/made-up", name = "Wren"))
    /** After Cancel, or having left: the door again, the boxes as they were. */
    val left = Shown(door = joining.door)

    fun inJam(jam: Jam) = Shown(Stage.IN, door = joining.door, jam = jam)

    private val all: Map<String, Shown> = linkedMapOf(
        "steering" to inJam(on), "watching" to inJam(offJam), "waiting" to inJam(waiting),
        "station" to inJam(station), "reconnecting" to inJam(reconnecting), "long" to inJam(long), "empty" to inJam(empty), "full" to inJam(full),
        "door" to door, "joining" to joining,
        "refused" to Shown(door = joining.door.copy(
            linkWrong = "That isn't a Jam link.", nameWrong = "That name can't be used here. Pick another.",
            wrong = "This Jam can't be joined from the app.", browser = "https://jam.example.org/jam/made-up",
        )),
        "ended" to Shown(Stage.OVER, door = joining.door, ended = Ended(End.ENDED, "The Jam has ended.")),
        "gone" to Shown(Stage.OVER, door = joining.door, ended = Ended(End.PLACE_GONE, "Your place in this Jam was let go while you were away. Join again.", again = true)),
        "unreadable" to Shown(Stage.OVER, door = joining.door, ended = Ended(
            End.UNREADABLE, "This Jam needs a newer Nexus Music. You can still join in a browser.", browser = "https://jam.example.org/jam/made-up",
        )),
    )

    val names: Collection<String> get() = all.keys
    fun named(name: String): Shown? = all[name]
    /** 1 to 7 of the paper. */
    val jams: List<Jam> = listOf(on, offJam, waiting, station, reconnecting, long, empty)
}
