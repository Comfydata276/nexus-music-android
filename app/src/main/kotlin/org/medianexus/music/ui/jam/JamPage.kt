package org.medianexus.music.ui.jam

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.R
import org.medianexus.music.jam.Can
import org.medianexus.music.jam.Find
import org.medianexus.music.jam.Found
import org.medianexus.music.jam.Jam
import org.medianexus.music.jam.JamLink
import org.medianexus.music.jam.JamSeen
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.Person
import org.medianexus.music.jam.Press
import org.medianexus.music.jam.Stage
import org.medianexus.music.jam.Stands
import org.medianexus.music.jam.When
import org.medianexus.music.ui.menu.Entry
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.NoticeBar
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

/**
 * The one page of a Jam somebody else hosts: joining it, being in it, and how it ended. Leaving the
 * page never leaves the Jam; only Leave does.
 */
@Composable
internal fun JamPage() {
    val ui = LocalUi.current
    val now = jamNow()
    if (now == null) {
        // Nothing to join (a history from a build that had it): back to where it was opened.
        LaunchedEffect(Unit) { if (ui.navigator.canGoBack) ui.navigator.back() }
        return
    }
    val jam = now.shown.jam
    if (now.shown.stage == Stage.IN && jam != null) JoinedPage(now.link, jam, ui.graph.jams.seen(now.link))
    else JoinPage(now, ui.graph.jams.seen(now.link))
}

/** So short that a button at the foot would take the room of what is typed: on its side, or with the
 *  keyboard up. The button is in the title bar then. */
private val SHORT = 360.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JoinPage(now: JamNow, seen: JamSeen) {
    val ui = LocalUi.current
    val link = now.link
    val words = link.words
    val door = now.shown.door
    val joining = now.shown.stage == Stage.JOINING
    val colors = Theme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val settings by ui.graph.settings.state.collectAsStateWithLifecycle()
    var offlineSaid by remember { mutableStateOf(false) }
    // (What was typed stays beside the machine; an empty box takes what the door has.)
    val (linkBox, nameBox) = remember(link) {
        if (seen.linkBox.text.isEmpty()) seen.linkBox.setTextAndPlaceCursorAtEnd(door.link)
        if (seen.nameBox.text.isEmpty()) seen.nameBox.setTextAndPlaceCursorAtEnd(door.name)
        seen.linkBox to seen.nameBox
    }
    fun join(at: String, name: String) {
        keyboard?.hide()
        // The app's own refusal: nothing is pressed.
        offlineSaid = settings.offline
        if (offlineSaid) return
        link.press(Press.Join(at, name))
    }
    // Back while joining, the arrow's or the phone's, is Cancel; it does not leave the page.
    BackHandler(enabled = joining) { link.press(Press.Leave) }
    val action: @Composable () -> Unit = {
        if (joining) TextButton(words[JamWord.CANCEL], { link.press(Press.Leave) })
        TextButton(
            words[if (joining) JamWord.JOINING else JamWord.JOIN],
            { join(linkBox.text.toString(), nameBox.text.toString()) }, primary = true, enabled = !joining,
        )
    }
    val wrong = if (offlineSaid && settings.offline) words[JamWord.OFFLINE] else door.wrong
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < SHORT
        Column(Modifier.fillMaxSize()) {
            TitleBar(words[JamWord.JOIN_A_JAM], onBack = { if (joining) link.press(Press.Leave) else ui.navigator.backPressed() }) {
                if (short) Row(Modifier.padding(end = barEnd), horizontalArrangement = Arrangement.spacedBy(8.dp)) { action() }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                now.shown.ended?.let { ended ->
                    // How the last one ended, until it is pressed away or Join is pressed again.
                    NoticeBar(ended.words, onDismiss = { link.press(Press.Dismiss) }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (ended.again || ended.browser != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (ended.again) TextButton(words[JamWord.JOIN_AGAIN], { join(door.link, door.name) })
                        ended.browser?.let { address -> TextButton(words[JamWord.OPEN_IN_BROWSER], { openInBrowser(context, address) }) }
                    }
                }
                Label(words[JamWord.JAM_LINK])
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field(
                        linkBox, words[JamWord.JAM_LINK], Modifier.weight(1f), enabled = !joining,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    )
                    // (The clipboard is read at this press and at no other time.)
                    TextButton(words[JamWord.PASTE], { pasted(context)?.let(linkBox::setTextAndPlaceCursorAtEnd) }, enabled = !joining)
                }
                Wrong(door.linkWrong)
                Label(words[JamWord.YOUR_NAME])
                Field(
                    nameBox, words[JamWord.YOUR_NAME], enabled = !joining,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                    onKeyboardAction = { join(linkBox.text.toString(), nameBox.text.toString()) },
                )
                if (door.nameWrong != null) Wrong(door.nameWrong) else Note(words[JamWord.NAME_RULE])
                Note(words[JamWord.WHERE_IT_PLAYS])
                Note(words[JamWord.MAY_BE_KEPT])
                if (short) BesideJoin(wrong, door.browser)
            }
            if (!short) Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BesideJoin(wrong, door.browser)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { action() }
            }
        }
    }
    // (The offline refusal goes as offline mode does.)
    LaunchedEffect(settings.offline) { if (!settings.offline) offlineSaid = false }
}

