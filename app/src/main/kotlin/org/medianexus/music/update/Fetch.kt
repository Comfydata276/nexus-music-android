package org.medianexus.music.update

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** How a check or a download ended, when it did not end well. The words are Windows' where it
 *  has them (`src/update.rs`, `CheckError`); `noted` is what Diagnostics says. */
enum class Failure(val noted: String) {
    ADDRESS("an address the updater may not use"),
    TIMED_OUT("timed out"),
    NETWORK("the request failed"),
    STATUS("an unexpected status"),
    UNREADABLE("the release details couldn't be read"),
    NO_SPACE("no space for the file"),
    INTERRUPTED("the download was interrupted"),
    WRITE("the file couldn't be written"),
    /** GitHub's rate limit: not a failure to try again ([RateLimit]). */
    RATE_LIMITED("GitHub is limiting requests from this network"),
}

/** What a fetch gave: its value, or why it did not. `status` with [Failure.STATUS]. */
sealed interface Fetched<out T> {
    data class Ok<T>(val value: T) : Fetched<T>
    /** `until`: with [Failure.RATE_LIMITED], the time before which GitHub must not be asked. */
    data class Failed(val why: Failure, val status: Int = 0, val refusal: Verdict.Refusal? = null, val detail: String = "", val until: Long = 0) : Fetched<Nothing>
}

/** What the updater fetches: the releases' details, and an APK. (An interface so that the
 *  updater's own tests can answer for GitHub.) */
interface Source {
    /** The releases a check on this channel reads; null when nothing has been published. */
    suspend fun details(beta: Boolean): Fetched<List<Listed>?>

    /** The asset into `into` (made new), its SHA-256 as hex. `progress` is told the bytes so
     *  far. A download larger than the release states is cut off there. */
    suspend fun download(asset: Asset, into: File, progress: (Long) -> Unit): Fetched<String>
}

/**
 * The updater's fetches, through the app's OkHttp with redirects seen here, one hop at a
 * time: **every address, the first and each redirect, is put to the core's rules** (`rules`,
 * which allow only GitHub's origins over HTTPS, and the APK only from this repository's
 * download link and the asset store it redirects to), as the Windows app's `get` does. The
 * client carries no sign-in of any kind (the music login's gate passes requests that carry
 * none of its own). Nothing here keeps an address in a log: signed asset addresses carry
 * tokens.
 */
class GitHubSource(client: OkHttpClient, private val rules: UpdateRules, private val clock: () -> Long = System::currentTimeMillis) : Source {
    /** The app's client's settings (its user agent, its DNS, no downgrade, its timeouts), with
     *  **connections of the updater's own**: a pool and a dispatcher not shared with the music
     *  server's, so a connection made to (and trusted for) another host is never coalesced
     *  into a request to GitHub (review of P41, round 2, M5). Android's own TLS, as configured
     *  for GitHub's hosts (network_security_config.xml), checks every connection made here. */
    internal val client: OkHttpClient = client.newBuilder()
        .connectionPool(okhttp3.ConnectionPool(2, 1, TimeUnit.MINUTES))
        .dispatcher(okhttp3.Dispatcher())
        .followRedirects(false)
        .followSslRedirects(false)
        // (OkHttp's own retry stays on: a pooled connection the server has closed meanwhile is
        // tried again on a new one. Off, a check made a while after the last failed outright.)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(READ_IDLE_SECONDS, TimeUnit.SECONDS)
        .build()

    override suspend fun details(beta: Boolean): Fetched<List<Listed>?> =
        withTimeoutOrNull(DETAILS_BUDGET_MS) {
            val response = when (val got = get(Leg.DETAILS, rules.checkAddress(beta))) {
                is Fetched.Failed -> return@withTimeoutOrNull got
                is Fetched.Ok -> got.value
            }
            response.use {
                when (it.code) {
                    404 -> Fetched.Ok(null) // Nothing has been published yet.
                    200 -> withContext(Dispatchers.IO) {
                        val text = try {
                            val source = it.body.source()
                            // (All of it, up to one byte past the most GitHub's answer can be.)
                            source.request(MOST_DETAILS_BYTES + 1)
                            if (source.buffer.size > MOST_DETAILS_BYTES) return@withContext Fetched.Failed(Failure.UNREADABLE)
                            source.buffer.readUtf8()
                        } catch (_: IOException) {
                            return@withContext Fetched.Failed(Failure.NETWORK)
                        }
                        Releases.read(text, beta)?.let { listed -> Fetched.Ok(listed) } ?: Fetched.Failed(Failure.UNREADABLE)
                    }
                    else -> RateLimit.of(it.code, { name -> it.header(name) }, clock())
                        ?.let { until -> Fetched.Failed(Failure.RATE_LIMITED, it.code, until = until) }
                        ?: Fetched.Failed(Failure.STATUS, it.code)
                }
            }
        } ?: Fetched.Failed(Failure.TIMED_OUT)

