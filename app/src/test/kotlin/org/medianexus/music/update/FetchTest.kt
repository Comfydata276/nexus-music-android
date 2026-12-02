package org.medianexus.music.update

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The updater's fetches (update/Fetch.kt): every address, the first and each redirect, goes
 * to the rules, and nothing the rules refuse is asked for. (The rules here allow one test
 * server's two ports, standing for the site and the asset store; the core's allow GitHub's
 * origins over HTTPS only, and are the core's own tests'.)
 */
class FetchTest {
    @get:Rule val temp = TemporaryFolder()
    private val site = MockWebServer()
    private val assets = MockWebServer()
    private val elsewhere = MockWebServer()

    @Before fun start() { site.start(); assets.start(); elsewhere.start() }

    @After fun stop() { site.close(); assets.close(); elsewhere.close() }

    private inner class TwoOrigins : UpdateRules {
        private fun origin(url: String) = url.toHttpUrl().let { "${it.scheme}://${it.host}:${it.port}" }
        private val allowed get() = setOf(origin(site.url("/").toString()), origin(assets.url("/").toString()))
        val asked = mutableListOf<String>()
        override fun checkAddress(beta: Boolean) = site.url(if (beta) "/releases" else "/releases/latest").toString()
        override fun start(leg: Leg, address: String) = address.takeIf { origin(it) in allowed }.also { asked += address }
        override fun redirect(leg: Leg, current: String, location: String, followed: Int): String? {
            if (followed >= 5) return null
            val next = current.toHttpUrl().resolve(location)?.toString() ?: return null
            return next.takeIf { origin(it) in allowed }
        }
        override fun choose(listed: List<Listed>, installed: String, beta: Boolean): Chosen? = null
        override fun versionCode(version: Version): Long? = null
    }