/** What is wrong with neither box, beside Join. */
@Composable
private fun BesideJoin(wrong: String?, browser: String?) {
    val words = jamNow()?.link?.words ?: return
    val context = LocalContext.current
    Wrong(wrong)
    if (browser != null) TextButton(words[JamWord.OPEN_IN_BROWSER], { openInBrowser(context, browser) })
}

@Composable
private fun Label(text: String) = BasicText(text, style = Theme.type.label.copy(color = Theme.colors.text))

@Composable
private fun Note(text: String) = BasicText(text, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))

/** What a title bar leaves at its end, made up to the page's own edge: a button there has one to line up with. */
private val barEnd @Composable get() = Theme.dimens.pagePad - 4.dp

/** What is wrong, scrolled to as it is said: with little room it stands below what is in sight. */
@Composable
private fun Wrong(text: String?) {
    if (text == null) return
    val place = remember { BringIntoViewRequester() }
    // (There is nowhere to go before it has been laid out.)
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(text, placed) { if (placed) place.bringIntoView() }
    BasicText(text, Modifier.bringIntoViewRequester(place).onGloballyPositioned { placed = true }.semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.body.copy(color = Theme.colors.warm))
}

@Composable
private fun JoinedPage(link: JamLink, jam: Jam, seen: JamSeen) {
    val ui = LocalUi.current
    val words = link.words
    val colors = Theme.colors
    var menu by remember { mutableStateOf<Found?>(null) }
    // What a tap on a result is: "Play now" where that may be, else adding it.
    val tap = jam.controls.run { if (next != Can.HIDDEN) next else add }
    Column(Modifier.fillMaxSize()) {
        // Leave is always in sight, with the keyboard up and on its side too.
        TitleBar(words[JamWord.IN_A_JAM], onBack = ui.navigator::backPressed) {
            TextButton(words[JamWord.LEAVE], { link.press(Press.Leave) }, Modifier.padding(end = barEnd))
        }
        // (With the line lost or the host away, who is here and what was found are the last there was.)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "me") {
                Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // (The line's own words where it is not steady: "Reconnecting…".)
                    BasicText(jam.strip, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.label.copy(color = colors.accentBright))
                    BasicText(words.inAs(jam.me), style = Theme.type.body.copy(color = colors.text))
                    BasicText(jam.rule, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.body.copy(color = colors.muted))
                }
            }
            item(key = "find") { FindBox(link, jam.find, jam.working, jam.room, seen) }
            items(jam.find.results.distinctBy { it.handle }, key = { it.handle.hex }) { found ->
                FoundRow(found, link, Modifier.alpha(minOf(jam.faded, tap.look)), onChoose = { link.press(Press.Choose(found.handle)) }, onMenu = { menu = found })
            }
            item(key = "here") {
                BasicText(
                    words[JamWord.HERE_NOW],
                    Modifier.padding(horizontal = Theme.dimens.pagePad).padding(top = 20.dp, bottom = 4.dp).semantics { heading() },
                    style = Theme.type.section.copy(color = colors.text),
                )
            }
            items(jam.people) { person -> PersonRow(person, link, Modifier.alpha(jam.faded)) }
        }
    }
    menu?.let { found ->
        val controls = jam.controls
        JamMenu(found.title, found.artist, onClose = { menu = null }) { choose ->
            if (controls.next != Can.HIDDEN) {
                Entry(R.drawable.ic_play_fill, words[JamWord.PLAY_NOW], dimmed = controls.next == Can.GREY) { choose { link.press(Press.Add(found.handle, When.NOW)) } }
                Entry(R.drawable.ic_list_start, words[JamWord.PLAY_NEXT], dimmed = controls.next == Can.GREY) { choose { link.press(Press.Add(found.handle, When.NEXT)) } }
            }
            Entry(R.drawable.ic_list_end, words[JamWord.ADD_TO_QUEUE], dimmed = controls.add == Can.GREY) { choose { link.press(Press.Add(found.handle, When.LATER)) } }
        }
    }
}