    /**
     * The asset into `into`. **A download cut short is carried on from where it stopped**, with
     * an HTTP `Range` (review of P41, round 3): what the server said of the bytes kept (its ETag,
     * and the release's size and digest) is kept beside them ([Kept], `<into>.meta`), and the
     * next download of the same file asks for the rest only if it is that file still, with
     * `If-Range` on that ETag. Every hop goes through the core's rules as always, and **the whole
     * file is hashed at the end** (the bytes kept, read again, then the rest). It starts from
     * nothing when there is nothing to carry on from, when the server ignores the Range (200),
     * or answers another length, another place, another ETag, or no strong one.
     */
    override suspend fun download(asset: Asset, into: File, progress: (Long) -> Unit): Fetched<String> =
        withTimeoutOrNull(DOWNLOAD_BUDGET_MS) {
            val kept = Kept.of(into)
            val have = if (into.isFile) into.length() else 0L
            val resume = kept?.takeIf { have in 1 until asset.size && it.matches(asset) && strong(it.etag) }
            if (resume == null) Kept.drop(into)
            val response = when (val got = get(Leg.DOWNLOAD, asset.url, resume?.let { mapOf("Range" to "bytes=$have-", "If-Range" to it.etag) }.orEmpty())) {
                is Fetched.Failed -> return@withTimeoutOrNull got
                is Fetched.Ok -> got.value
            }
            val from = when {
                resume == null || response.code == 200 -> 0L
                response.code == 206 && response.header("Content-Range") == "bytes $have-${asset.size - 1}/${asset.size}" && response.header("ETag") == resume.etag -> have
                else -> -1L
            }
            if (from < 0) {
                // Not the rest of the same file: from nothing, on a request of its own.
                response.close()
                Kept.drop(into)
                return@withTimeoutOrNull fresh(asset, into, progress)
            }
            response.use {
                if (it.code != 200 && it.code != 206) return@use Fetched.Failed(Failure.STATUS, it.code)
                withContext(Dispatchers.IO) { write(it, asset, into, from, progress) }
            }
        } ?: Fetched.Failed(Failure.TIMED_OUT)

    /** The asset from its first byte. */
    private suspend fun fresh(asset: Asset, into: File, progress: (Long) -> Unit): Fetched<String> {
        val response = when (val got = get(Leg.DOWNLOAD, asset.url)) {
            is Fetched.Failed -> return got
            is Fetched.Ok -> got.value
        }
        return response.use {
            if (it.code != 200) return@use Fetched.Failed(Failure.STATUS, it.code)
            withContext(Dispatchers.IO) { write(it, asset, into, 0, progress) }
        }
    }

    /** What is kept beside a part file: what the server called those bytes (its ETag), and the
     *  file they are the start of (the release's size and digest). */
    @Serializable
    internal data class Kept(val etag: String, val size: Long, val digest: String) {
        fun matches(asset: Asset) = digest.isNotEmpty() && size == asset.size && digest == asset.digest.orEmpty()

        fun keep(into: File) {
            runCatching { meta(into).writeText(Json.encodeToString(serializer(), this)) }
        }

        companion object {
            fun meta(into: File) = File(into.path + ".meta")
            fun of(into: File): Kept? = runCatching { Json.decodeFromString(serializer(), meta(into).readText()) }.getOrNull()
            /** The bytes, and what was kept of them: gone. */
            fun drop(into: File) {
                into.delete()
                meta(into).delete()
            }
        }
    }

    /** An ETag `If-Range` may carry: a strong one (a weak one, W/"...", may not). */
    private fun strong(etag: String) = etag.length >= 2 && etag.startsWith("\"") && etag.endsWith("\"")

