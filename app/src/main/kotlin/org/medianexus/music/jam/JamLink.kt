package org.medianexus.music.jam

import kotlinx.coroutines.flow.StateFlow

/**
 * Where [Shown] comes from and presses go. Until the machine is joined on (slice P2) a debug
 * build's stand-in is the only one there is (`DebugJam`), and only when the rig asks for it; a
 * release build has none, and so nothing of a Jam to open or to see.
 */
interface JamLink {
    val shown: StateFlow<Shown>
    val words: JamWords
    /** The clock [Position.at] is by. */
    fun now(): Long
    fun press(press: Press)
}

/**
 * Core's words for joining (`nexus/jam/joined/words.rs`, `FIXED`): one table by the names they have
 * there, handed over once. What a screen says beside these comes in [Shown]; no sentence about a Jam
 * is written in the app.
 */
class JamWords(private val table: Map<String, String>) {
    operator fun get(word: JamWord): String = table.getValue(word.name)
    /** "You're in as …" */
    fun inAs(name: Name) = get(JamWord.IN_AS).replace("{}", name.whole)
    /** "and 40 more after these" */
    fun moreAfter(more: Long) = get(JamWord.MORE_AFTER).replace("{}", more.toString())
}

/** The ones a phone shows. (The table also has two for a device that hosts.) */
enum class JamWord {
    JOIN_A_JAM, JAM_LINK, PASTE, YOUR_NAME, NAME_RULE, WHERE_IT_PLAYS, MAY_BE_KEPT, JOIN,
    JOINING, CANCEL, OFFLINE, OPEN_IN_BROWSER, JOIN_AGAIN, IN_A_JAM, IN_AS, LEAVE, HERE_NOW,
    HOST, HOST_DOES, YOU, GONE, PICKED_BY, TAKE_BACK, TAKING_BACK, PLAY_NOW, PLAY_NEXT,
    ADD_TO_QUEUE, REMOVE, CLEAR_QUEUE, CLEAR_QUESTION, CLEAR, QUEUE_EMPTY, MORE_AFTER,
    FIND_A_SONG, FIND_HINT, TRY_AGAIN, ADD, ADDING, ADDED, LEAVE_QUESTION, LEAVE_AND_PLAY,
    STAY, ONE_AT_A_TIME,
}
