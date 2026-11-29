package org.medianexus.music.nexus

import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core

@Serializable
internal data class ListeningOverview(
    val starts: Long,
    @kotlinx.serialization.SerialName("first_ms") val firstMs: Long?,
    val figures: List<Pair<String, String>>,
    val partial: String?,
    val songs: List<Rank>,
    val artists: List<Rank>,
    val albums: List<Rank>,
    val playlists: List<Rank>,
    val genres: List<Rank> = emptyList(),
) {
    @Serializable
    data class Rank(val key: String, val name: String, val detail: String, val album: String, val starts: String)

    companion object {
        val empty = ListeningOverview(0, null, emptyList(), null, emptyList(), emptyList(), emptyList(), emptyList())
    }
}

internal object StatsWords {
    val text by lazy { Core.nexusStats(buildJsonObject { put("step", "words") }).jsonObject }
    operator fun get(name: String): String = text.getValue(name).jsonPrimitive.content
    private fun labels(name: String) = Json.decodeFromJsonElement<List<String>>(text.getValue(name))
    val periods get() = labels("periods")
    val groups get() = labels("groups")
    val all get() = text.getValue("all").jsonPrimitive.content.toInt()
    fun empty(period: Int) = labels("empty")[period.coerceIn(0, all + 1)]
}

/** The core computes calendar dates. Android resolves their local midnight with the phone's
 *  zone rules so an offset change between now and the boundary doesn't shift the period. */
internal class StatsCalendar(
    private val now: Instant = Instant.now(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private fun wallMillis(at: Instant) =
        at.atZone(zone).toLocalDateTime().toInstant(ZoneOffset.UTC).toEpochMilli()

    fun span(period: Int): JsonObject {
        val result = Core.nexusStats(buildJsonObject {
            put("step", "span")
            put("period", period)
            put("local_ms", wallMillis(now))
        }).jsonObject
        val span = result.getValue("span").jsonObject
        if (result.getValue("unbounded").jsonPrimitive.boolean) return span
        return JsonObject(span.mapValues { (_, value) ->
            val wall = value.jsonPrimitive.long
            val start = Instant.ofEpochMilli(wall).atOffset(ZoneOffset.UTC).toLocalDate()
            JsonPrimitive(start.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0))
        })
    }

    fun filters(firstMs: Long?): List<Pair<String, Int>> = Json.decodeFromJsonElement(
        Core.nexusStats(buildJsonObject {
            put("step", "filters")
            put("local_ms", wallMillis(now))
            firstMs?.let { put("first_local_ms", wallMillis(Instant.ofEpochMilli(it)).coerceAtLeast(0)) }
        }),
    )
}

internal sealed interface ListeningResult<out T> {
    data class Done<T>(val value: T) : ListeningResult<T>
    data class Error(val words: String, val owner: AppScope? = null, val waitS: Long? = null) : ListeningResult<Nothing>
}

