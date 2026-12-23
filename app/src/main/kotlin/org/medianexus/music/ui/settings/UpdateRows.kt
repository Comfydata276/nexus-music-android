package org.medianexus.music.ui.settings

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.jam.JamSide
import org.medianexus.music.update.Failure
import org.medianexus.music.update.Moment
import org.medianexus.music.update.Updater
import org.medianexus.music.update.Verdict
import org.medianexus.music.ui.parts.Segmented
import org.medianexus.music.ui.parts.TextButton

/**
 * Settings, About: where the update stands, in plain words, with the one thing to do about it
 * ("Check for updates", "Download now", "Update now"), and "Update channel: Stable | Beta", as
 * Windows has them (update/Updater.kt). Nothing in a build without the updater.
 */
@Composable
internal fun UpdateRows(updater: Updater, jams: JamSide) {
    val view by updater.view.collectAsStateWithLifecycle()
    val installerUnanswered by updater.installerUnanswered.collectAsStateWithLifecycle()
    val status = view.status
    val words = updateWords(view, installerUnanswered, jams)
    SettingRow(stringResource(R.string.updates), words, stacked = true) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (view.sessionHold != null) {
                TextButton(stringResource(R.string.update_now), onClick = updater::updateNow, primary = true)
                TextButton(stringResource(R.string.update_check), onClick = updater::checkNow)
            } else when (status) {
                is Updater.Status.Found -> if (status.waitingFor != Updater.Waiting.NETWORK) {
                    TextButton(stringResource(R.string.update_download_now), onClick = updater::downloadNow, primary = true)
                } else {
                    TextButton(stringResource(R.string.update_check), onClick = updater::checkNow)
                }
                is Updater.Status.Ready -> androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(stringResource(R.string.update_now), onClick = updater::updateNow, primary = true)
                    // What "Update now" does to the app: Android stops it to replace it; from
                    // Android 17 it opens it again by itself, before that he opens it himself.
                    androidx.compose.foundation.text.BasicText(
                        stringResource(if (android.os.Build.VERSION.SDK_INT >= REOPENS_FROM) R.string.update_now_reopens else R.string.update_now_closes),
                        style = org.medianexus.music.ui.theme.Theme.type.rowDetail.copy(color = org.medianexus.music.ui.theme.Theme.colors.muted),
                    )
                }
                is Updater.Status.Idle -> TextButton(stringResource(R.string.update_check), onClick = updater::checkNow)
                Updater.Status.Checking, is Updater.Status.Downloading, is Updater.Status.Installing ->
                    TextButton(stringResource(R.string.update_check), onClick = {}, enabled = false)
            }
        }
    }
    val title = stringResource(R.string.update_channel)
    SettingRow(title, stringResource(R.string.update_channel_detail), stacked = true) {
        Segmented(
            listOf(stringResource(R.string.update_channel_stable), stringResource(R.string.update_channel_beta)),
            selected = if (view.beta) 1 else 0,
            onChoose = { chosen -> if ((chosen == 1) != view.beta) updater.choose(chosen == 1) },
            label = title,
        )
    }
}

/** Where the update stands, as Settings says it: one line for each thing to know. */
@Composable
internal fun updateWords(view: Updater.View, installerUnanswered: Boolean, jams: JamSide): String {
    // A Jam holds an update as music does, and is what there is to leave.
    val inJam by remember(jams) { jams.placeHolds }.collectAsStateWithLifecycle(jams.placeHeld)
    val sounding = if (inJam) R.string.update_held_jam else R.string.update_held_sounding
    val status = view.status
    return buildList {
        add(statusWords(status))
        if (installerUnanswered) add(stringResource(R.string.update_installer_unanswered))
        (view.sessionHold ?: view.heldBy)?.let { add(heldWords(it, sounding)) }
        if (status is Updater.Status.Ready && view.heldBy == null && view.sessionHold == null) {
            add(stringResource(when (status.why) {
                Moment.Why.CAR_UNKNOWN -> R.string.update_held_car_unknown
                Moment.Why.IN_CAR -> R.string.update_held_car
                Moment.Why.SOUNDING -> sounding
                Moment.Why.PEER_PAUSE -> R.string.update_held_peer_pause
                Moment.Why.NO_PERMISSION -> R.string.update_held_permission
                Moment.Why.NEEDS_CONFIRMING -> R.string.update_held_confirm
                Moment.Why.DECLINED -> R.string.update_held_declined
                else -> R.string.update_ready_when
            }))
        }
        view.trouble?.let { add(troubleWords(it)) }
    }.filter { it.isNotEmpty() }.joinToString("\n")
}

/** The first Android that opens an app again after it was updated while on screen (17). */
private const val REOPENS_FROM = 37

@Composable
private fun statusWords(status: Updater.Status): String = when (status) {
    is Updater.Status.Idle -> if (status.upToDateAt > 0) stringResource(R.string.update_latest_at, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(status.upToDateAt))) else ""
    Updater.Status.Checking -> stringResource(R.string.update_checking)
    is Updater.Status.Found -> stringResource(if (status.beta) R.string.update_found_beta else R.string.update_found, status.version.toString()) + "\n" + when (status.waitingFor) {
        Updater.Waiting.WIFI -> stringResource(R.string.update_wait_wifi)
        Updater.Waiting.NETWORK -> stringResource(R.string.update_wait_network)
        Updater.Waiting.REFUSED_BEFORE -> stringResource(R.string.update_wait_refused)
        Updater.Waiting.NOTHING -> ""
    }
    is Updater.Status.Downloading -> stringResource(R.string.update_downloading, status.percent)
    is Updater.Status.Ready -> stringResource(if (status.beta) R.string.update_ready_beta else R.string.update_ready, status.version.toString())
    is Updater.Status.Installing -> stringResource(R.string.update_installing, status.version.toString())
}.trim()

