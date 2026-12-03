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
    /** (No test here may hang the suite: one that runs past this fails, with where it was.) */
    @get:Rule val noHang: org.junit.rules.Timeout = org.junit.rules.Timeout.builder().withTimeout(60, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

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

    /** Review of P41, round 2, M5: the updater's requests never ride on a connection the music
     *  client made (one trusted for another host could otherwise be coalesced into one to
     *  GitHub): its own pool, its own dispatcher. */
    @Test
    fun the_updater_never_uses_a_connection_the_music_client_made() = runBlocking {
        val music = OkHttpClient()
        site.enqueue(MockResponse.Builder().code(200).body("music").build())
        music.newCall(okhttp3.Request.Builder().url(site.url("/rest/ping")).build()).execute().use { it.body.string() }
        assertEquals(1, music.connectionPool.connectionCount())
        val updater = GitHubSource(music, rules)
        site.enqueue(MockResponse.Builder().code(404).build())
        assertEquals(Fetched.Ok(null), updater.details(beta = false))
        val first = site.takeRequest()
        val second = site.takeRequest()
        assertTrue("a connection of its own", first.connectionIndex != second.connectionIndex)
        assertTrue(music.connectionPool !== updater.client.connectionPool)
        assertTrue(music.dispatcher !== updater.client.dispatcher)
        assertEquals("the music client's pool holds only its own", 1, music.connectionPool.connectionCount())
    }

    // ---- carrying on a download cut short (Range) ----------------------------------------------

    private val etag = "\"0x8DE1\""

    /** 1,000 bytes of the file kept from a download cut short, with what was kept of them. */
    private fun cutAt(into: File, bytes: Int = 1000, kept: GitHubSource.Kept = GitHubSource.Kept(etag, body.size.toLong(), "sha256:$sha")) {
        into.writeBytes(body.copyOf(bytes))
        kept.keep(into)
    }

    private fun rest(from: Int, total: Int = body.size, tag: String = etag) = MockResponse.Builder().code(206)
        .setHeader("Content-Range", "bytes $from-${total - 1}/$total").setHeader("ETag", tag)
        .body(okio.Buffer().write(body.copyOfRange(from, body.size))).build()

    private fun whole() = MockResponse.Builder().code(200).setHeader("ETag", etag).body(okio.Buffer().write(body)).build()

    @Test
    fun a_cut_download_is_carried_on_from_its_bytes_through_every_hop_and_hashed_whole() = runBlocking {
        val into = File(temp.root, "x.part")
        cutAt(into)
        site.enqueue(redirect(assets.url("/file").toString()))
        assets.enqueue(rest(1000))
        assertEquals(Fetched.Ok(sha), source.download(asset(), into) {})
        assertEquals(body.toList(), into.readBytes().toList())
        val hop = site.takeRequest()
        assertEquals("bytes=1000-", hop.headers["Range"])
        val got = assets.takeRequest()
        assertEquals("bytes=1000-", got.headers["Range"])
        assertEquals(etag, got.headers["If-Range"])
    }

    @Test
    fun a_download_really_cut_keeps_its_bytes_and_the_next_carries_on() = runBlocking {
        val into = File(temp.root, "x.part")
        site.enqueue(MockResponse.Builder().code(200).setHeader("ETag", etag).body(okio.Buffer().write(body.copyOf(1200))).setHeader("Content-Length", "${body.size}")
            .onResponseEnd(mockwebserver3.SocketEffect.ShutdownConnection).build())
        assertEquals(Failure.INTERRUPTED, (source.download(asset(), into) {} as Fetched.Failed).why)
        assertEquals(1200L, into.length())
        assertEquals(etag, GitHubSource.Kept.of(into)?.etag)
        site.enqueue(rest(1200))
        assertEquals(Fetched.Ok(sha), source.download(asset(), into) {})
        site.takeRequest()
        assertEquals("bytes=1200-", site.takeRequest().headers["Range"])
    }

    @Test
    fun a_server_that_ignores_the_range_gives_the_whole_file_from_nothing() = runBlocking {
        val into = File(temp.root, "x.part")
        cutAt(into)
        site.enqueue(whole())
        assertEquals(Fetched.Ok(sha), source.download(asset(), into) {})
        assertEquals(body.size.toLong(), into.length())
    }

    @Test
    fun another_length_another_place_or_another_etag_starts_from_nothing() = runBlocking {
        val answers = listOf(
            "another length" to rest(1000, total = 4000),
            "another place" to MockResponse.Builder().code(206).setHeader("Content-Range", "bytes 0-2999/3000").setHeader("ETag", etag).body(okio.Buffer().write(body)).build(),
            "another ETag" to rest(1000, tag = "\"0x9999\""),
            "no ETag" to MockResponse.Builder().code(206).setHeader("Content-Range", "bytes 1000-2999/3000").body(okio.Buffer().write(body.copyOfRange(1000, body.size))).build(),
            "a refusal of the range" to MockResponse.Builder().code(416).build(),
        )
        for ((what, answer) in answers) {
            val into = File(temp.newFolder(), "x.part")
            cutAt(into)
            site.enqueue(answer)
            site.enqueue(whole())
            assertEquals(what, Fetched.Ok(sha), source.download(asset(), into) {})
            assertEquals(what, "bytes=1000-", site.takeRequest().headers["Range"])
            assertNull(what, site.takeRequest().headers["Range"])
            assertEquals(what, body.size.toLong(), into.length())
        }
    }

    @Test
    fun bytes_kept_for_another_file_or_with_a_weak_etag_are_not_carried_on() = runBlocking {
        val cases = listOf(
            "another digest" to GitHubSource.Kept(etag, body.size.toLong(), "sha256:" + "00".repeat(32)),
            "another size" to GitHubSource.Kept(etag, 5000, "sha256:$sha"),
            "a weak ETag" to GitHubSource.Kept("W/$etag", body.size.toLong(), "sha256:$sha"),
        )
        for ((what, kept) in cases) {
            val into = File(temp.newFolder(), "x.part")
            cutAt(into, kept = kept)
            site.enqueue(whole())
            assertEquals(what, Fetched.Ok(sha), source.download(asset(), into) {})
            assertNull(what, site.takeRequest().headers["Range"])
        }
    }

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