/** Account stats are held in memory only for the current verified session and history life. */
internal class AccountListening(
    private val currentScope: () -> AppScope?,
    private val post: suspend (AppScope, FeaturePost) -> FeatureResult,
    private val clearRecentlyPlayed: suspend (AppScope) -> Unit,
) {
    constructor(nexus: Nexus, clearRecentlyPlayed: suspend (AppScope) -> Unit) :
        this({ nexus.appSession.value?.scope }, { scope, request -> nexus.postFeature(scope, request) }, clearRecentlyPlayed)

    data class Page(
        val scope: AppScope, val period: Int, val stats: ListeningOverview?, val words: String? = null,
        val checkedAt: Long = android.os.SystemClock.elapsedRealtime(),
    )

    fun recent(page: Page?) = page != null && android.os.SystemClock.elapsedRealtime() - page.checkedAt < 20_000L

    private val kept = MutableStateFlow<Map<Int, Page>>(emptyMap())
    val pages: StateFlow<Map<Int, Page>> = kept
    private val reading = Mutex()
    private val random by lazy { SecureRandom() }

    @Synchronized
    fun sessionChanged(scope: AppScope?) {
        if (kept.value.values.any { it.scope != scope }) kept.value = emptyMap()
    }

    @Synchronized
    private fun save(page: Page) {
        if (currentScope() != page.scope) return
        kept.value = if (page.words == null) kept.value + (page.period to page) else mapOf(page.period to page)
    }

    @Synchronized
    private fun empty(scope: AppScope) {
        if (currentScope() == scope) {
            kept.value = (kept.value.keys + 0).associateWith { Page(scope, it, ListeningOverview.empty) }
        }
    }

    suspend fun prefetch(scope: AppScope) {
        if (kept.value[0]?.scope != scope) read(scope, 0)
    }

    suspend fun read(scope: AppScope, period: Int): ListeningResult<ListeningOverview> = reading.withLock {
        suspend fun fetch() = inBackground {
            val command = step(scope, "overview") { put("span", StatsCalendar().span(period)) }
            val answer = send(scope, command, invalid = StatsWords["unavailable"])
            ListeningResult.Done(Json.decodeFromJsonElement<ListeningOverview>(
                step(scope, "read_overview") { put("answer", answer) },
            ))
        }
        var outcome = fetch()
        val wait = (outcome as? ListeningResult.Error)?.waitS
        if (wait != null && wait in 0L..2L && currentScope() == scope) {
            delay(maxOf(300, wait * 1_000))
            if (currentScope() == scope) outcome = fetch()
        }
        when (val reply = outcome) {
            is ListeningResult.Done -> save(Page(scope, period, reply.value))
            is ListeningResult.Error -> save(Page(scope, period, null, reply.words))
        }
        outcome
    }

    suspend fun delete(scope: AppScope, password: String): ListeningResult<AppScope> = inBackground {
        val stats = try {
            fetchStats(scope)
        } catch (error: ListeningFailure) {
            val now = currentScope()
            if (now != null && now.sameSession(scope) && now != scope) {
                withContext(NonCancellable) { clearRecentlyPlayed(now) }
                empty(now)
                return@inBackground ListeningResult.Error("Your listening history was already deleted.", now)
            }
            throw error
        }
        val plan = buildJsonObject {
            put("stats", stats)
            put("action", random.nextLong().ushr(1).coerceAtLeast(1))
        }
        val grant = step(scope, "grant") { put("delete", plan); put("password", password) }
        val granted = send(scope, grant)
        val spend = step(scope, "spend") { put("delete", plan); put("answer", granted) }
        val deleted = send(scope, spend)
        val confirmation = step(scope, "confirm") { put("delete", plan); put("answer", deleted) }
        val now = currentScope()?.takeIf { it.sameSession(scope) } ?: throw ListeningFailure(STOPPED)
        withContext(NonCancellable) { clearRecentlyPlayed(now) }
        empty(now)
        val confirmed = currentScope()?.takeIf { it.sameSession(scope) && it.life == confirmation["life"] }
        ListeningResult.Done(confirmed ?: throw ListeningFailure(STOPPED))
    }

    private suspend fun fetchStats(scope: AppScope): JsonObject = send(scope, step(scope, "stats"))

    private suspend fun send(scope: AppScope, command: JsonObject, invalid: String = INVALID): JsonObject {
        val request = FeaturePost.read(command) ?: throw ListeningFailure(INVALID)
        return when (val answer = post(scope, request)) {
            is FeatureResult.Checked -> buildJsonObject { put("status", answer.status); put("body", answer.body) }
            FeatureResult.Invalid, FeatureResult.NotAvailable -> throw ListeningFailure(invalid)
            FeatureResult.Stopped, FeatureResult.HelloPending -> throw ListeningFailure(STOPPED)
            FeatureResult.Unreachable -> throw ListeningFailure(StatsWords["unreachable"])
        }
    }

    private fun step(scope: AppScope, step: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val result = Core.nexusListening(buildJsonObject {
            put("scope", scope.wire)
            put("step", step)
            fields()
        })
        val error = (result["error"] as? JsonPrimitive)?.contentOrNull
        if (error != null) throw ListeningFailure(error, (result["wait_s"] as? JsonPrimitive)?.longOrNull)
        return result
    }

    private suspend fun <T> inBackground(work: suspend () -> ListeningResult<T>): ListeningResult<T> =
        withContext(Dispatchers.Default) {
            try {
                work()
            } catch (e: ListeningFailure) {
                ListeningResult.Error(e.words, waitS = e.waitS)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ListeningResult.Error(INVALID)
            }
        }

    private class ListeningFailure(val words: String, val waitS: Long? = null) : Exception()

    private companion object {
        const val INVALID = "Your Nexus server couldn't complete this action. Try again."
        const val STOPPED = "Sign in again or turn off Offline mode to continue."
    }
}
