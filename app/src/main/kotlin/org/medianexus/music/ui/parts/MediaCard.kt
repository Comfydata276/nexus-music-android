package org.medianexus.music.ui.parts

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.medianexus.music.R
import org.medianexus.music.ui.theme.Theme

enum class CardKind { ALBUM, ARTIST, PLAYLIST, MIX, GENRE }

/** An album, artist, playlist, mix or genre, as a card shows it. */
@Immutable
data class CardData(
    val kind: CardKind,
    val id: String,
    val title: String,
    val subtitle: String = "",
    val cover: String = "",
    /** `cover` is a web address, not the music server's (something not in the library). */
    val web: Boolean = false,
    /** A word the line under the name ends with that is never the part cut ("Requested",
     *  "Asking…"): `subtitle` gives way for it, or it takes a line of its own (see [CardLine]). */
    val mark: String = "",
)

/** What a long press on a card opens (its menu: Play, Play next, Add to queue, …), given by the
 *  shell; none elsewhere. */
val LocalCardMenu = androidx.compose.runtime.staticCompositionLocalOf<((CardData) -> Unit)?> { null }

/**
 * An album, artist, playlist or mix in a grid or shelf: the cover, then its name and a line
 * under it. A genre is a tile with its name on it instead. The width comes from `modifier`.
 * With `onPlay`, a play button sits on the cover.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaCard(
    card: CardData,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onPlay: (() -> Unit)? = null,
    /** This is the list that's playing: the play button offers to pause. */
    playing: Boolean = false,
    /** The button on the cover adds (asks for an album that isn't in the library): a plus,
     *  and `playLabel` says what it does. */
    adds: Boolean = false,
    playLabel: String? = null,
) {
    val colors = Theme.colors
    val shape = RoundedCornerShape(Theme.dimens.radius)
    // A long press opens the card's menu (Windows' right-click on a card), where the shell
    // gives one.
    val cardMenu = LocalCardMenu.current
    // (Not for something that isn't in the library, whose picture is a web address, or an
    // unmatched stats card with no id: there is nothing of it to play or queue.)
    val onLongClick = (onLongClick ?: cardMenu?.let { menu -> { menu(card) } }.takeIf { card.kind != CardKind.GENRE && !card.web && card.id.isNotEmpty() })
        .takeIf { onClick != null }
    if (card.kind == CardKind.GENRE) {
        Column(
            modifier
                .heightIn(min = 96.dp)
                .clip(shape)
                .background(colors.raised)
                .border(1.dp, colors.line, shape)
                .then(if (onClick != null) Modifier.whenContentInteractive { combinedClickable(onLongClick = onLongClick, onClick = onClick) } else Modifier)
                .semantics(mergeDescendants = true) { if (onClick != null) role = Role.Button }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                card.title,
                Modifier.padding(bottom = if (card.subtitle.isNotEmpty()) 8.dp else 0.dp),
                style = Theme.type.tile.copy(color = colors.text),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.subtitle.isNotEmpty()) {
                BasicText(
                    card.subtitle,
                    style = Theme.type.caption.copy(color = colors.muted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }
    val round = card.kind == CardKind.ARTIST
    Column(
        modifier
            .clip(shape)
            .then(if (onClick != null) Modifier.whenContentInteractive { combinedClickable(onLongClick = onLongClick, onClick = onClick) } else Modifier)
            .semantics(mergeDescendants = true) { if (onClick != null) role = Role.Button }
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Cover(
                card.cover,
                Modifier.fillMaxSize(),
                if (round) CoverShape.ROUND else CoverShape.CARD,
                when (card.kind) {
                    CardKind.ARTIST -> R.drawable.ic_user_round
                    CardKind.PLAYLIST, CardKind.MIX -> R.drawable.ic_list_music
                    else -> R.drawable.ic_disc_3
                },
                web = card.web,
            )
            if (onPlay != null) {
                PlayButton(
                    playing = playing,
                    onClick = onPlay,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    size = 44.dp,
                    label = playLabel ?: stringResource(if (playing) R.string.pause_named else R.string.play_named, card.title),
                    adds = adds,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        BasicText(card.title, style = Theme.type.cardTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
        CardLine(card.subtitle, card.mark, Theme.type.rowDetail.copy(color = colors.muted))
    }
}

/**
 * The line under a card's name: [lead] (who it's by), cut with "…" if it must be, then [mark], a
 * word that is never cut. The mark sits after the lead ("Ruby Vane • Requested") while there is
 * room beside it for the first few letters of the lead; otherwise it goes on a line of its own
 * under the lead. (So at a narrow tile or the largest type it is the name that gives way, and the
 * word that says what is happening to the album is read whole.)
 */
@Composable
fun CardLine(lead: String, mark: String, style: TextStyle, modifier: Modifier = Modifier) {
    if (mark.isEmpty()) {
        if (lead.isNotEmpty()) BasicText(lead, modifier, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    if (lead.isEmpty()) {
        BasicText(mark, modifier, style = style)
        return
    }
    val tail = " • $mark"
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val room = constraints.maxWidth
        val beside = !constraints.hasBoundedWidth || remember(lead, tail, style, room, measurer) {
            fun width(text: String) = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width
            // Room for the whole lead, or for its first few letters and "…".
            val least = if (lead.length <= LEAST_LEAD) width(lead) else minOf(width(lead), width(lead.take(LEAST_LEAD) + "…"))
            width(tail) + least <= room
        }
        if (beside) {
            Row {
                BasicText(lead, Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicText(tail, style = style, maxLines = 1, softWrap = false)
            }
        } else {
            Column {
                BasicText(lead, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicText(mark, style = style)
            }
        }
    }
}

/** How many letters of the name must show beside the mark before it goes on a line of its own. */
private const val LEAST_LEAD = 4
