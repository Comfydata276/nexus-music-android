package org.medianexus.music.playback

import android.app.Notification
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.BuildConfig
import org.medianexus.music.graph
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.link.HostUi
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Full [PlaybackService] Robolectric tests for P71 B1 + M1-M3 (hostile orderings a-e, zero audio
 * focus, cached foreground probe, and Android Auto synchronous release & fence).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
@OptIn(UnstableApi::class)
class FollowCardServiceTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication() as App
    private var service: PlaybackService? = null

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

    private fun createService(): PlaybackService =
        Robolectric.buildService(PlaybackService::class.java).create().get().also {
            service = it
            // Stop Graph's real Dispatchers.IO PhoneLink loop so background turns cannot race with manual card.apply().
            app.graph.phoneLink?.shut()
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idle()
        }

    @Before
    fun prep() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
    }

    @After
    fun tearDown() {
        service?.onDestroy()
        service = null
        app.graph.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun playbackServiceTakesNoAudioFocusAndReleasesSynchronouslyOnAndroidAutoConnect() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = createService()
        var started = 0; var entered = 0; var left = 0; var cancelled = 0; var stopped = 0; var isInCalls = 0
        svc.foreground = object : PlaybackService.Foreground {
            var inFg = false
            override fun isIn(): Boolean { isInCalls++; return inFg }
            override fun enter(notification: Notification) { entered++; inFg = true }
            override fun leave() { left++; inFg = false }
            override fun startForHold() { started++ }
            override fun cancelNotification() { cancelled++ }
            override fun stopForHold() { stopped++ }
        }
        val inside = svc.inside()
        val card = svc.followCardForTests()!!
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))

        val epoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        card.apply(stamped(hold = true, epoch = epoch), snap(), hostUi())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(card.ownsFace)
        assertEquals(1, started)
        assertTrue(entered >= 1)
        assertTrue(app.graph.followHolding.value)
        val isInBefore = isInCalls
        assertTrue(app.graph.serviceForeground())
        assertEquals("cached foreground probe makes zero Binder/isIn calls", isInBefore, isInCalls)
        assertNull("must never request audio focus while following", audio.lastAudioFocusRequest)
        assertFalse(inside.exo.playWhenReady)
        assertEquals(Player.STATE_IDLE, inside.exo.playbackState)

        val auto = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            CarPresence.ANDROID_AUTO, 123, 10123, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        inside.callback.onConnect(inside.session, auto)
        assertFalse("follower card released synchronously inside onConnect", card.ownsFace)
        assertFalse(app.graph.followHolding.value)
        assertEquals(1, left)
        assertEquals(1, cancelled)
        assertEquals(1, stopped)
        assertFalse("phone stays quiet when car connects", inside.exo.playWhenReady)
    }

    @Test
    fun orderingAandB_localTakeoverKeepsForegroundContinuousAndFailedStartRestoresOrStandsDown() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = createService()
        var inFg = false; var entered = 0; var left = 0; var stopped = 0
        val fgSamples = mutableListOf<Boolean>()
        svc.foreground = object : PlaybackService.Foreground {
            override fun isIn() = inFg
            override fun enter(notification: Notification) { entered++; inFg = true; fgSamples += true }
            override fun leave() { left++; inFg = false; fgSamples += false }
            override fun startForHold() {}
            override fun cancelNotification() {}
            override fun stopForHold() { stopped++ }
        }
        val card = svc.followCardForTests()!!
        val epoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        card.apply(stamped(hold = true, epoch = epoch), snap(), hostUi())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(card.ownsFace && inFg)
        val enteredOnCard = entered

        // Ordering (a): local play ("here" handover) while exo is still IDLE/empty replaces ID 1001
        // with the temporary local foreground notification; foreground is NEVER dropped (left == 0).
        card.apply(stamped(hold = false, ended = "here", epoch = epoch), snap(), hostUi())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("follower card released", card.ownsFace)
        assertTrue("still foreground with temp local notification", inFg)
        assertTrue("temp local notification replaced ID 1001 in place", entered > enteredOnCard)
        assertEquals("foreground must never leave during handover", 0, left)
        assertEquals(0, stopped)
        assertTrue("every foreground transition stayed true", fgSamples.all { it })

        // Ordering (b1): local start fails/times out while host is STILL playing -> standDown restores card in place.
        card.apply(stamped(hold = true, epoch = epoch), snap(), hostUi())
        val holdMethod = PlaybackService::class.java.getDeclaredMethod("holdForeground", String::class.java, Boolean::class.javaPrimitiveType)
        holdMethod.isAccessible = true
        assertTrue(holdMethod.invoke(svc, "for a list chosen in the app", false) as Boolean)
        assertFalse(card.ownsFace)
        assertTrue(inFg)
        val standDown = PlaybackService::class.java.getDeclaredMethod("standDown")
        standDown.isAccessible = true
        standDown.invoke(svc)
        assertTrue("host still playing: standDown restores follower card in place", card.ownsFace)
        assertTrue("foreground never dropped on restore", inFg)
        assertEquals(0, left)
        assertEquals(0, stopped)

        // Ordering (b2): local start takes face, host goes away meanwhile, then local start fails -> stands down ONCE cleanly.
        assertTrue(holdMethod.invoke(svc, "for a list chosen in the app", false) as Boolean)
        card.apply(stamped(hold = false, ended = "nobody", epoch = epoch), snap(), hostUi())
        assertTrue("pending local start kept foreground when host ended (M2)", inFg)
        assertEquals(0, left)
        standDown.invoke(svc)
        assertFalse(card.ownsFace)
        assertFalse("stood down cleanly when host also gone", inFg)
        assertEquals(1, left)
    }

    @Test
    fun orderingC_holdEntryDuringPendingLocalStartStartsServiceAndSurvivesDeadlineAndUnbind() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = createService()
        var inFg = false; var started = 0; var left = 0; var stopped = 0
        svc.foreground = object : PlaybackService.Foreground {
            override fun isIn() = inFg
            override fun enter(notification: Notification) { inFg = true }
            override fun leave() { left++; inFg = false }
            override fun startForHold() { started++ }
            override fun cancelNotification() {}
            override fun stopForHold() { stopped++ }
        }
        val holdMethod = PlaybackService::class.java.getDeclaredMethod("holdForeground", String::class.java, Boolean::class.javaPrimitiveType)
        holdMethod.isAccessible = true
        val standDown = PlaybackService::class.java.getDeclaredMethod("standDown")
        standDown.isAccessible = true

        assertTrue(holdMethod.invoke(svc, "for a slow list", false) as Boolean)
        assertTrue(inFg)
        assertEquals(0, started)

        val card = svc.followCardForTests()!!
        val epoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        card.apply(stamped(hold = true, epoch = epoch), snap(), hostUi())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(card.ownsFace)
        assertEquals("hold entry must start service on its own refcount", 1, started)

        standDown.invoke(svc)
        assertTrue("card still owns face after earlier local standDown", card.ownsFace)
        assertTrue("service still foreground", inFg)
        assertEquals(0, left)
        assertEquals(0, stopped)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun orderingDandE_carConnectSignOutOfflineAndTaskRemovalFenceStaleDecisions() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = createService()
        var inFg = false
        svc.foreground = object : PlaybackService.Foreground {
            override fun isIn() = inFg
            override fun enter(notification: Notification) { inFg = true }
            override fun leave() { inFg = false }
            override fun startForHold() {}
            override fun cancelNotification() {}
            override fun stopForHold() {}
        }
        val inside = svc.inside()
        val card = svc.followCardForTests()!!
        app.graph.car.answered(CarPresence.NOT_CONNECTED)
        val readsBefore = app.graph.car.answerReads
        val staleEpoch = app.graph.followFence.sample(false, readsBefore)
        card.apply(stamped(hold = true, epoch = staleEpoch), snap(), hostUi())
        assertTrue(card.ownsFace)

        // Ordering (d): Android Auto connects while CarPresence still holds cached NOT_CONNECTED.
        val auto = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            CarPresence.ANDROID_AUTO, 200, 10200, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        inside.callback.onConnect(inside.session, auto)
        assertFalse(card.ownsFace)
        card.apply(stamped(hold = true, epoch = staleEpoch), snap(title = "Harbour Road", id = "s2"), hostUi())
        assertFalse("collector re-applying stale held decision must not recreate card", card.ownsFace)
        val cachedEpoch = app.graph.followFence.sample(false, readsBefore)
        card.apply(stamped(hold = true, epoch = cachedEpoch), snap(), hostUi())
        assertFalse("cached disconnected at car connect must not recreate card", card.ownsFace)
        app.graph.car.answered(CarPresence.PROJECTION)
        app.graph.car.answered(CarPresence.NOT_CONNECTED)
        card.apply(stamped(hold = true, epoch = staleEpoch), snap(), hostUi())
        assertFalse("old epoch still blocked after car disconnect", card.ownsFace)
        val freshEpoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        card.apply(stamped(hold = true, epoch = freshEpoch), snap(), hostUi())
        assertTrue("fresh decision after current disconnected reading may hold", card.ownsFace)

        // Ordering (e): task removal fences in-flight and new turns until app reopens.
        val beforeSwipeEpoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        app.graph.followFence.taskRemoved()
        card.apply(stamped(hold = true, epoch = beforeSwipeEpoch), snap(), hostUi())
        assertFalse("stale held decision rejected after task removal", card.ownsFace)
        val duringLeaveEpoch = app.graph.followFence.sample(false, app.graph.car.answerReads)
        card.apply(stamped(hold = true, epoch = duringLeaveEpoch), snap(), hostUi())
        assertFalse("new turn during leaveNow blocked after task removal", card.ownsFace)
        app.graph.followFence.appOpened()

        // Ordering (e): real PhoneLink with in-flight held turn cut by sign-out and Offline.
        val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(scheduler))
        var online = true
        val fence = FollowFence()
        var cutDuringTurn: (() -> Unit)? = null
        val link = PhoneLink(
            testScope, { online }, {}, { emptyMap() },
            dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scheduler),
            nativeTurn = { _, _ ->
                cutDuringTurn?.let { cutDuringTurn = null; it() }
                buildJsonObject {
                    put("effects", kotlinx.serialization.json.JsonArray(emptyList()))
                    put("snapshot", buildJsonObject { put("card", cardJson(hold = true)) })
                }
            },
            oneHost = true,
            followFence = fence,
        )
        try {
            link.open(1L, {}, {}, report = {})
            cutDuringTurn = { link.retireAccount(sameAccount = false, next = null) }
            link.wake(); scheduler.runCurrent()
            assertNull("in-flight held decision suppressed on sign-out", link.card.value)

            link.accountIs("wren")
            cutDuringTurn = { online = false; link.wantedChanged() }
            link.wake(); scheduler.runCurrent()
            assertNull("in-flight held decision suppressed on Offline", link.card.value)
        } finally {
            link.shut()
            testScope.cancel()
        }
    }
}
