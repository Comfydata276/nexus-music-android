package org.medianexus.music.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The core's rules for the phone (`update::ANDROID`), asked through the library built for this
 * machine, as the updater asks them (update/Rules.kt, `CoreRules`). The rules' own cases are
 * the core's tests (`update::project_tests`); these are the phone's questions and answers.
 */
class CoreRulesTest {
    private val github = CoreRules(null)
    private val repo = "Comfydata276/nexus-music-android"
    private val digest = "sha256:" + "ab".repeat(32)

    private fun release(version: String, prerelease: Boolean, site: String = "https://github.com", name: String = "NexusMusic-Android-$version.apk") = Listed(
        "v$version", prerelease, false,
        listOf(Asset(name, "$site/$repo/releases/download/v$version/$name", 9_000_000, digest)),
        "$site/$repo/releases/tag/v$version",
    )

    @Test
    fun a_check_asks_the_phone_s_own_repository() {
        assertEquals("https://api.github.com/repos/$repo/releases/latest", github.checkAddress(beta = false))
        assertEquals("https://api.github.com/repos/$repo/releases?per_page=10", github.checkAddress(beta = true))
    }

    @Test
    fun the_old_prereleases_on_the_repository_are_never_offered_and_a_new_one_is_on_beta_only() {
        // What the phone's repository holds on 2 Dec 2026: eight pre-releases, 0.3.0 to 0.6.3.
        val old = listOf("0.6.3", "0.6.2", "0.6.1", "0.6.0", "0.5.1", "0.5.0", "0.4.0", "0.3.0").map { release(it, true) }
        for (beta in listOf(false, true)) assertNull(github.choose(old, "0.9.0", beta))
        val listed = listOf(release("0.9.1", true)) + old
        assertNull(github.choose(listed, "0.9.0", beta = false))
        assertEquals(Chosen(0, Version(0, 9, 1), true, 0), github.choose(listed, "0.9.0", beta = true))
        // A stable release is chosen on Stable, from GitHub's one latest release.
        assertEquals(Chosen(0, Version(0, 9, 2), false, 0), github.choose(listOf(release("0.9.2", false)), "0.9.0", beta = false))
        // Windows' installer is not the phone's file.
        assertNull(github.choose(listOf(release("0.9.2", false, name = "NexusMusic-Setup-0.9.2.exe")), "0.9.0", beta = false))
    }

    /** The phone's repository as it really is (read once from GitHub on 2 Dec 2026): eight
     *  pre-releases, v0.6.3 down to v0.3.0, each with one `NexusMusic-Android-<v>.apk`. None
     *  is offered on either channel, to the first build with the updater (0.9.0) or to the
     *  owner's test10 (versionName 0.8.0-test10, versionCode 25), nor to a plain 0.8.0. */
    @Test
    fun none_of_the_eight_old_prereleases_on_the_repository_is_ever_chosen() {
        val tags = listOf("v0.6.3", "v0.6.2", "v0.6.1", "v0.6.0", "v0.5.1", "v0.5.0", "v0.4.0", "v0.3.0")
        val listed = tags.map { release(it.removePrefix("v"), prerelease = true) }
        assertEquals(tags, listed.map { it.tag })
        for (installed in listOf("0.9.0", "0.8.0-test10", "0.8.0")) for (beta in listOf(false, true)) {
            assertNull("$installed beta=$beta", github.choose(listed, installed, beta))
        }
        // test10's code (25) is below every one of theirs, yet none of them may be offered to
        // it either: a version is read from the name, and "0.8.0-test10" is no version.
        assertEquals(25L < (github.versionCode(Version(0, 3, 0)) ?: 0), true)
    }

    @Test
    fun a_download_starts_at_the_repository_s_link_and_goes_on_only_to_the_asset_store() {
        val link = "https://github.com/$repo/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk"
        assertEquals(link, github.start(Leg.DOWNLOAD, link))
        assertNull(github.start(Leg.DOWNLOAD, "https://github.com/Comfydata276/nexus-music/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk"))
        assertNull(github.start(Leg.DOWNLOAD, link.replace("https://", "http://")))
        val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/1/x?sig=a%2Fb"
        assertEquals(asset, github.redirect(Leg.DOWNLOAD, link, asset, 0))
        assertNull(github.redirect(Leg.DOWNLOAD, link, "https://example.org/x", 0))
        assertNull(github.redirect(Leg.DOWNLOAD, link, asset, 5))
        assertNull(github.start(Leg.DETAILS, "https://example.org/repos/$repo/releases/latest"))
        assertEquals(9001L, github.versionCode(Version(0, 9, 1)))
        assertNull(github.versionCode(Version(0, 1000, 0)))
    }

    @Test
    fun AndroidsInclusiveVersionCodeCeilingComesThroughJni() {
        assertEquals(2_100_000_000L, github.versionCode(Version(2100, 0, 0)))
        assertNull(github.versionCode(Version(2100, 0, 1)))
    }

    @Test
    fun a_stand_in_changes_the_origins_and_nothing_else() {
        val site = "https://10.0.2.2:5742"
        val standIn = CoreRules(StandIn("https://10.0.2.2:5741", site, listOf("https://10.0.2.2:5743")))
        assertEquals("https://10.0.2.2:5741/repos/$repo/releases/latest", standIn.checkAddress(beta = false))
        assertEquals(Chosen(0, Version(0, 9, 1), false, 0), standIn.choose(listOf(release("0.9.1", false, site)), "0.9.0", beta = false))
        assertNull(github.choose(listOf(release("0.9.1", false, site)), "0.9.0", beta = false))
        val link = "$site/$repo/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk"
        assertEquals(link, standIn.start(Leg.DOWNLOAD, link))
        assertNull(github.start(Leg.DOWNLOAD, link))
    }
}
