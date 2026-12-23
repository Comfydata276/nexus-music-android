package org.medianexus.music.jam

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.MainActivity
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What another app, or any web page, can hand the app of a Jam (T-13): one text for the Join page's
 *  box, and nothing else of whatever is in it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class JamLinkActivityTest {
    private val code = "0123456789abcdef".repeat(3)
    private val link = "https://jam.example.org/jam/$code"

    private fun shared(text: CharSequence?) = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    private fun opened(address: String) = Intent(Intent.ACTION_VIEW, Uri.parse(address))

    @Test
    fun aShareGivesItsTextAndNothingElse() {
        assertEquals(link, JamLinkActivity.read(shared(link)))
        assertEquals("Join in\n$link", JamLinkActivity.read(shared("Join in\n$link")))
        for (none in listOf(
            null, Intent(), shared(null), shared("  "), Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, 7), Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, link),
            Intent(Intent.ACTION_SEND).apply { clipData = ClipData.newPlainText("", link) }, Intent(Intent.ACTION_MAIN).putExtra(Intent.EXTRA_TEXT, link),
        )) assertNull("$none", JamLinkActivity.read(none))
    }

    @Test
    fun theJamPagesButtonGivesTheServerAndThePathAlone() {
        for (address in listOf("nexusmusic://jam.example.org/jam/$code", "nexusmusic://jam.example.org/jam/$code?name=Somebody#more")) {
            assertEquals(link, JamLinkActivity.read(opened(address)))
        }
        assertEquals("https://jam.example.org:8443/jam/$code", JamLinkActivity.read(opened("nexusmusic://jam.example.org:8443/jam/$code")))
        // Somebody before the server's name is no Jam link: core says so.
        assertEquals("https://me@jam.example.org/jam/$code", Core.jamLink(JamLinkActivity.read(opened("nexusmusic://me@jam.example.org/jam/$code"))!!))
        for (other in listOf(link, "content://jam.example.org/jam/$code", "file:///jam/$code")) assertNull(other, JamLinkActivity.read(opened(other)))
    }

    @Test
    fun coreFindsTheOneLinkInWhatWasShared() {
        assertEquals(link, Core.jamLink("Join in\n$link"))
        assertEquals("nothing here", Core.jamLink(" nothing here "))
        assertEquals(2_000, Core.jamLink("a".repeat(100_000)).length)
    }

    @Test
    fun itOpensTheAppAsItsIconDoesWithNothingOfTheLinkInItAndIsGone() {
        val app = RuntimeEnvironment.getApplication()
        for (asked in listOf(shared(link), opened("nexusmusic://jam.example.org/jam/$code"), Intent())) {
            for (again in listOf(false, true)) {
                val activity = Robolectric.buildActivity(JamLinkActivity::class.java, asked).create(if (again) Bundle() else null).get()
                assertTrue(activity.isFinishing)
                val next = shadowOf(activity).nextStartedActivity
                assertEquals(MainActivity::class.java.name, next.component!!.className)
                assertEquals(Intent.ACTION_MAIN, next.action)
                assertEquals(setOf(Intent.CATEGORY_LAUNCHER), next.categories)
                assertNull(next.data)
                assertNull(next.extras)
                assertNull(next.clipData)
            }
        }
        // (This build joins no Jam: it keeps nothing of one.)
        assertNull(app.graph.jams.offered.value)
    }
}
