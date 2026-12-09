package org.medianexus.music.playback

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.LiveUse
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.link.HostUi
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * Lightweight Robolectric tests (no App/Graph startup) for [FollowCard], [OwnButtons],
 * [LiveUse], M4 refusal clearing (ordering f), session-release throw during handover (ordering g),
 * and the 2-minute line-down wake.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FollowCardTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())

    private class FakeHost(private val app: Application) : FollowCard.Host {
        var throwOnEnter: RuntimeException? = null
        var entered = 0
        var started = 0
        var left = 0
        var handedToMedia3 = 0
        var holdingChanges = mutableListOf<Boolean>()
        var refused = mutableListOf<RuntimeException>()
        var forwardedKeys = mutableListOf<Intent>()
        var presses = mutableListOf<Pair<JsonElement, PlayerAim.Host>>()
        var lastNotification: Notification? = null
        var busy = false
        var allowHold: (Long) -> Boolean = { true }

        override fun openApp(): PendingIntent = PendingIntent.getActivity(app, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        override fun artworkId() = "0123456789abcdef0123456789abcdef"
        override fun sendPress(press: JsonElement, aim: PlayerAim.Host) { presses += press to aim }
        override fun forwardMediaKey(intent: Intent) { forwardedKeys += intent }
        override fun allowCaller(controller: MediaSession.ControllerInfo) = true
        override fun enterForeground(notification: Notification, starting: Boolean) {
            throwOnEnter?.let { throw it }
            if (starting) started++
            entered++; lastNotification = notification
        }
        override fun leaveForeground() { left++ }
        override fun handToMedia3() { handedToMedia3++ }
        override fun localBusy() = busy
        override fun allowsHold(epoch: Long) = allowHold(epoch)
        override fun onHoldingChanged(holding: Boolean) { holdingChanges += holding }
        override fun onRefused(error: RuntimeException) { refused += error }
    }

    private fun stamped(hold: Boolean, controls: Boolean = true, line: String? = null, ended: String? = null, epoch: Long = 0L) =
        StampedCard(epoch, cardJson(hold, controls, line, ended))

    private fun cardJson(hold: Boolean, controls: Boolean = true, line: String? = null, ended: String? = null): JsonObject =
        buildJsonObject {
            put("face", if (hold) "host" else "own")
            put("hold", hold)
            put("may_begin", true)
            put("controls", controls)
            line?.let { put("line", it) }
            ended?.let { put("ended", it) }
        }

    private fun hostUi(name: String = "Porch") = HostUi(
        shown = HostUi.Shown.THERE, hostName = name, line = "Playing on $name",
        transportDevice = JsonPrimitive(2L),
    )

    private fun snap(title: String = "North Arcade", artist: String = "Fable", playing: Boolean = true, id: String = "s1", entry: Long = 1L): PhoneLink.Snapshot =
        PhoneLink.Snapshot(
            buildJsonObject {
                put("remote", buildJsonObject {
                    put("handle", 7L)
                    put("position_ms", 12_000L)
                    put("view", buildJsonObject {
                        put("against", buildJsonObject {
                            put("queue_number", entry)
                            put("at", buildJsonObject { put("generation", 3L) })
                        })
                        put("player", buildJsonObject {
                            put("playing", playing)
                            put("full", buildJsonObject {
                                put("now", buildJsonObject {
                                    put("id", id); put("title", title); put("artist", artist); put("album", "Long Hours"); put("duration", 180)
                                })
                                put("queue", kotlinx.serialization.json.JsonArray(emptyList()))
                            })
                        })
                    })
                })
            },
        )

    @Test
    fun orderingG_exceptionDuringEnterOrReleaseNeverLeavesOwnsFaceTrueAndCompletesHandover() {
        val host = FakeHost(app)
        var built = 0; var released = 0
        val card = FollowCard(
            app, main, host,
            buildSession = { p, cb -> built++; MediaSession.Builder(app, p).setId("test-ex-$built").setPeriodicPositionUpdateEnabled(false).setCallback(cb).build() },
            releaseSession = { s -> released++; s.release() },
        )
        host.throwOnEnter = IllegalStateException("ForegroundServiceStartNotAllowedException")
        card.apply(stamped(hold = true), snap(), hostUi())
        assertFalse("ownsFace rolled back on enter throw", card.ownsFace)
        assertEquals(1, host.refused.size)
        assertEquals(1, released)
        assertEquals(false, host.holdingChanges.last())

        host.throwOnEnter = null
        var throwOnRelease = true
        val card2 = FollowCard(
            app, main, host,
            buildSession = { p, cb -> built++; MediaSession.Builder(app, p).setId("test-ex2-$built").setPeriodicPositionUpdateEnabled(false).setCallback(cb).build() },
            releaseSession = { s ->
                s.release()
                if (throwOnRelease) throw RuntimeException("release boom")
            },
        )
        // Non-local exit throw: gate clears AND leaveForeground still runs.
        card2.apply(stamped(hold = true), snap(), hostUi())
        val leftBefore = host.left
        runCatching { card2.exit(keepForeground = false) }
        assertFalse("ownsFace cleared even if releaseSession threw", card2.ownsFace)
        assertEquals("leaveForeground still ran on release throw", leftBefore + 1, host.left)
        assertEquals(false, host.holdingChanges.last())

        // Ordering (g) M1 handover throw: gate clears AND handToMedia3 still runs, and retired release throw does not leak.
        card2.apply(stamped(hold = true), snap(), hostUi())
        val handedBefore = host.handedToMedia3
        runCatching { card2.exit(keepForeground = true) }
        assertFalse("ownsFace cleared on handover", card2.ownsFace)
        assertEquals("handToMedia3 still ran on handover", handedBefore + 1, host.handedToMedia3)
        assertEquals("leaveForeground NOT called on handover", leftBefore + 1, host.left)
        assertTrue("retired release throws as injected", runCatching { card2.releaseRetired() }.isFailure)
        assertFalse("ownsFace stays cleared after retired release throw", card2.ownsFace)
        throwOnRelease = false
    }

    @Test
    fun holdOffTouchesNothingAndEveryEndingTearsForegroundDown() {
        val host = FakeHost(app)
        var sessionsBuilt = 0
        val card = FollowCard(
            app, main, host,
            buildSession = { p, cb -> sessionsBuilt++; MediaSession.Builder(app, p).setId("test-end-$sessionsBuilt").setPeriodicPositionUpdateEnabled(false).setCallback(cb).build() },
        )
        card.apply(stamped(hold = false), snap(), hostUi())
        assertFalse(card.ownsFace)
        assertEquals(0, sessionsBuilt)
        assertEquals(0, host.entered)
        assertEquals(0, host.left)
        assertEquals(0, host.handedToMedia3)

        for (why in listOf("nobody", "car", "let_go", "signed_out", "line_down", "refused")) {
            val leftBefore = host.left
            card.apply(stamped(hold = true), snap(), hostUi())
            assertTrue(why, card.ownsFace)
            card.apply(stamped(hold = false, ended = why), snap(), hostUi())
            assertFalse(why, card.ownsFace)
            assertEquals("ending '$why' must tear foreground down", leftBefore + 1, host.left)
        }

        val leftBefore = host.left
        val handedBefore = host.handedToMedia3
        card.apply(stamped(hold = true), snap(), hostUi())
        card.apply(stamped(hold = false, ended = "here"), snap(), hostUi())
        assertFalse(card.ownsFace)
        assertEquals("here must not drop foreground", leftBefore, host.left)
        assertEquals(handedBefore + 1, host.handedToMedia3)
    }

    @Test
    fun ownButtonsSuppressesLateCoverCallbackWhileHolding() {
        var held = true
        var delivered = 0
        var capturedCb: MediaNotification.Provider.Callback? = null
        val inner = object : MediaNotification.Provider {
            override fun createNotification(
                mediaSession: MediaSession, mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory, onNotificationChangedCallback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                capturedCb = onNotificationChangedCallback
                return MediaNotification(1001, Notification())
            }
            override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle) = false
            override fun getNotificationChannelInfo() = MediaNotification.Provider.NotificationChannelInfo("default_channel_id", "Playback")
        }
        val own = OwnButtons(inner, OwnMark(), press = {}, note = {}, suppressUpdates = { held })
        val dummySession = MediaSession.Builder(app, HostPlayer(Looper.getMainLooper()) { _, _ -> })
            .setId("test-ownbuttons").setPeriodicPositionUpdateEnabled(false).build()
        try {
            val af = object : MediaNotification.ActionFactory {
                override fun createMediaAction(s: MediaSession, icon: androidx.core.graphics.drawable.IconCompat, title: CharSequence, command: Int) = error("unused")
                override fun createCustomAction(s: MediaSession, icon: androidx.core.graphics.drawable.IconCompat, title: CharSequence, customAction: String, extras: Bundle) = error("unused")
                override fun createCustomActionFromCustomCommandButton(s: MediaSession, b: CommandButton) = error("unused")
                override fun createMediaActionPendingIntent(s: MediaSession, command: Int) = error("unused")
                override fun createNotificationDismissalIntent(s: MediaSession) = error("unused")
            }
            own.createNotification(dummySession, ImmutableList.of(), af) { delivered++ }
            capturedCb?.onNotificationChanged(MediaNotification(1001, Notification()))
            assertEquals("late cover callback blocked while holding", 0, delivered)
            held = false
            capturedCb?.onNotificationChanged(MediaNotification(1001, Notification()))
            assertEquals("callback passes once hold ends", 1, delivered)
        } finally {
            dummySession.release()
        }
    }

    @Test
    fun callerFilterRefusesBluetoothAndCarAndAllowsSystemUiAndWatch() {
        assertFalse(FollowCard.isCallerAllowed("com.android.bluetooth", 1002, listOf("com.android.bluetooth"), isTrusted = true, knownHost = false, userAllowed = false))
        assertFalse(FollowCard.isCallerAllowed("com.google.android.bluetooth", 1002, listOf("com.google.android.bluetooth"), isTrusted = true, knownHost = false, userAllowed = false))
        assertFalse(FollowCard.isCallerAllowed(CarPresence.ANDROID_AUTO, 10100, listOf(CarPresence.ANDROID_AUTO), isTrusted = true, knownHost = true, userAllowed = false))
        assertFalse(FollowCard.isCallerAllowed("com.example.spoof", 1002, listOf("com.android.bluetooth"), isTrusted = true, knownHost = false, userAllowed = false))
        assertFalse(FollowCard.isCallerAllowed("com.example.random", 10200, listOf("com.example.random"), isTrusted = false, knownHost = false, userAllowed = false))

        assertTrue(FollowCard.isCallerAllowed(app.packageName, Process.myUid(), listOf(app.packageName), isTrusted = false, knownHost = false, userAllowed = false))
        assertTrue(FollowCard.isCallerAllowed("com.android.systemui", 1000, listOf("com.android.systemui"), isTrusted = true, knownHost = false, userAllowed = false))
        assertTrue(FollowCard.isCallerAllowed("com.google.android.wearable.app", 10150, listOf("com.google.android.wearable.app"), isTrusted = false, knownHost = true, userAllowed = false))
        assertTrue(FollowCard.isCallerAllowed("com.samsung.android.waterplugin", 10160, listOf("com.samsung.android.waterplugin"), isTrusted = false, knownHost = false, userAllowed = true))
    }

    @Test
    fun orderingF_refusalWordsClearBeforeNewSongFaceAndSameTurnRefusalDoesNotBleed() {
        val host = FakeHost(app)
        var capturedCb: MediaSession.Callback? = null
        val card = FollowCard(
            app, main, host,
            buildSession = { p, cb ->
                capturedCb = cb
                MediaSession.Builder(app, p).setId("test-refusal").setPeriodicPositionUpdateEnabled(false).setCallback(cb).build()
            },
        )
        card.apply(stamped(hold = true), snap(title = "North Arcade", id = "s1", entry = 1L), hostUi())
        assertEquals("Fable · On Porch", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))
        card.showRefusal("Next wasn't sent to Porch.", forSong = "s1")
        assertEquals("Next wasn't sent to Porch.", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))
        shadowOf(Looper.getMainLooper()).idleFor(FollowCard.REFUSAL_MS, TimeUnit.MILLISECONDS)
        assertEquals("Fable · On Porch", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))

        // M4 / Ordering (f): song change clears refusal BEFORE building the new song's face.
        card.showRefusal("Next wasn't sent to Porch.", forSong = "s1")
        assertEquals("Next wasn't sent to Porch.", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))
        card.apply(stamped(hold = true), snap(title = "Harbour Road", id = "s2", entry = 2L), hostUi())
        assertEquals("Harbour Road", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("new song must never carry old refusal", "Fable · On Porch", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))

        // Ordering (f): refusal arriving in the same turn for the previous song does not bleed onto the new song.
        card.showRefusal("Stale refusal for s1", forSong = "s1")
        assertEquals("Fable · On Porch", host.lastNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT))

        // Stray media key on follower session forwards to main session, never HostPlayer.
        val keyIntent = Intent(Intent.ACTION_MEDIA_BUTTON)
        val dummyController = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.android.bluetooth", 1, 1002, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        val dummySession = MediaSession.Builder(app, HostPlayer(Looper.getMainLooper()) { _, _ -> })
            .setId("test-key-dummy").setPeriodicPositionUpdateEnabled(false).build()
        try {
            assertTrue(capturedCb!!.onMediaButtonEvent(dummySession, dummyController, keyIntent))
            assertEquals(1, host.forwardedKeys.size)
            assertTrue(host.presses.isEmpty())
        } finally {
            dummySession.release()
            card.exit(keepForeground = false)
        }
    }

    @Test
    fun liveUseEligibleIncludesHoldingAndDefersPausedDeadline() {
        val held = LiveUse(foreground = false, playing = false, steering = true, quietSince = 1_000L, oneHost = true, holding = true)
        assertTrue(held.eligible)
        assertNull(held.pausedDeadline)
        val released = held.copy(holding = false)
        assertFalse(released.eligible)
        assertEquals(31_000L, released.pausedDeadline)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun lineDownTwoMinuteWakeEndsCardAndStopsServiceOnTimeWithNoOtherWake() {
        val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(scheduler))
        val host = FakeHost(app)
        var nowMs = 1_000L
        var visible = true
        var lineDown = false
        val card = FollowCard(
            app, main, host,
            buildSession = { p, cb -> MediaSession.Builder(app, p).setId("test-2min").setPeriodicPositionUpdateEnabled(false).setCallback(cb).build() },
        )
        val downAt = 2_000L
        val endsAt = downAt + 120_000L
        val link = PhoneLink(
            testScope, { true }, {}, { emptyMap() },
            clock = { nowMs }, dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scheduler),
            nativeTurn = { _, _ ->
                val held = !lineDown || nowMs < endsAt
                val ended = if (lineDown && nowMs >= endsAt) "line_down" else null
                val nextWake = if (lineDown && held) endsAt else null
                buildJsonObject {
                    put("effects", kotlinx.serialization.json.JsonArray(emptyList()))
                    put("snapshot", buildJsonObject {
                        put("card", cardJson(hold = held, controls = !lineDown, line = if (lineDown && held) "reconnecting" else null, ended = ended))
                    })
                    nextWake?.let { put("next_ms", it) }
                }
            },
            oneHost = true,
            follow = { org.medianexus.music.nexus.FollowFacts(visible, visible, host.entered > host.left) },
        )
        try {
            link.open(1L, {}, {}, report = {})
            link.wake(); scheduler.runCurrent()
            card.apply(link.card.value, snap(), hostUi())
            assertTrue(card.ownsFace)

            nowMs = downAt; visible = false; lineDown = true
            link.wake(); scheduler.runCurrent()
            card.apply(link.card.value, snap(), hostUi())
            assertTrue("still held while reconnecting", card.ownsFace)

            nowMs = downAt + 119_000L
            scheduler.advanceTimeBy(119_000L); scheduler.runCurrent()
            card.apply(link.card.value, snap(), hostUi())
            assertTrue("still held at 1:59", card.ownsFace)
            assertEquals(0, host.left)

            nowMs = downAt + 120_500L
            scheduler.advanceTimeBy(1_500L); scheduler.runCurrent()
            card.apply(link.card.value, snap(), hostUi())
            assertFalse("card ended on time at 2:00", card.ownsFace)
            assertEquals("service left foreground and stopped", 1, host.left)
        } finally {
            card.exit(keepForeground = false)
            link.shut()
            testScope.cancel()
        }
    }
}
