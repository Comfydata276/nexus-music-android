package org.medianexus.music.update

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/**
 * GitHub's hosts, every one the updater may reach (core's `update::ANDROID`: the API, the site,
 * the two asset stores), trust only the phone's own certificate authorities (review of P41, M4):
 * the rest of the app trusts the ones a person added too, for their own servers.
 */
class GitHubTrustTest {
    private val hosts = setOf("github.com", "api.github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    @Test
    fun github_s_hosts_trust_the_system_s_authorities_only() {
        val file = File("src/main/res/xml/network_security_config.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val configs = doc.getElementsByTagName("domain-config")
        val pinned = mutableMapOf<String, List<String>>()
        for (i in 0 until configs.length) {
            val config = configs.item(i) as Element
            val anchors = config.getElementsByTagName("certificates").let { list -> (0 until list.length).map { (list.item(it) as Element).getAttribute("src") } }
            val domains = config.getElementsByTagName("domain")
            for (j in 0 until domains.length) pinned[domains.item(j).textContent.trim()] = anchors
            assertEquals("no plain HTTP", "false", config.getAttribute("cleartextTrafficPermitted"))
        }
        for (host in hosts) assertEquals(host, listOf("system"), pinned[host])
    }

    @Test
    fun the_hosts_are_the_ones_core_lets_the_updater_reach() {
        // The core's own answers, through the library: the API and the download links.
        val github = CoreRules(null)
        val reached = setOf(
            java.net.URI(github.checkAddress(beta = false)).host,
            java.net.URI(github.start(Leg.DOWNLOAD, "https://github.com/Comfydata276/nexus-music-android/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk")!!).host,
        ) + listOf("https://release-assets.githubusercontent.com/a", "https://objects.githubusercontent.com/a").map {
            java.net.URI(github.redirect(Leg.DOWNLOAD, "https://github.com/Comfydata276/nexus-music-android/releases/download/v0.9.1/x.apk", it, 0)!!).host
        }
        assertEquals(hosts, reached)
    }
}
