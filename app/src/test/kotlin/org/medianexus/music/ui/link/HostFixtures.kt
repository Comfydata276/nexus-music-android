package org.medianexus.music.ui.link

import kotlinx.serialization.json.JsonPrimitive
import org.medianexus.music.ui.link.HostUi.Row
import org.medianexus.music.ui.link.HostUi.Shown
import org.medianexus.music.ui.link.HostUi.Trouble

/** The states of design D2 3.1, in core's own words (core/src/link/words.rs at C22). */
internal object HostFixtures {
    val laptop = Row(11, "STUDY-LAPTOP", about = "Playing What Lovers Do")
    val pc = Row(12, "Living room PC", about = "Paused on Let You Down")
    val tablet = Row(13, "Tablet", phone = true, update = "Update Nexus Music on Tablet to control it from here")
    val pixel = Row(14, "Pocket Phone", phone = true, about = "Playing Homewrecker")

    /** Another device is the host; stage A: only "This phone" can be tapped. */
    val there = HostUi(
        Shown.THERE, hostName = "STUDY-LAPTOP", line = "Playing on STUDY-LAPTOP", playingOn = laptop,
        thisPhone = Row(HostUi.HERE, "", tappable = true), playOn = listOf(pc), notHere = listOf(tablet),
    )
    val held = there.copy(shown = Shown.HELD, dim = true)
    val phoneHost = there.copy(hostName = "Pocket Phone", hostPhone = true, line = "Playing on Pocket Phone", playingOn = pixel, playOn = listOf(laptop.copy(about = "Nothing playing"), pc))
    val here = HostUi(
        Shown.HERE, thisPhone = Row(HostUi.HERE, "", about = "Playing Let You Down"),
        playOn = listOf(laptop.copy(about = "Nothing playing", tappable = true), pc.copy(tappable = true)), notHere = listOf(tablet),
    )
    val nobody = HostUi(
        Shown.NOBODY, nothingPlaying = "Nothing is playing", playsHere = "Music you start plays on this phone.",
        thisPhone = Row(HostUi.HERE, ""), playOn = listOf(laptop.copy(about = "Paused on What Lovers Do", tappable = true), pc.copy(tappable = true)),
        notHere = listOf(tablet),
    )
    /** PH1: nobody the host, and the music a restarted host (STUDY-LAPTOP, device 2) left here. */
    val left = HostUi(
        Shown.NOBODY, playingOn = laptop.copy(about = "Paused \u00b7 What Lovers Do \u2014 Fable", tappable = true),
        thisPhone = Row(HostUi.HERE, "", tappable = true), playOn = listOf(pc.copy(tappable = true)), takeFrom = JsonPrimitive(2),
    )
    val alone = HostUi(Shown.NOBODY, nothingPlaying = "Nothing is playing", playsHere = "Music you start plays on this phone.")
    val moving = here.copy(moving = 12)

    private fun trouble(words: String, offer: String = "Play on this phone") = Trouble(words, offer, press = "07".repeat(16))
    val notAnswering = there.copy(trouble = trouble("STUDY-LAPTOP isn't answering."))
    val couldNot = there.copy(trouble = trouble("STUDY-LAPTOP couldn't do that."))
    val didNotGet = there.copy(trouble = trouble("STUDY-LAPTOP didn't get that."))
    val cannotStart = phoneHost.copy(trouble = trouble("Pocket Phone can't be started from here."))
    val carNotAnswering = phoneHost.copy(trouble = trouble("Pocket Phone isn't answering.", offer = ""))
    /** "Didn't get that" stays for its press after the screen has gone back to this phone's player. */
    val didNotGetHere = nobody.copy(trouble = trouble("STUDY-LAPTOP didn't get that."))

    const val SERVER_OFF = "Your Nexus server has device linking switched off. Each device plays by itself."
    const val SERVER_OLD = "Your Nexus server needs an update before your devices can be linked. Each device plays by itself."
}
