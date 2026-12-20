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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
import org.medianexus.music.ui.stats.StatsView

internal data class StatsCandidates(
    val artists: List<Pair<String, String>> = emptyList(),
    val albums: List<Triple<String, String, String>> = emptyList(),
    val playlists: List<Pair<String, String>> = emptyList(),
)

internal data class StatsScreenState(
    val owner: Long = 0L,
    val source: Long = 0L,
    val generation: Long = 0L,
    val sequence: Long = 0L,
    val revision: Long = 0L,
    val browse: Long = 0L,
    val scope: AppScope? = null,
    val period: Int? = null,
    val status: String = "cleared",
    val words: String? = null,
    val view: StatsView? = null,
    val filters: List<Pair<String, Int>> = emptyList(),
    val firstMs: Long? = null,
    val range: JsonObject? = null,
)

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
    /** P80 closing round (C1): a done delete whose history this phone could not remove. */
    const val PHONE_NOT_CLEARED = "This phone couldn't remove its own copy of your listening history. Restart the app to try again."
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

    fun live(period: Int): JsonObject = buildJsonObject {
        val zoned = now.atZone(zone)
        put("page", "stats")
        put("period", period)
        put("utc_ms", now.toEpochMilli())
        put("offset_min", zoned.offset.totalSeconds / 60)
        put("span", span(period))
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
    /** [elsewhere]: said for an account signed out of since (already said as a toast); the
     *  sheet, which was for it, closes. */
    data class Error(val words: String, val owner: AppScope? = null, val waitS: Long? = null, val elsewhere: Boolean = false) : ListeningResult<Nothing>
}

/** Account stats are held in memory only for the current verified session and history life.
 *
 *  [clearHistory]: that account's history goes, in hand if it is the account in hand (the
 *  scope at its new life), else from its folder on disk; never what is in hand for another
 *  account. [coreScope]: the session core has signed in now (its life may have moved before
 *  it is published). [say]: words for a delete's end when no sheet is there to show them. */
