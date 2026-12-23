package org.medianexus.music.jam

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The app's side of a Jam somebody joins: the one way the screens and the player reach it. With no
 * [link] there is nothing of a Jam anywhere in the app: no row, no page, no player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JamSide(val link: StateFlow<JamLink?> = MutableStateFlow(null)) {
    /** The Jam this person is in now, through a lost line too: the player and the queue on the
     *  screens are its, and so is every press on them. */
    val joined: JamLink? get() = link.value?.takeIf { it.shown.value.stage == Stage.IN }

    /** Whether there is one, as it changes. */
    val inJam: Flow<Boolean> = stages { it == Stage.IN }

    /** In one or on the way into one: a place somebody would lose if the app were stopped now. */
    val placeHeld: Boolean get() = holdsAPlace(link.value?.shown?.value?.stage)
    val placeHolds: Flow<Boolean> = stages(::holdsAPlace)

    private fun holdsAPlace(stage: Stage?) = stage == Stage.IN || stage == Stage.JOINING

    private fun stages(fits: (Stage?) -> Boolean): Flow<Boolean> =
        link.flatMapLatest { it?.shown ?: flowOf(null) }.map { fits(it?.stage) }.distinctUntilChanged()

    fun press(press: Press) {
        link.value?.press(press)
    }

    /** Out of it, or no longer joining it, where there is one to be out of. */
    fun leave() {
        if (placeHeld) press(Press.Leave)
    }

    private val asking = MutableStateFlow<(() -> Unit)?>(null)
    /** What waits on "Leave the Jam and play here?": what to play here if so. */
    val question: StateFlow<(() -> Unit)?> = asking

    fun askToLeave(play: () -> Unit) {
        asking.value = play
    }

    fun stay() {
        asking.value = null
    }

    /** "Leave and play": out of the Jam first, then this phone's own player. */
    fun leaveAndPlay() {
        val play = asking.value ?: return
        asking.value = null
        if (joined != null) press(Press.Leave)
        play()
    }

    private val given = MutableStateFlow<String?>(null)
    /** What stands ready for the box "Jam link", from another app: until a page has taken it, and
     *  with nobody signed in until somebody is. In memory only. */
    val offered: StateFlow<String?> = given

    fun offer(text: String) {
        given.value = text
    }

    /** The Jam's page is about to open for [text]. With a Jam on, or a join under way, the box is
     *  left as it is: one tap elsewhere does not cost anybody their place. */
    fun take(text: String, link: JamLink) {
        if (!given.compareAndSet(text, null) || placeHeld) return
        seen(link).linkBox.setTextAndPlaceCursorAtEnd(text)
    }

    private var beside: Pair<JamLink, JamSeen>? = null

    /** What this phone has already done of that machine's, for as long as the machine lives. (Main
     *  thread only.) */
    fun seen(link: JamLink): JamSeen =
        beside?.takeIf { it.first === link }?.second ?: JamSeen(link.shown.value.door).also { beside = link to it }
}

/**
 * Kept beside the machine and never in a page, which is made anew each time it is opened: the last
 * of its rising numbers acted on, and what is typed on the join page. In memory only: a Jam's link
 * and a name are not handed to Android to keep.
 */
class JamSeen(door: Door) {
    /** [Find.set], [Own.n] and [Message.n]. */
    var find = 0L
    var own = 0L
    var message = 0L
    /** The stage last seen here: how a Jam ended is said once to somebody on another page. */
    var stage: Stage? = null

    val linkBox = TextFieldState(door.link)
    val nameBox = TextFieldState(door.name)
}