/** "Find a song": the box, and what there is to say of the search. */
@Composable
private fun FindBox(link: JamLink, find: Find, working: String, room: String, seen: JamSeen) {
    val words = link.words
    val keyboard = LocalSoftwareKeyboardController.current
    // The machine's words go into the box as it is made, and after that only when it says so
    // (`set` rises); the last one acted on is kept beside the machine, not here.
    val typed = remember(link) { TextFieldState(find.text).also { seen.find = find.set } }
    // What the box held when it was last the machine's own or already told to it: telling it that
    // again would be a change nobody typed.
    var told by remember(link) { mutableStateOf(find.text) }
    LaunchedEffect(link, find.set) {
        if (find.set != seen.find) {
            seen.find = find.set
            told = find.text
            typed.setTextAndPlaceCursorAtEnd(find.text)
        }
    }
    LaunchedEffect(link) {
        snapshotFlow { typed.text.toString() }.collect { text ->
            if (text != told) {
                told = text
                link.press(Press.Type(text))
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad).padding(top = 16.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(words[JamWord.FIND_A_SONG], Modifier.semantics { heading() }, style = Theme.type.section.copy(color = Theme.colors.text))
        Field(
            typed, words[JamWord.FIND_A_SONG], placeholder = words[JamWord.FIND_HINT],
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { keyboard?.hide(); link.press(Press.Search) },
        )
        WorkingLine(working, otherwise = room)
        if (find.note.isNotEmpty() || find.again) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(find.note, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.body.copy(color = Theme.colors.text))
            if (find.again) TextButton(words[JamWord.TRY_AGAIN], { link.press(Press.SearchAgain) })
        }
    }
}

/** A song the host has. A tap plays it now or adds it, as the Jam has it (`Choose`). */
@Composable
private fun FoundRow(found: Found, link: JamLink, modifier: Modifier, onChoose: () -> Unit, onMenu: () -> Unit) {
    val colors = Theme.colors
    val words = link.words
    val waits = found.stands == Stands.ADDING
    Row(
        modifier.fillMaxWidth().heightIn(min = 60.dp)
            .clickable(enabled = !waits, role = Role.Button, onClick = onChoose)
            .padding(start = Theme.dimens.pagePad, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(found.title, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (found.artist.isNotEmpty()) BasicText(found.artist, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when (found.stands) {
            Stands.READY -> Unit
            Stands.ADDING -> BasicText(words[JamWord.ADDING], style = Theme.type.label.copy(color = colors.muted), maxLines = 1)
            Stands.ADDED -> BasicText(words[JamWord.ADDED], style = Theme.type.label.copy(color = colors.accentBright), maxLines = 1)
        }
        IconButton(R.drawable.ic_ellipsis, stringResource(R.string.more_options_for, found.title), onMenu, iconSize = 20.dp, enabled = !waits)
    }
}

@Composable
private fun PersonRow(person: Person, link: JamLink, modifier: Modifier) {
    val words = link.words
    val style = Theme.type.body.copy(color = Theme.colors.text)
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = Theme.dimens.pagePad),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (person) {
            Person.Host -> {
                Mark(words[JamWord.HOST])
                BasicText(words[JamWord.HOST_DOES], style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
            }
            is Person.You -> {
                NameText(person.name, style, Modifier.weight(1f, fill = false))
                Mark(words[JamWord.YOU])
            }
            is Person.Guest -> NameText(person.name, style)
        }
    }
}

/** A link copied as text or as an address. A copied picture or file is an address too, and no link. */
private fun pasted(context: android.content.Context): String? {
    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return null
    return clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.let { it.text ?: it.uri?.takeIf { uri -> uri.scheme.equals("https", ignoreCase = true) } }?.toString()?.trim()?.takeIf { it.isNotEmpty() }
}

/** The address is the machine's, for a Jam this app cannot join. With no browser, nothing. */
private fun openInBrowser(context: android.content.Context, address: String) {
    runCatching {
        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, address.toUri()).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