internal class AccountListening(
    private val currentScope: () -> AppScope?,
    private val post: suspend (AppScope, FeaturePost) -> FeatureResult,
    private val clearHistory: suspend (AppScope) -> Unit,
    private val coreScope: () -> AppScope? = currentScope,
    private val say: (String) -> Unit = {},
) {
    constructor(nexus: Nexus, clearHistory: suspend (AppScope) -> Unit, say: (String) -> Unit) :
        this({ nexus.appSession.value?.scope }, { scope, request -> nexus.postFeature(scope, request) }, clearHistory, nexus::coreSession, say)

    /**
     * P80 closing round (C2): the sheet that started one delete, while it lives. The end of that
     * delete is said by it, or else by a toast: a screen made anew (the activity recreated) did
     * not start it and is never its receiver.
     */
    class Receiver {
        @Volatile var alive = true
            private set

        fun gone() { alive = false }
    }

    data class Page(
        val scope: AppScope, val period: Int, val stats: ListeningOverview?, val words: String? = null,
        val change: ULong? = null, val span: JsonObject? = null,
    )

    private val kept = MutableStateFlow<Map<Int, Page>>(emptyMap())
    val pages: StateFlow<Map<Int, Page>> = kept
    private val screenState = MutableStateFlow(StatsScreenState())
    val state: StateFlow<StatsScreenState> = screenState.asStateFlow()
    private val sent = MutableStateFlow(0L)
    val uploads = sent.asStateFlow()

    fun open(period: Int, candidates: StatsCandidates = StatsCandidates()) {}
    fun selectPeriod(period: Int) {}
    fun hide() {}
    fun restore(period: Int, candidates: StatsCandidates = StatsCandidates()) {}
    fun leave() {}
    fun boundary() {}
    fun refresh(force: Boolean) {}
    fun updateCandidates(candidates: StatsCandidates) {}
    fun calendarChanged() {}
    fun appBackgrounded() {}
    fun appForegrounded() {}
    fun accessChanged() {}
    fun shutdown() {}

    fun eventsSent() { sent.update { it + 1 } }
    private val reading = Mutex()
    private val random by lazy { SecureRandom() }

    @Synchronized
    fun sessionChanged(scope: AppScope?) {
        if (kept.value.values.any { it.scope != scope }) kept.value = emptyMap()
    }

    @Synchronized
    private fun save(page: Page) {
        if (currentScope() != page.scope) return
        kept.value = kept.value + (page.period to page)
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

    suspend fun read(
        scope: AppScope, period: Int, checkRevision: Boolean = false,
    ): ListeningResult<ListeningOverview> = reading.withLock {
        val span = StatsCalendar().span(period)
        val cached = kept.value[period]?.takeIf { it.scope == scope && it.span == span }
        suspend fun fetch() = inBackground {
            if (checkRevision && cached?.change != null && cached.stats != null) {
                val reply = fetchStats(scope)
                val revision = step(scope, "read_revision") { put("answer", reply) }
                val observed = revision["change"]?.jsonPrimitive?.content?.toULongOrNull()
                if (observed != null && observed <= cached.change) {
                    if (cached.words != null) save(cached.copy(words = null))
                    return@inBackground ListeningResult.Done(cached.stats)
                }
            }
            val command = step(scope, "overview") { put("span", span) }
            val answer = send(scope, command, invalid = StatsWords["unavailable"])
            val replied = step(scope, "read_overview") { put("answer", answer) }
            val stats = Json.decodeFromJsonElement<ListeningOverview>(JsonObject(replied - "change"))
            save(Page(scope, period, stats, change = replied["change"]?.jsonPrimitive?.content?.toULongOrNull(), span = span))
            ListeningResult.Done(stats)
        }
        var outcome = fetch()
        val wait = (outcome as? ListeningResult.Error)?.waitS
        if (wait != null && wait in 0L..2L && currentScope() == scope) {
            delay(maxOf(300, wait * 1_000))
            if (currentScope() == scope) outcome = fetch()
        }
        if (outcome is ListeningResult.Error) save(
            cached?.copy(words = outcome.words) ?: Page(scope, period, null, outcome.words),
        )
        outcome
    }

    /**
     * P80 N2 (C61 K6, K7, L2): deletes the history of the account `scope` is for, and says how it
     * ended, for that account. Runs to its end whatever happens to its caller (the screen left,
     * the app frozen behind the browser): every wait in it is bounded by core's own limits, and
     * the end is core's (the delete's answer, or core's reconciliation of a lost one), said by
     * the bridge's `shown`:
     * - done, still signed in to it (Offline or not): its history goes and the sheet closes;
     * - done, signed out since: said for that account as a toast; its history on disk goes;
     * - not known, or nothing deleted: said so, on the sheet (a toast if none is there).
     */
    suspend fun delete(scope: AppScope, password: String, receiver: Receiver? = null): ListeningResult<AppScope> = withContext(NonCancellable) {
        val result = inBackground { deleteSaid(scope, password) }
        val heard = receiver?.alive == true
        if (!heard && result is ListeningResult.Error && !result.elsewhere) say(result.words)
        if (!heard && result is ListeningResult.Done) say(StatsWords["deleted"])
        result
    }

    private suspend fun deleteSaid(scope: AppScope, password: String): ListeningResult<AppScope> {
        val stats = try {
            fetchStats(scope, unreachableNotDeleted = true)
        } catch (error: ListeningFailure) {
            val now = currentScope()
            if (now != null && now.sameSession(scope) && now != scope) {
                clearHistory(now)
                empty(now)
                return ListeningResult.Error("Your listening history was already deleted.", now)
            }
            return said(scope, if (error.unreachable) kind("unreachable") else notDone(error.words), error.waitS)
        }
        val plan = buildJsonObject {
            put("stats", stats)
            put("action", random.nextLong().ushr(1).coerceAtLeast(1))
        }
        var waitS: Long? = null
        val outcome: JsonObject = try {
            val grant = step(scope, "grant") { put("delete", plan); put("password", password) }
            val granted = send(scope, grant, unreachableNotDeleted = true)
            val spend = step(scope, "spend") { put("delete", plan); put("answer", granted) }
            val request = FeaturePost.read(spend) ?: throw ListeningFailure(INVALID)
            when (val answer = post(scope, request)) {
                is FeatureResult.Checked -> {
                    val answered = buildJsonObject { put("status", answer.status); put("body", answer.body) }
                    val confirmation = step(scope, "confirm") { put("delete", plan); put("answer", answered) }
                    done(confirmation["life"]?.jsonPrimitive?.longOrNull ?: throw ListeningFailure(INVALID))
                }
                is FeatureResult.Done -> done(answer.life)
                FeatureResult.NotYet -> kind("not_yet")
                FeatureResult.Unsure -> kind("unsure")
                FeatureResult.Unreachable, FeatureResult.NoRoom -> kind("unreachable")
                FeatureResult.Invalid, FeatureResult.NotAvailable -> notDone(INVALID)
                FeatureResult.Stopped, FeatureResult.HelloPending -> notDone(STOPPED)
            }
        } catch (failure: ListeningFailure) {
            waitS = failure.waitS
            if (failure.unreachable) kind("unreachable") else notDone(failure.words)
        }
        return said(scope, outcome, waitS)
    }

    /** The bridge's words for how the delete ended (`shown`), and that account's history cleared
     *  if it was done. */
    private suspend fun said(scope: AppScope, outcome: JsonObject, waitS: Long?): ListeningResult<AppScope> {
        val signedIn = coreScope()?.sameSession(scope) == true
        val shown = step(scope, "shown") { put("outcome", outcome); put("signed_in", signedIn) }
        val words = shown.getValue("words").jsonPrimitive.content
        val life = (outcome["life"] as? JsonPrimitive)?.longOrNull
        // The session at the life the delete moved it to, or later if core is already past it.
        val atLife = life?.let { done ->
            coreScope()?.takeIf { now -> now.sameSession(scope) && ((now.life as? JsonPrimitive)?.longOrNull ?: 0) >= done }
                ?: AppScope(JsonObject(scope.wire + ("life" to JsonPrimitive(done))))
        }
        if (shown["clear"]?.jsonPrimitive?.boolean == true && atLife != null) clearHistory(atLife)
        return when (shown.getValue("shown").jsonPrimitive.content) {
            "deleted" -> {
                val now = currentScope()?.takeIf { it.sameSession(scope) }
                if (now != null) empty(now)
                if (atLife != null) empty(atLife)
                ListeningResult.Done(atLife ?: scope)
            }
            "signed_out" -> {
                say(words)
                ListeningResult.Error(words, elsewhere = true)
            }
            else -> ListeningResult.Error(words, waitS = waitS)
        }
    }

    private fun done(life: Long) = buildJsonObject { put("kind", "done"); put("life", life) }
    private fun kind(kind: String) = buildJsonObject { put("kind", kind) }
    private fun notDone(words: String) = buildJsonObject { put("kind", "not_done"); put("words", words) }

    private suspend fun fetchStats(scope: AppScope, unreachableNotDeleted: Boolean = false): JsonObject =
        send(scope, step(scope, "stats"), unreachableNotDeleted = unreachableNotDeleted)

    /** A read or a step of a delete before anything is written. `unreachableNotDeleted`: a delete's
     *  step, whose "not reached" is said as nothing deleted. A delete's spend is not sent here. */
    private suspend fun send(scope: AppScope, command: JsonObject, invalid: String = INVALID, unreachableNotDeleted: Boolean = false): JsonObject {
        val request = FeaturePost.read(command) ?: throw ListeningFailure(INVALID)
        return when (val answer = post(scope, request)) {
            is FeatureResult.Checked -> buildJsonObject { put("status", answer.status); put("body", answer.body) }
            FeatureResult.Invalid, FeatureResult.NotAvailable, FeatureResult.Unsure, FeatureResult.NotYet, is FeatureResult.Done ->
                throw ListeningFailure(invalid)
            FeatureResult.Stopped, FeatureResult.HelloPending -> throw ListeningFailure(STOPPED)
            FeatureResult.Unreachable, FeatureResult.NoRoom -> throw ListeningFailure(StatsWords["unreachable"], unreachable = unreachableNotDeleted)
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

    private class ListeningFailure(val words: String, val waitS: Long? = null, val unreachable: Boolean = false) : Exception()

    private companion object {
        const val INVALID = "Your Nexus server couldn't complete this action. Try again."
        const val STOPPED = "Sign in again or turn off Offline mode to continue."
    }
}
