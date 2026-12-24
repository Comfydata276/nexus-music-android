package org.medianexus.music.ui.jam

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.R
import org.medianexus.music.jam.JamSide
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.Looked
import org.medianexus.music.jam.Stage
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.settings.ListeningDialogFrame
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.theme.Theme

/**
 * What of a Jam stands over whatever page is open: what it has to say, once each; the Join page for a
 * link another app has given; "Find a song", opened once for a song of the person's own that it did not have; and the question before it is
 * left for something played here.
 */
@Composable
internal fun JamAround() {
    val ui = LocalUi.current
    val jams = ui.graph.jams
    val now = jamNow()
    val asking by jams.question.collectAsStateWithLifecycle()
    if (now == null) {
        if (asking != null) LaunchedEffect(asking) { jams.stay() }
        return
    }
    val (link, shown) = now
    val seen = jams.seen(link)
    val offered by jams.offered.collectAsStateWithLifecycle()
    LaunchedEffect(link, offered) {
        offered?.let {
            jams.take(it, link)
            ui.openJam()
        }
    }
    val message = shown.message
    LaunchedEffect(link, message?.n) {
        if (message != null && message.n > seen.message) {
            seen.message = message.n
            ui.toast(message.words)
        }
    }
    val own = shown.jam?.own
    LaunchedEffect(link, own) {
        if (own?.looked == Looked.OPEN_FIND && own.n > seen.own) {
            seen.own = own.n
            ui.openJam()
        }
    }
    LaunchedEffect(link, shown.stage) {
        // How it ended stands on the Jam's page. Somebody on another page reads it there, once.
        val ended = shown.ended
        if (seen.stage == Stage.IN && ended != null && (ui.nowPlaying || ui.navigator.visible.lastOrNull()?.route != Route.Jam)) ui.toast(ended.words)
        seen.stage = shown.stage
    }
    if (asking != null) {
        // (The Jam is over, however: there is nothing left to leave.)
        if (shown.stage != Stage.IN) LaunchedEffect(asking) { jams.stay() }
        else ListeningDialogFrame(link.words[JamWord.LEAVE_QUESTION], close = jams::stay, scrollAll = true, actions = {
            TextButton(link.words[JamWord.STAY], jams::stay)
            TextButton(link.words[JamWord.LEAVE_AND_PLAY], jams::leaveAndPlay, primary = true, maxLines = Int.MAX_VALUE)
        }) {}
    }
}

/**
 * On the sign-in form, with a Jam's link waiting for somebody to sign in ([JamSide.offered]): that it
 * waits, and that nobody needs an account to join. [backLeaves]: Back leads out of the app, to the page
 * the link was pressed on. Nothing of the link itself.
 */
@Composable
internal fun JamWaits(jams: JamSide, backLeaves: Boolean) {
    val offered by jams.offered.collectAsStateWithLifecycle()
    // (What another app shared may hold no Jam's link: that opens the Join page, but no Jam.)
    if (offered?.contains("/jam/") != true) return
    BasicText(
        stringResource(if (backLeaves) R.string.jam_waits_sign_in_or_back else R.string.jam_waits_sign_in),
        style = Theme.type.body.copy(color = Theme.colors.text),
    )
}
