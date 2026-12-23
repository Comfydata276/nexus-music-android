package org.medianexus.music.jam

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import org.medianexus.music.MainActivity
import org.medianexus.music.graph

/**
 * Where a Jam's link arrives from outside: text shared to the app, and the Jam page's own button
 * (`nexusmusic://`, which any web page can press). It has no screen: it leaves the text for the Join
 * page, opens the app as its icon does, and is gone. **Nothing is joined and nothing is sent**; the
 * link only stands in the box. It is in no intent that Android keeps for the app, so opening the app
 * again from the recents list does not bring it back.
 *
 * It is open to every app, so it reads one text and nothing else of what it is given. Only a build
 * with joining a Jam in it has it (the manifest's `jamGuest`).
 */
class JamLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // (Made again by Android from what it was opened with: that was read then.)
        if (savedInstanceState == null) read(intent)?.let(graph::jamOffered)
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    companion object {
        const val SCHEME = "nexusmusic"

        internal fun read(asked: Intent?): String? = runCatching {
            when (asked?.action) {
                Intent.ACTION_SEND -> asked.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                // The server and the path. A query and a fragment are not a Jam link's.
                Intent.ACTION_VIEW -> asked.data?.takeIf { it.scheme == SCHEME }?.let { "https://${it.encodedAuthority.orEmpty()}${it.encodedPath.orEmpty()}" }
                else -> null
            }
        // (An extra that can't be unpacked is no text.)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