    /** The answer's bytes into `into` from `from` (the bytes before it kept, and hashed again
     *  first); the SHA-256 of the whole file. */
    private suspend fun write(response: Response, asset: Asset, into: File, from: Long, progress: (Long) -> Unit): Fetched<String> {
        val size = asset.size
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        try {
            if (from > 0) {
                java.io.RandomAccessFile(into, "rw").use { it.setLength(from) }
                into.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        done += n
                    }
                }
                if (done != from) return Fetched.Failed(Failure.WRITE)
                progress(done)
            }
            // What is kept beside the bytes, before the first new one is written (only with a
            // strong ETag is there anything to carry on from).
            val etag = response.header("ETag").orEmpty()
            if (strong(etag)) Kept(etag, size, asset.digest.orEmpty()).keep(into) else Kept.meta(into).delete()
            java.io.FileOutputStream(into, from > 0).use { out ->
                val source = response.body.byteStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val n = try {
                        source.read(buffer)
                    } catch (_: InterruptedIOException) {
                        out.fd.sync()
                        return Fetched.Failed(Failure.INTERRUPTED)
                    } catch (_: IOException) {
                        out.fd.sync()
                        return Fetched.Failed(Failure.INTERRUPTED)
                    }
                    if (n < 0) break
                    if (n > size - done) return Fetched.Failed(Failure.WRITE, refusal = Verdict.Refusal.SIZE)
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    done += n
                    progress(done)
                }
                out.fd.sync()
            }
        } catch (e: IOException) {
            return Fetched.Failed(if (noSpace(e)) Failure.NO_SPACE else Failure.WRITE)
        }
        return Fetched.Ok(digest.digest().joinToString("") { "%02x".format(it) })
    }

    /** A GET of `first`, its redirects followed only where the rules allow, up to the answer
     *  that is not a redirect. */
    private suspend fun get(leg: Leg, first: String, headers: Map<String, String> = emptyMap()): Fetched<Response> {
        var address = rules.start(leg, first) ?: return Fetched.Failed(Failure.ADDRESS)
        var followed = 0
        while (true) {
            val request = try {
                Request.Builder().url(address).get().apply {
                    if (leg == Leg.DETAILS) header("Accept", "application/vnd.github+json")
                    for ((name, value) in headers) header(name, value)
                }.build()
            } catch (_: IllegalArgumentException) {
                return Fetched.Failed(Failure.ADDRESS)
            }
            // (The address sent is the one the rules gave, to the letter.)
            if (request.url.toString() != address) return Fetched.Failed(Failure.ADDRESS)
            val response = try {
                client.newCall(request).await()
            } catch (e: InterruptedIOException) {
                return Fetched.Failed(Failure.TIMED_OUT, detail = e.javaClass.simpleName)
            } catch (e: IOException) {
                // (The exception's kind only: its message can hold the address.)
                return Fetched.Failed(Failure.NETWORK, detail = e.javaClass.simpleName)
            }
            if (!response.isRedirect && response.code !in 300..399) return Fetched.Ok(response)
            response.close()
            if (response.code !in REDIRECTS) return Fetched.Failed(Failure.ADDRESS)
            val locations = response.headers("Location")
            if (locations.size != 1) return Fetched.Failed(Failure.ADDRESS)
            address = rules.redirect(leg, address, locations[0], followed) ?: return Fetched.Failed(Failure.ADDRESS)
            followed++
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { waiting ->
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = waiting.resume(response) { _, _, _ -> response.close() }
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)
        })
        waiting.invokeOnCancellation { cancel() }
    }

    companion object {
        /** A check, from the first address to the last byte of its answer (Windows': 20 s). */
        const val DETAILS_BUDGET_MS = 20_000L
        /** A download, from the first address to the last byte (Windows': ten minutes). */
        const val DOWNLOAD_BUDGET_MS = 10 * 60_000L
        /** A read that gets nothing for this long gives up (Windows': 30 s). */
        const val READ_IDLE_SECONDS = 30L
        /** Ten releases of a few KB each, with room: more is not GitHub's answer. */
        const val MOST_DETAILS_BYTES = 1L shl 20
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        internal fun noSpace(e: IOException): Boolean {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause.message?.contains("ENOSPC") == true || cause.message?.contains("No space left", ignoreCase = true) == true) return true
                cause = cause.cause
            }
            return false
        }
    }
}

/** GitHub's answer, read into the core's shapes (as the Windows app's `check_at` reads it):
 *  the latest release on Stable, the first page of all on Beta. */
object Releases {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private class ApiAsset(val name: String, val browser_download_url: String, val size: Long, val digest: String? = null)

    @Serializable
    private class ApiRelease(
        val tag_name: String,
        val prerelease: Boolean = false,
        val draft: Boolean = false,
        val html_url: String = "",
        val assets: List<ApiAsset> = emptyList(),
    )

    @Serializable
    private class ListedRelease(val tag_name: String, val prerelease: Boolean, val draft: Boolean, val html_url: String, val assets: List<ApiAsset> = emptyList())

    private fun ApiAsset.made() = Asset(name, browser_download_url, size, digest)

    /** The releases in `text`, or null if it is not GitHub's answer. On Beta an entry sent
     *  without its flags or its page is passed over (as Windows does). */
    fun read(text: String, beta: Boolean): List<Listed>? = try {
        val root = json.parseToJsonElement(text)
        if (!beta) {
            val one = json.decodeFromJsonElement<ApiRelease>(root as? JsonObject ?: return null)
            listOf(Listed(one.tag_name, one.prerelease, one.draft, one.assets.map { it.made() }, one.html_url))
        } else {
            (root as? JsonArray ?: return null).mapNotNull { entry: JsonElement ->
                runCatching { json.decodeFromJsonElement<ListedRelease>(entry) }.getOrNull()
                    ?.let { Listed(it.tag_name, it.prerelease, it.draft, it.assets.map { asset -> asset.made() }, it.html_url) }
            }
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}
