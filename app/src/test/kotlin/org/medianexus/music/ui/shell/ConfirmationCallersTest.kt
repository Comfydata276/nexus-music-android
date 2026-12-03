package org.medianexus.music.ui.shell

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.medianexus.music.playback.Access
import org.medianexus.music.playback.AppActions
import org.medianexus.music.playback.Caller

/**
 * Pins direct named deed calls and references in both main and debug Kotlin. A new direct
 * call (including a new file) must be audited. This scan cannot resolve aliased receivers,
 * generated source, reflection or control flow inside the existing call sites. The shared
 * confirmation tests cover the controller's decision, and the runtime walk covers UI wiring.
 */
class ConfirmationCallersTest {
    private val files = listOf("main", "debug").flatMap { sourceSet ->
        val root = File("src/$sourceSet/kotlin")
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { file ->
            file.relativeTo(root).invariantSeparatorsPath.substringAfter("org/medianexus/music/") to file.readText()
        }.toList()
    }

    private fun calls(pattern: String, vararg expected: Pair<String, Int>) {
        val regex = Regex(pattern)
        val actual = files.map { (name, content) -> name to regex.findAll(content).count() }.filter { it.second != 0 }.toMap()
        assertEquals(pattern, expected.toMap(), actual)
    }

    @Test
    fun onlyTheAuditedEntryPointsCanCallTheDeeds() {
        calls("""(?:\?*\.|::)(?:clearSpans|clearBrowsingCache)\s*\(""", "ui/settings/SettingsPage.kt" to 2)
        calls("""(?:\?*\.|::)(?:clearPages|clearCovers)\s*\(""", "AccountGraph.kt" to 2)
        calls("""\b(?:downloads|engine)\??\.(?:removeAll|cancelAll)\s*[({]""", "ui/downloads/DownloadConfirmations.kt" to 2)
        calls("""\b(?:downloads|engine)\??\.remove\s*\(""",
            "ui/downloads/DownloadConfirmations.kt" to 1, "ui/menu/SongMenuSheet.kt" to 1)
        calls("""\b(?:downloads|engine)\??\.cancel\s*\(""",
            "ui/downloads/DownloadsPage.kt" to 1, "ui/menu/SongMenuSheet.kt" to 1)
        calls("""(?:\.|::)removeGroup\s*\(""", "downloads/DownloadPages.kt" to 1, "ui/downloads/DownloadConfirmations.kt" to 2)
        calls("""\b(?:downloads|engine)\??\.toggle\s*\(""", "downloads/DownloadPages.kt" to 1)
        calls("""\bdownloads\.toggle\s*\(\s*list,\s*songs,\s*Downloads\.ListIntent\.CANCEL\s*\)""",
            "downloads/DownloadPages.kt" to 1)
        calls("""(?:\.|::)cancelGroup\s*\(""", "ui/lists/SongListPage.kt" to 1)
        calls("""put\("(?:sign_out|force_out)"\s*,""", "ui/settings/NexusAccount.kt" to 2)
        calls("""\blistening\??\.delete\s*\(""", "ui/settings/Listening.kt" to 1)
        calls("""\bplaylists\??\.delete\s*\(""", "ui/menu/Menus.kt" to 1)
        calls("""\bruleMixes\??\.delete\s*\(|\bui\.deleteMix\s*\(""", "ui/mixes/MixPage.kt" to 2)
        calls("""\b(?:asker\.takeOff|ops\.cancel|pages\.cancel)\s*\(""",
            "ui/requests/RequestsPage.kt" to 1, "ui/requests/Here.kt" to 2)
        calls("""\bcontrolApps\??\.forget\s*\(""", "ui/settings/ControlAppsPage.kt" to 1)
        calls("""\bcopy\(eqSaved\s*=""", "ui/settings/SoundSettings.kt" to 2)
        calls("""\bcopy\(cacheLimitMb\s*=""", "ui/settings/SettingsPage.kt" to 1)
        calls("""\bplayer\.clear\(queued(?:\s|,|\))|PhoneLink\.press\("clear"\s*,""", "ui/player/QueueSheet.kt" to 2)
        calls("""\bplayer\.clearAhead\s*\(""", "playback/AppCommands.kt" to 1, "playback/LinkSide.kt" to 1)
    }

    @Test
    fun carAndNotificationCannotSendThePhoneClearCommand() {
        for (caller in listOf(Caller.TRUSTED, Caller.NOTIFICATION, Caller.ALLOWED)) {
            assertFalse(Access.mayCustom(caller, AppActions.CLEAR))
        }
    }
}