    private val rules = TwoOrigins()
    private val source = GitHubSource(OkHttpClient(), rules)
    private val body = ByteArray(3000) { it.toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

    private fun asset(size: Long = body.size.toLong()) = Asset("NexusMusic-Android-0.9.1.apk", site.url("/download/v0.9.1/NexusMusic-Android-0.9.1.apk").toString(), size, "sha256:$sha")

    private fun redirect(to: String, code: Int = 302) = MockResponse.Builder().code(code).setHeader("Location", to).build()

    @Test
    fun a_download_follows_an_allowed_redirect_to_the_asset_store_and_measures_the_file() = runBlocking {
        site.enqueue(redirect(assets.url("/file?sig=a%2Fb").toString()))
        assets.enqueue(MockResponse.Builder().code(200).body(okio.Buffer().write(body)).build())
        val into = File(temp.root, "x.part")
        val got = source.download(asset(), into) {}
        assertEquals(Fetched.Ok(sha), got)
        assertEquals(body.size.toLong(), into.length())
        assertEquals("/file?sig=a%2Fb", assets.takeRequest().target)
    }

    @Test
    fun a_redirect_anywhere_else_is_refused_and_not_asked_for() = runBlocking {
        site.enqueue(redirect(elsewhere.url("/file").toString()))
        val got = source.download(asset(), File(temp.root, "x.part")) {}
        assertEquals(Fetched.Failed(Failure.ADDRESS), got)
        assertEquals(0, elsewhere.requestCount)
    }

    @Test
    fun a_first_address_the_rules_refuse_is_never_asked_for() = runBlocking {
        val got = source.download(asset().copy(url = elsewhere.url("/download").toString()), File(temp.root, "x.part")) {}
        assertEquals(Fetched.Failed(Failure.ADDRESS), got)
        assertEquals(0, elsewhere.requestCount)
    }

    @Test
    fun two_locations_or_an_odd_redirect_status_are_refused() = runBlocking {
        site.enqueue(MockResponse.Builder().code(302).addHeader("Location", assets.url("/a").toString()).addHeader("Location", assets.url("/b").toString()).build())
        assertEquals(Fetched.Failed(Failure.ADDRESS), source.download(asset(), File(temp.root, "x.part")) {})
        site.enqueue(redirect(assets.url("/a").toString(), code = 305))
        assertEquals(Fetched.Failed(Failure.ADDRESS), source.download(asset(), File(temp.root, "y.part")) {})
        assertEquals(0, assets.requestCount)
    }

    @Test
    fun the_sixth_redirect_is_not_followed() = runBlocking {
        repeat(6) { site.enqueue(redirect("/again")) }
        assertEquals(Fetched.Failed(Failure.ADDRESS), source.download(asset(), File(temp.root, "x.part")) {})
        assertEquals(6, site.requestCount)
    }

    @Test
    fun a_download_larger_than_the_release_states_is_cut_off_there() = runBlocking {
        site.enqueue(MockResponse.Builder().code(200).body(okio.Buffer().write(body)).build())
        val got = source.download(asset(size = 1000), File(temp.root, "x.part")) {}
        assertEquals(Verdict.Refusal.SIZE, (got as Fetched.Failed).refusal)
    }

    /** Walk 7's fault: the server closed the kept connection after its last answer; the next
     *  check must go out on a new one, not fail. */
    @Test
    fun a_connection_the_server_closed_meanwhile_is_not_a_failed_check() = runBlocking {
        site.enqueue(MockResponse.Builder().code(200).body("[]").build())
        assertEquals(Fetched.Ok(emptyList<Listed>()), source.details(beta = true))
        site.enqueue(MockResponse.Builder().code(200).body("[]").onResponseEnd(mockwebserver3.SocketEffect.ShutdownConnection).build())
        assertEquals(Fetched.Ok(emptyList<Listed>()), source.details(beta = true))
        site.enqueue(MockResponse.Builder().code(200).body("[]").build())
        assertEquals(Fetched.Ok(emptyList<Listed>()), source.details(beta = true))
    }

    @Test
    fun github_s_rate_limit_is_read_as_such() = runBlocking {
        site.enqueue(MockResponse.Builder().code(403).setHeader("x-ratelimit-remaining", "0").setHeader("x-ratelimit-reset", "1796000600").body("{}").build())
        assertEquals(Fetched.Failed(Failure.RATE_LIMITED, 403, until = 1_796_000_600_000), GitHubSource(OkHttpClient(), rules) { 1_796_000_000_000 }.details(beta = false))
        site.enqueue(MockResponse.Builder().code(403).body("{}").build())
        assertEquals(Fetched.Failed(Failure.STATUS, 403), source.details(beta = false))
    }

    @Test
    fun a_failed_status_is_said_with_its_number() = runBlocking {
        site.enqueue(MockResponse.Builder().code(503).build())
        assertEquals(Fetched.Failed(Failure.STATUS, 503), source.download(asset(), File(temp.root, "x.part")) {})
    }

    @Test
    fun a_check_reads_github_s_shapes_and_nothing_published_is_no_offer() = runBlocking {
        site.enqueue(MockResponse.Builder().code(404).build())
        assertEquals(Fetched.Ok(null), source.details(beta = false))
        site.enqueue(MockResponse.Builder().code(200).body("""{"tag_name":"v0.9.1","html_url":"https://github.com/o/r/releases/tag/v0.9.1","prerelease":false,"draft":false,
            "assets":[{"name":"NexusMusic-Android-0.9.1.apk","browser_download_url":"https://github.com/o/r/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk","size":9,"digest":"sha256:$sha"}]}""").build())
        val latest = (source.details(beta = false) as Fetched.Ok).value!!
        assertEquals(listOf(Listed("v0.9.1", false, false, listOf(Asset("NexusMusic-Android-0.9.1.apk", "https://github.com/o/r/releases/download/v0.9.1/NexusMusic-Android-0.9.1.apk", 9, "sha256:$sha")), "https://github.com/o/r/releases/tag/v0.9.1")), latest)
        assertEquals("application/vnd.github+json", site.takeRequest().headers["Accept"])
        site.enqueue(MockResponse.Builder().code(200).body("not json").build())
        assertEquals(Fetched.Failed(Failure.UNREADABLE), source.details(beta = false))
    }

    @Test
    fun on_beta_an_entry_without_its_flags_is_passed_over() {
        val listed = Releases.read("""[
            {"tag_name":"v0.9.2","prerelease":true,"draft":false,"html_url":"https://github.com/o/r/releases/tag/v0.9.2","assets":[]},
            {"tag_name":"v0.9.3","html_url":"https://github.com/o/r/releases/tag/v0.9.3"},
            "something else",
            {"tag_name":"v0.9.1","prerelease":false,"draft":true,"html_url":"x"}
        ]""", beta = true)!!
        assertEquals(listOf("v0.9.2", "v0.9.1"), listed.map { it.tag })
        assertTrue(listed[1].draft)
        assertNull(Releases.read("{}", beta = true))
        assertFalse(Releases.read("[]", beta = true)!!.any())
    }

    @Test
    fun a_release_build_cannot_be_pointed_anywhere_but_github() {
        val standIn = StandIn("https://10.0.2.2:5741", "https://10.0.2.2:5742", listOf("https://10.0.2.2:5743"))
        assertNull(Endpoints.forBuild(debug = false, standIn = standIn))
        assertEquals(standIn, Endpoints.forBuild(debug = true, standIn = standIn))
        assertNull(Endpoints.forBuild(debug = true, standIn = null))
    }
}
