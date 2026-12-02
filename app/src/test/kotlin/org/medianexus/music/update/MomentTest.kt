package org.medianexus.music.update

import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.update.Moment.Decision
import org.medianexus.music.update.Moment.Why

/** When an update installs (update/Moment.kt), through every combination of what holds it back. */
class MomentTest {
    private fun now(
        ready: Boolean = true, sounding: Boolean = false, car: Boolean = false, downloading: Boolean = false,
        writing: Boolean = false, onScreen: Boolean = false, asked: Boolean = false, mayInstall: Boolean = true,
        permissionAsked: Boolean = true, needsConfirming: Boolean = false, quietForMs: Long? = null, blocked: Boolean = false,
    ) = Moment.Now(ready, sounding, car, downloading, writing, onScreen, asked, mayInstall, permissionAsked, needsConfirming, quietForMs, blocked)

    /** Every one of the 32 combinations of sounding, car, song downloads, writes and on screen,
     *  each by itself and pressed "Update now": an install only when none of the first four
     *  holds; by itself only off screen, by hand only on screen. */
    @Test
    fun every_combination_of_sounding_car_downloads_writes_and_on_screen() {
        for (bits in 0 until 32) {
            val sounding = bits and 1 != 0
            val car = bits and 2 != 0
            val downloading = bits and 4 != 0
            val writing = bits and 8 != 0
            val onScreen = bits and 16 != 0
            for (asked in listOf(false, true)) {
                val decided = Moment.decide(now(sounding = sounding, car = car, downloading = downloading, writing = writing, onScreen = onScreen, asked = asked))
                val expected = when {
                    sounding -> Decision.Wait(Why.SOUNDING)
                    car -> Decision.Wait(Why.IN_CAR)
                    downloading -> Decision.Wait(Why.DOWNLOADING)
                    writing -> Decision.Wait(Why.WRITING)
                    onScreen && asked -> Decision.Install(byHand = true)
                    onScreen -> Decision.Wait(Why.ON_SCREEN)
                    else -> Decision.Install(byHand = false)
                }
                assertEquals("sounding=$sounding car=$car downloading=$downloading writing=$writing onScreen=$onScreen asked=$asked", expected, decided)
            }
        }
    }

    @Test
    fun nothing_ready_is_nothing_to_do_whatever_else_holds() {
        for (onScreen in listOf(false, true)) for (asked in listOf(false, true)) {
            assertEquals(Decision.Wait(Why.NOTHING_READY), Moment.decide(now(ready = false, onScreen = onScreen, asked = asked, mayInstall = false, permissionAsked = false)))
        }
    }

    @Test
    fun a_pause_is_not_the_moment_until_the_music_has_been_quiet_a_minute() {
        assertEquals(Decision.Wait(Why.JUST_STOPPED), Moment.decide(now(quietForMs = 5_000)))
        assertEquals(Decision.Wait(Why.JUST_STOPPED), Moment.decide(now(quietForMs = Moment.QUIET_MS - 1)))
        assertEquals(Decision.Install(byHand = false), Moment.decide(now(quietForMs = Moment.QUIET_MS)))
        // "Update now" does not wait for the quiet.
        assertEquals(Decision.Install(byHand = true), Moment.decide(now(quietForMs = 5_000, onScreen = true, asked = true)))
    }

    @Test
    fun the_permission_is_asked_on_screen_once_by_itself_then_only_by_update_now() {
        // First time, on screen: our question.
        assertEquals(Decision.AskPermission, Moment.decide(now(mayInstall = false, permissionAsked = false, onScreen = true)))
        // Off screen, never: nothing is put over another app or the lock screen.
        assertEquals(Decision.Wait(Why.NO_PERMISSION), Moment.decide(now(mayInstall = false, permissionAsked = false, onScreen = false)))
        // Asked before and refused: nothing nags.
        assertEquals(Decision.Wait(Why.NO_PERMISSION), Moment.decide(now(mayInstall = false, permissionAsked = true, onScreen = true)))
        // "Update now" asks again.
        assertEquals(Decision.AskPermission, Moment.decide(now(mayInstall = false, permissionAsked = true, onScreen = true, asked = true)))
        // Music sounding: not even the question.
        assertEquals(Decision.Wait(Why.SOUNDING), Moment.decide(now(mayInstall = false, permissionAsked = false, onScreen = true, sounding = true)))
    }

    @Test
    fun after_a_failed_or_declined_install_only_update_now_installs() {
        assertEquals(Decision.Wait(Why.DECLINED), Moment.decide(now(blocked = true)))
        assertEquals(Decision.Wait(Why.DECLINED), Moment.decide(now(blocked = true, onScreen = true)))
        assertEquals(Decision.Install(byHand = true), Moment.decide(now(blocked = true, onScreen = true, asked = true)))
    }

    @Test
    fun android_s_confirmation_is_shown_only_while_the_app_is_on_screen() {
        assertEquals(Decision.Confirm, Moment.decide(now(needsConfirming = true, onScreen = true)))
        assertEquals(Decision.Wait(Why.NEEDS_CONFIRMING), Moment.decide(now(needsConfirming = true, onScreen = false)))
        assertEquals(Decision.Wait(Why.IN_CAR), Moment.decide(now(needsConfirming = true, onScreen = true, car = true)))
    }
}