@Composable
private fun heldWords(why: Moment.Why, sounding: Int): String = when (why) {
    Moment.Why.SOUNDING -> stringResource(sounding)
    Moment.Why.PEER_PAUSE -> stringResource(R.string.update_held_peer_pause)
    Moment.Why.IN_CAR -> stringResource(R.string.update_held_car)
    Moment.Why.CAR_UNKNOWN -> stringResource(R.string.update_held_car_unknown)
    Moment.Why.SESSION_HELD -> stringResource(R.string.update_session_held)
    Moment.Why.SESSIONS_UNKNOWN -> stringResource(R.string.update_sessions_unknown)
    Moment.Why.DOWNLOADING -> stringResource(R.string.update_held_downloading)
    Moment.Why.WRITING -> stringResource(R.string.update_held_writing)
    Moment.Why.NO_PERMISSION -> stringResource(R.string.update_held_permission)
    Moment.Why.NEEDS_CONFIRMING -> stringResource(R.string.update_held_confirm)
    Moment.Why.DECLINED -> stringResource(R.string.update_held_declined)
    Moment.Why.NOTHING_READY, Moment.Why.ON_SCREEN, Moment.Why.JUST_STOPPED -> ""
}

@Composable
private fun troubleWords(trouble: Updater.Trouble): String = when (trouble) {
    is Updater.Trouble.Check -> stringResource(R.string.update_failed_check, failureWords(trouble.why, trouble.status))
    is Updater.Trouble.Download -> stringResource(R.string.update_failed_download, failureWords(trouble.why, trouble.status))
    is Updater.Trouble.Refused -> stringResource(R.string.update_failed_refused, refusalWords(trouble.why))
    is Updater.Trouble.Limited -> stringResource(R.string.update_limited, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(trouble.until)))
    is Updater.Trouble.Install -> if (trouble.status == 3) stringResource(R.string.update_failed_cancelled) else stringResource(R.string.update_failed_install, trouble.status)
}

@Composable
private fun failureWords(why: Failure, status: Int): String = when (why) {
    Failure.ADDRESS -> stringResource(R.string.update_why_address)
    Failure.TIMED_OUT -> stringResource(R.string.update_why_timed_out)
    Failure.NETWORK -> stringResource(R.string.update_why_network)
    Failure.STATUS -> stringResource(R.string.update_why_status, status)
    Failure.UNREADABLE -> stringResource(R.string.update_why_unreadable)
    Failure.NO_SPACE -> stringResource(R.string.update_why_no_space)
    Failure.INTERRUPTED -> stringResource(R.string.update_why_interrupted)
    Failure.WRITE -> stringResource(R.string.update_why_write)
    Failure.RATE_LIMITED -> stringResource(R.string.update_why_limited)
}

@Composable
private fun refusalWords(why: Verdict.Refusal): String = stringResource(
    when (why) {
        Verdict.Refusal.ADDRESS -> R.string.update_refused_address
        Verdict.Refusal.SIZE -> R.string.update_refused_size
        Verdict.Refusal.TOO_LARGE -> R.string.update_refused_too_large
        Verdict.Refusal.NO_CHECKSUM -> R.string.update_refused_no_checksum
        Verdict.Refusal.CHECKSUM -> R.string.update_refused_checksum
        Verdict.Refusal.UNREADABLE -> R.string.update_refused_unreadable
        Verdict.Refusal.OTHER_PACKAGE -> R.string.update_refused_other_package
        Verdict.Refusal.SAME_VERSION -> R.string.update_refused_same
        Verdict.Refusal.LOWER_VERSION -> R.string.update_refused_lower
        Verdict.Refusal.NOT_THE_OFFER -> R.string.update_refused_not_offer
        Verdict.Refusal.OTHER_SIGNER -> R.string.update_refused_signer
    },
)

/**
 * What the updater must put to the person, wherever they are in the app (never outside it):
 * its own question about the permission, before Android's screen; or Android's confirmation
 * of an install that needs a tap.
 */
@Composable
fun UpdateQuestions(graph: Graph) {
    val updater = graph.updates ?: return
    val question by updater.questions.collectAsStateWithLifecycle()
    val view by updater.view.collectAsStateWithLifecycle()
    val context = LocalContext.current
    when (val asked = question) {
        null -> {}
        Updater.Question.Permission -> {
            val version = (view.status as? Updater.Status.Ready)?.version?.toString().orEmpty()
            ListeningDialogFrame(
                title = stringResource(R.string.update_permission_title),
                close = updater::questionTaken,
                actions = {
                    TextButton(stringResource(R.string.update_permission_not_now), onClick = updater::questionTaken)
                    TextButton(stringResource(R.string.update_permission_go), primary = true, onClick = {
                        updater.questionTaken()
                        runCatching {
                            context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
                        }
                    })
                },
            ) { ListeningText(stringResource(R.string.update_permission_body, version)) }
        }
        // Android's confirmation: started only with the app resumed and the phone unlocked,
        // and only if the updater, looking at the moment and the channel again as it is
        // handed over, still gives it (review of P41, round 2, M3).
        is Updater.Question.Confirm -> {
            val resumed by graph.resumed.collectAsStateWithLifecycle()
            LaunchedEffect(asked, resumed) {
                if (!resumed) return@LaunchedEffect
                updater.launchConfirmation(asked.session, resumedAndUnlocked = {
                    graph.resumed.value && context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false
                }, launch = {
                    if (org.medianexus.music.update.DebugUpdates.installerFault(context) == "deny-confirmation") {
                        throw android.content.ActivityNotFoundException("Debug confirmation fault")
                    }
                    context.startActivity(it)
                })
            }
        }
    }
}
