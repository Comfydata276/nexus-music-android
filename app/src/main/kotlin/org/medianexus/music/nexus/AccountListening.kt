package org.medianexus.music.nexus

import android.os.SystemClock
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.ui.stats.StatsView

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
    fun localWallMillis(at: Instant): Long =
        at.atZone(zone).toLocalDateTime().toInstant(ZoneOffset.UTC).toEpochMilli()

    fun span(period: Int): JsonObject {
        val result = Core.nexusStats(buildJsonObject {
            put("step", "span")
            put("period", period)
            put("local_ms", localWallMillis(now))
        }).jsonObject
        val span = result.getValue("span").jsonObject
        if (result.getValue("unbounded").jsonPrimitive.boolean) return span
        return JsonObject(span.mapValues { (_, value) ->
            val wall = value.jsonPrimitive.long
            val start = Instant.ofEpochMilli(wall).atOffset(ZoneOffset.UTC).toLocalDate()
            JsonPrimitive(start.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0))
        })
    }

    /** Single clock-and-zone sample for LBQ transitions (`utc_ms`, signed `offset_min`, and
     *  zone-resolved `span` all from the exact same instant). */
    fun live(period: Int): JsonObject = buildJsonObject {
        val zoned = now.atZone(zone)
        put("page", "stats")
        put("period", period)
        put("utc_ms", now.toEpochMilli())
        put("offset_min", zoned.offset.totalSeconds / 60)
        put("span", span(period))
    }

    /** Single clock-and-zone sample for the December 2026 child route. */
    fun liveDecember(openingVisit: Boolean = false): JsonObject = buildJsonObject {
        val zoned = now.atZone(zone)
        put("page", "december")
        put("utc_ms", now.toEpochMilli())
        put("offset_min", zoned.offset.totalSeconds / 60)
        if (openingVisit) put("opening_visit", true)
    }

    /** Milliseconds until the next real local midnight in [zone]. */
    fun nextMidnightDelayMs(): Long {
        val tomorrow = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
        return (tomorrow.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(1L)
    }

    fun filters(firstMs: Long?): List<Pair<String, Int>> = Json.decodeFromJsonElement(
        Core.nexusStats(buildJsonObject {
            put("step", "filters")
            put("local_ms", localWallMillis(now))
            firstMs?.let { put("first_local_ms", localWallMillis(Instant.ofEpochMilli(it)).coerceAtLeast(0)) }
        }),
    )
}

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

internal data class DecemberEntryState(
    val shown: Boolean = false, val label: String? = null, val note: String? = null, val nextBoundaryMs: Long? = null,
)

internal data class DecemberScreenState(
    val owner: Long = 0L, val source: Long = 0L, val generation: Long = 0L, val sequence: Long = 0L,
    val revision: Long = 0L, val scope: AppScope? = null, val status: String = "cleared",
    val viewJson: JsonObject? = null, val withdrawn: Boolean = false,
)

internal sealed interface ListeningResult<out T> {
    data class Done<T>(val value: T) : ListeningResult<T>
    /** [elsewhere]: said for an account signed out of since (already said as a toast); the
     *  sheet, which was for it, closes. */
    data class Error(val words: String, val owner: AppScope? = null, val waitS: Long? = null, val elsewhere: Boolean = false) : ListeningResult<Nothing>
}

/**
 * Account listening adapter:
 * - Reads are owned by the shared native LBQ `ReadQueue` (one per `(backend, account)` across
 *   sessions, route changes, hide/restore, midnight boundaries, and retries).
 * - One-action history deletion (`delete`) stays separate on `Core.nexusListening`.
 */
internal class AccountListening(
    private val currentScope: () -> AppScope?,
    private val post: suspend (AppScope, FeaturePost) -> FeatureResult,
    private val clearHistory: suspend (AppScope) -> Unit,
    private val coreScope: () -> AppScope? = currentScope,
    private val say: (String) -> Unit = {},
    private val postStats: suspend (AppScope, FeaturePost, StatsAttempt) -> FeatureResult = { s, r, _ -> post(s, r) },
    private val machineId: () -> Long = { 0L },
    private val offlineFlag: () -> Boolean = { false },
    private val revokeCall: (owner: Long, callId: Long) -> Unit = { _, _ -> },
    private val clockNow: () -> Instant = Instant::now,
    private val zoneNow: () -> ZoneId = ZoneId::systemDefault,
    private val elapsedNow: () -> Long = {
        try { SystemClock.elapsedRealtime() } catch (_: RuntimeException) { System.nanoTime() / 1_000_000L }
    },
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(nexus: Nexus, clearHistory: suspend (AppScope) -> Unit, say: (String) -> Unit) :
        this(
            currentScope = { nexus.appSession.value?.scope },
            post = { scope, request -> nexus.postFeature(scope, request) },
            clearHistory = clearHistory,
            coreScope = nexus::coreSession,
            say = say,
            postStats = { scope, request, attempt -> nexus.postFeature(scope, request, stats = attempt) },
            machineId = nexus::statsMachine,
            offlineFlag = nexus::statsOffline,
            revokeCall = nexus::revokeStats,
        )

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

    private val screenState = MutableStateFlow(StatsScreenState())
    val state: StateFlow<StatsScreenState> = screenState.asStateFlow()

    private val decemberEntryFlow = MutableStateFlow(DecemberEntryState())
    val decemberEntry: StateFlow<DecemberEntryState> = decemberEntryFlow.asStateFlow()

    private val decemberScreen = MutableStateFlow(DecemberScreenState())
    val decemberState: StateFlow<DecemberScreenState> = decemberScreen.asStateFlow()

    private val decemberRevocations = MutableStateFlow(0L to 0L)
    val decemberInvalidated: StateFlow<Pair<Long, Long>> = decemberRevocations.asStateFlow()
    private val nextVisitId = java.util.concurrent.atomic.AtomicLong(1L)
    fun newVisit(): Long = nextVisitId.getAndIncrement()
    @Volatile private var placeWatermark: (() -> Long)? = null
    fun bindPlaceWatermark(read: (() -> Long)?) {
        synchronized(routeLock) { placeWatermark = read; decemberRevocations.update { (seq, _) -> seq to 0L } }
    }
    private fun currentPlaceCutoff(): Long = placeWatermark?.invoke() ?: Long.MAX_VALUE
    private fun invalidateDecemberRoute(beforePlaceId: Long = currentPlaceCutoff()) {
        decemberRevocations.update { (seq, prev) -> (seq + 1L) to maxOf(prev, beforePlaceId) }
    }

    private val sent = MutableStateFlow(0L)
    val uploads = sent.asStateFlow()

    fun eventsSent() { sent.update { it + 1 } }

    private val random by lazy { SecureRandom() }
    private val workers = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val routeLock = Any()

    // Active visible route state (mutated synchronously on route actions under `routeLock`).
    private var activeOwner: Long = 0L
    private var activeSource: Long = 0L
    private var activeGeneration: Long = 0L
    private var activeSequence: Long = 0L
    private var activePage: String? = null
    private var activePeriod: Int? = null
    private var activeVisible: Boolean = false
    private var activeScope: AppScope? = null
    private var activeVisit: Long = 0L
    private var activePlaceId: Long = -1L
    private var lastEligibleScope: AppScope? = null
    private var activeOwnerPerson: String? = null
    private var prefetchOwner: Long = 0L
    private var prefetchSource: Long = 0L
    private var prefetchScope: AppScope? = null
    private var rememberedFirstMs: Pair<AppScope, Long>? = null
    private var decemberEntryToken: Long = 0L
    private var decemberEntryScope: AppScope? = null
    @Volatile private var latestCandidates: StatsCandidates = StatsCandidates()
    private var activeCandidatesRev: Long = 0L

    // Independent per-(owner, token) wait timers, retained attempt retire hooks, and midnight timer.
    private val timers = ConcurrentHashMap<Pair<Long, Long>, Job>()
    private val pendingAttempts = ConcurrentHashMap<Triple<Long, Long, Long>, () -> Unit>()
    @Volatile private var midnightJob: Job? = null
    @Volatile private var stopped: Boolean = false

    /** Test-only barrier hook called immediately after native `current` guard returns `allowed = true`,
     *  wrapping the final publication block so concurrency tests can pause an older projection deterministically. */
    @Volatile internal var aroundPublishForTests: ((
        owner: Long,
        source: Long,
        generation: Long,
        sequence: Long,
        revision: Long,
        status: String,
        publish: () -> Unit,
    ) -> Unit)? = null

    @Volatile internal var clockNowForTests: (() -> Instant)? = null
    @Volatile internal var zoneNowForTests: (() -> ZoneId)? = null
    @Volatile internal var aroundEntryPublishForTests: ((DecemberEntryState, () -> Unit) -> Unit)? = null
    @Volatile internal var beforeProjectForTests: ((page: String, generation: Long, proceed: () -> Unit) -> Unit)? = null
    @Volatile internal var aroundDispatchForTests: ((JsonObject, () -> Unit) -> Unit)? = null

    private fun calendar(): StatsCalendar = StatsCalendar(
        clockNowForTests?.invoke() ?: clockNow(),
        zoneNowForTests?.invoke() ?: zoneNow(),
    )

    private fun liveFor(owner: Long, source: Long): JsonObject? {
        val (page, period) = synchronized(routeLock) {
            when {
                activeOwner == owner -> if (activeVisible) (activePage to activePeriod) else (null to null)
                prefetchOwner == owner && prefetchSource == source -> "stats" to 0
                else -> null to null
            }
        }
        return when (page) {
            "december" -> calendar().liveDecember(openingVisit = false)
            "stats" -> period?.let { calendar().live(it) }
            else -> null
        }
    }

    private fun isVisibleRoute(owner: Long, source: Long): Boolean = synchronized(routeLock) {
        activeVisible && activeOwner == owner && activeSource == source
    }

    private fun attachFields(builder: kotlinx.serialization.json.JsonObjectBuilder, checkPublished: Boolean = true) {
        builder.put("machine", machineId())
        builder.put("offline_here", offlineFlag())
        builder.put("check_published", checkPublished)
        currentScope()?.let { builder.put("published_scope", it.wire) }
    }

    private fun nativeStats(step: String, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        Core.nexusStats(buildJsonObject {
            put("step", step)
            build()
        }).jsonObject

    private fun clearDisplayed(keepFirstForScope: AppScope? = null) {
        activeSequence = 0L
        val keptFirst = rememberedFirstMs?.takeIf { it.first == keepFirstForScope }?.second
        screenState.value = StatsScreenState(
            owner = activeOwner,
            source = activeSource,
            generation = activeGeneration,
            scope = keepFirstForScope,
            period = if (activeVisible) activePeriod else null,
            status = "cleared",
            firstMs = keptFirst,
        )
    }

    private fun resetDecemberLocked(
        withdrawn: Boolean, sendReset: Boolean = false, keepScope: AppScope? = null, beforePlaceId: Long = currentPlaceCutoff(),
    ): JsonObject? {
        val owner = activeOwner
        val source = activeSource
        if (withdrawn) {
            activeOwner = 0L; activeSource = 0L; activeGeneration = 0L; activeOwnerPerson = null
            activePage = null; activePeriod = null; activeVisible = false; activeScope = null; activeVisit = 0L; activePlaceId = -1L
            disarmMidnightLocked()
            invalidateDecemberRoute(beforePlaceId)
        }
        activeSequence = 0L
        decemberScreen.value = DecemberScreenState(
            owner = if (withdrawn) 0L else owner, source = if (withdrawn) 0L else source, generation = activeGeneration,
            scope = keepScope, status = "cleared", viewJson = null, withdrawn = withdrawn,
        )
        if (!sendReset || owner == 0L || source == 0L) return null
        return safe { nativeStats(if (withdrawn) "close" else "reset") { put("owner", owner); put("source", source) } }
            ?.also { if (!withdrawn) activeGeneration = it["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration }
    }

    private fun clearDecemberEntryLocked() {
        decemberEntryToken += 1L
        decemberEntryScope = null
        decemberEntryFlow.value = DecemberEntryState()
    }

    private fun evaluateDecemberEntry(): DecemberEntryState {
        val (token, expectedScope, eligible) = synchronized(routeLock) {
            val tok = ++decemberEntryToken
            val scope = currentScope()
            Triple(tok, scope, !stopped && machineId() != 0L && scope != null)
        }
        val now = clockNowForTests?.invoke() ?: clockNow()
        val zone = zoneNowForTests?.invoke() ?: zoneNow()
        val res = if (!eligible) null else safe {
            nativeStats("december_entry") {
                attachFields(this); put("utc_ms", now.toEpochMilli())
                put("offset_min", now.atZone(zone).offset.totalSeconds / 60)
            }
        }
        val next = if (res == null) DecemberEntryState() else DecemberEntryState(
            shown = res["kind"]?.jsonPrimitive?.contentOrNull == "shown",
            label = res["label"]?.jsonPrimitive?.contentOrNull,
            note = res["note"]?.jsonPrimitive?.contentOrNull,
            nextBoundaryMs = res["next_boundary_ms"]?.jsonPrimitive?.longOrNull,
        )
        val publish = {
            synchronized(routeLock) {
                if (!stopped && decemberEntryToken == token && currentScope() == expectedScope) {
                    decemberEntryScope = if (next.shown) expectedScope else null
                    decemberEntryFlow.value = next
                    if (!next.shown) invalidateDecemberRoute()
                }
            }
        }
        val hook = aroundEntryPublishForTests
        if (hook != null) hook(next, publish) else publish()
        return decemberEntryFlow.value
    }

    private fun attachOwnerLocked(scope: AppScope, extraEffects: MutableList<JsonObject>): Boolean {
        if (activeOwner != 0L && activeSource != 0L) {
            val oldOwner = activeOwner; val oldSource = activeSource
            safe { extraEffects += nativeStats("close") { put("owner", oldOwner); put("source", oldSource) }.effectsArray() }
        }
        val attached = safe { nativeStats("attach") { attachFields(this) } } ?: return false
        val owner = attached["owner"]?.jsonPrimitive?.longOrNull ?: 0L
        val source = attached["source"]?.jsonPrimitive?.longOrNull ?: 0L
        if (owner == 0L || source == 0L) {
            activeOwner = 0L; activeSource = 0L; activeGeneration = 0L; activeOwnerPerson = null
            return false
        }
        activeOwner = owner; activeSource = source; activeOwnerPerson = scope.person
        activeGeneration = attached["generation"]?.jsonPrimitive?.longOrNull ?: 0L
        activeCandidatesRev = attached["candidates_rev"]?.jsonPrimitive?.longOrNull ?: 0L
        extraEffects += attached.effectsArray()
        return true
    }

    private fun armMidnightLocked() {
        midnightJob?.cancel()
        if (stopped || !activeVisible || activeOwner == 0L || activeSource == 0L) { midnightJob = null; return }
        val cal = calendar()
        val nowMs = (clockNowForTests?.invoke() ?: clockNow()).toEpochMilli()
        val boundaryDelay = decemberEntryFlow.value.nextBoundaryMs?.let { (it - nowMs).coerceAtLeast(1L) }
        val delayMs = boundaryDelay?.let { minOf(cal.nextMidnightDelayMs(), it) } ?: cal.nextMidnightDelayMs()
        midnightJob = workers.launch { delay(delayMs); boundary() }
    }

    private fun disarmMidnightLocked() {
        midnightJob?.cancel()
        midnightJob = null
    }

    private fun armMidnight() { synchronized(routeLock) { armMidnightLocked() } }

    private fun retirePrefetchLocked(): JsonObject? {
        if (activeOwner != 0L || prefetchOwner == 0L || prefetchSource == 0L) return null
        val owner = prefetchOwner
        val source = prefetchSource
        prefetchOwner = 0L
        prefetchSource = 0L
        prefetchScope = null
        return safe {
            nativeStats("retire_prefetch") {
                put("owner", owner)
                put("source", source)
            }
        }
    }

    /** Distinct non-visible sign-in prefetch for Today only: refuses if any visible route event
     *  has occurred or an owner is hidden; never touches `screenState`; revoked immediately if a
     *  visible route opens or taps a period. */
    fun prefetch(scope: AppScope) {
        if (stopped || machineId() == 0L || currentScope() != scope) return
        val out = synchronized(routeLock) {
            if (activeOwner != 0L) return@synchronized null
            val res = safe {
                nativeStats("prefetch") {
                    attachFields(this)
                    put("live", calendar().live(0))
                }
            } ?: return@synchronized null
            if (res["allowed"]?.jsonPrimitive?.booleanOrNull != true) return@synchronized null
            val owner = res["owner"]?.jsonPrimitive?.longOrNull ?: 0L
            val source = res["source"]?.jsonPrimitive?.longOrNull ?: 0L
            if (owner != 0L && source != 0L) {
                prefetchOwner = owner
                prefetchSource = source
                prefetchScope = scope
            }
            res
        } ?: return
        dispatchEffects(out)
    }

    /** First visible open, resume, or period selection from `StatsPage`. Synchronous on caller. */
    fun open(period: Int, candidates: StatsCandidates = latestCandidates, visit: Long = 0L) =
        selectVisibleRoute("stats", period, false, candidates, visit)

    /** Opens a fresh December 2026 visit on the shared `ReadQueue` (unreachable until unit 2). */
    fun openDecember(candidates: StatsCandidates = latestCandidates, visit: Long = 0L, placeId: Long = -1L) =
        selectVisibleRoute("december", null, true, candidates, visit, placeId)

    /** Restores an already-open December 2026 visit after `hide()` without reviving an invalidated visit. */
    fun restoreDecember(candidates: StatsCandidates = latestCandidates, visit: Long = 0L, placeId: Long = -1L) =
        selectVisibleRoute("december", null, false, candidates, visit, placeId)

    private fun selectVisibleRoute(page: String, period: Int?, openingVisit: Boolean, candidates: StatsCandidates, visit: Long = 0L, placeId: Long = -1L) {
        if (stopped) return
        val machine = machineId()
        val scope = currentScope()
        val out: JsonObject? = synchronized(routeLock) {
            latestCandidates = candidates
            if (machine == 0L || scope == null) {
                return@synchronized if (page == "december") resetDecemberLocked(withdrawn = true, sendReset = true)
                else { clearDisplayed(); null }
            }
            val needAttach = activeOwner == 0L || activeSource == 0L || activeOwnerPerson != scope.person
            val extraEffects = mutableListOf<JsonObject>()
            if (needAttach && !attachOwnerLocked(scope, extraEffects)) {
                return@synchronized if (page == "december") resetDecemberLocked(withdrawn = true)
                else { clearDisplayed(); null }
            }
            if (page == "stats" && !needAttach && activeVisible && activePage == "stats" &&
                activeScope == scope && activePeriod == period && activeGeneration > 0L
            ) {
                if (visit != 0L) activeVisit = visit
                return@synchronized null
            }
            val shouldRestore = needAttach || !activeVisible || activeScope != scope || activePage != page
            activeVisible = true; activePage = page; activePeriod = period; activeScope = scope; activeVisit = visit
            activePlaceId = if (page == "december") placeId else -1L
            prefetchOwner = 0L; prefetchSource = 0L; prefetchScope = null
            if (page == "stats") {
                decemberScreen.value = DecemberScreenState()
                if (rememberedFirstMs?.first != scope) rememberedFirstMs = null
            }
            val live = if (page == "december") calendar().liveDecember(openingVisit) else calendar().live(period!!)
            val result = safe {
                nativeStats(if (shouldRestore) "restore" else "want") {
                    attachFields(this); put("owner", activeOwner); put("source", activeSource); put("live", live)
                }
            } ?: return@synchronized if (page == "december") resetDecemberLocked(withdrawn = true) else null
            activeGeneration = result["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration
            if (page == "december") {
                if (result["selected"]?.jsonPrimitive?.booleanOrNull != true) resetDecemberLocked(withdrawn = true, sendReset = true)?.let { extraEffects += it.effectsArray() }
                else resetDecemberLocked(withdrawn = false, keepScope = scope)
            } else {
                clearDisplayed(keepFirstForScope = scope)
            }
            if (extraEffects.isEmpty()) result else JsonObject(result + ("effects" to JsonArray(extraEffects + result.effectsArray())))
        }
        if (page == "december") evaluateDecemberEntry()
        armMidnight()
        out?.let { dispatchEffects(it) }
    }

    /** Synchronous chip/filter tap on the main thread: advances the native queue immediately,
     *  never waiting on a suspended `postFeature`. */
    fun selectPeriod(period: Int) {
        if (stopped) return
        val out = synchronized(routeLock) {
            if (!activeVisible || activePage != "stats" || activeOwner == 0L || activeSource == 0L) {
                activePeriod = period
                return@synchronized null
            }
            if (activePeriod == period && activeGeneration > 0L) return@synchronized null
            activePeriod = period
            val scope = currentScope()
            activeScope = scope
            val live = calendar().live(period)
            val result = safe {
                nativeStats("want") {
                    attachFields(this)
                    put("owner", activeOwner)
                    put("source", activeSource)
                    put("live", live)
                }
            } ?: return@synchronized null
            activeGeneration = result["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration
            clearDisplayed(keepFirstForScope = scope)
            result
        }
        armMidnight()
        out?.let { dispatchEffects(it) }
    }

    /** Background / invisible route: clears figures immediately, suspends midnight timer, retains
     *  any outstanding drivers for terminal completion. Also retires a prefetch-only owner. */
    fun hide(visit: Long = 0L) {
        val out = synchronized(routeLock) {
            if (visit != 0L && activeVisit != visit) return@synchronized null
            disarmMidnightLocked()
            if (activeOwner == 0L && prefetchOwner != 0L && prefetchSource != 0L) {
                return@synchronized retirePrefetchLocked()
            }
            if (!activeVisible && screenState.value.status == "cleared" && decemberScreen.value.status == "cleared") return@synchronized null
            activeVisible = false
            val owner = activeOwner
            val source = activeSource
            if (activePage == "december") resetDecemberLocked(withdrawn = false, keepScope = activeScope) else clearDisplayed()
            if (owner == 0L || source == 0L) return@synchronized null
            safe {
                nativeStats("hide") {
                    put("owner", owner)
                    put("source", source)
                }
            }?.also { activeGeneration = it["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration }
        }
        out?.let { dispatchEffects(it) }
    }

    fun restore(period: Int, candidates: StatsCandidates = latestCandidates) {
        open(period, candidates)
    }

    /** Re-evaluates December entry eligibility (`december_entry`) and updates [decemberEntry]. */
    fun refreshDecemberEntry() {
        evaluateDecemberEntry()
        armMidnight()
    }

    /** Route disposed: detaches the subscriber synchronously while retaining driver terminals.
     *  When [visit] or [expectedPage] is set, ignores disposal of an outgoing route that no
     *  longer owns the shared slot (e.g. predictive Back cancel or rapid Back/reopen). */
    fun leave(expectedPage: String? = null, visit: Long = 0L) {
        val out = synchronized(routeLock) {
            if (visit != 0L && activeVisit != visit) return@synchronized null
            if (expectedPage != null && activePage != null && activePage != expectedPage) {
                return@synchronized null
            }
            disarmMidnightLocked()
            val owner = activeOwner
            val source = activeSource
            activeOwner = 0L
            activeSource = 0L
            activeGeneration = 0L
            activePage = null
            activePeriod = null
            activeVisible = false
            activeScope = null
            activeVisit = 0L
            activePlaceId = -1L
            activeOwnerPerson = null
            rememberedFirstMs = null
            clearDisplayed()
            decemberScreen.value = DecemberScreenState()
            if (owner == 0L || source == 0L) {
                return@synchronized retirePrefetchLocked()
            }
            prefetchOwner = 0L
            prefetchSource = 0L
            prefetchScope = null
            safe {
                nativeStats("close") {
                    put("owner", owner)
                    put("source", source)
                }
            }
        }
        out?.let { dispatchEffects(it) }
    }

    private fun stepActiveLocked(step: String, force: Boolean? = null): JsonObject? {
        if (!activeVisible || activeOwner == 0L || activeSource == 0L) return null
        val page = activePage
        val live = (if (page == "december") calendar().liveDecember(false) else activePeriod?.let { calendar().live(it) }) ?: return null
        val prevGen = activeGeneration
        val result = safe {
            nativeStats(step) {
                attachFields(this); put("owner", activeOwner); put("source", activeSource); put("generation", activeGeneration)
                if (force != null) put("force", force)
                put("live", live)
            }
        } ?: return null
        val nextGen = result["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration
        activeGeneration = nextGen
        if (page == "december" && result["selected"]?.jsonPrimitive?.booleanOrNull == false) {
            val close = resetDecemberLocked(withdrawn = true, sendReset = true)?.effectsArray().orEmpty()
            return if (close.isEmpty()) result else JsonObject(result + ("effects" to JsonArray(result.effectsArray() + close)))
        } else if (nextGen != prevGen) {
            if (page == "december") resetDecemberLocked(withdrawn = false, keepScope = currentScope())
            else clearDisplayed(keepFirstForScope = currentScope())
        }
        return result
    }

    /** Re-evaluates the full live key (date, offset, span, session, hold, capabilities) and
     *  reschedules midnight. Safe to call even while idle. */
    fun boundary() {
        if (stopped) return
        val out = synchronized(routeLock) { stepActiveLocked("boundary") }
        evaluateDecemberEntry()
        armMidnight()
        out?.let { dispatchEffects(it) }
    }

    /** Visible 20-second tick or upload (`force = false`) or pull-to-refresh (`force = true`). */
    fun refresh(force: Boolean) {
        if (stopped) return
        val out = synchronized(routeLock) { stepActiveLocked("refresh", force) }
        armMidnight()
        out?.let { dispatchEffects(it) }
    }

    /** Library or playlist candidates changed: bumps monotonic revision synchronously and
     *  triggers off-thread reprojection without making any network call. */
    fun updateCandidates(candidates: StatsCandidates, visit: Long = 0L) {
        if (stopped) return
        val out = synchronized(routeLock) {
            if (visit != 0L && activeVisit != visit) return@synchronized null
            if (candidates == latestCandidates) return@synchronized null
            latestCandidates = candidates
            if (!activeVisible || activeOwner == 0L || activeSource == 0L) return@synchronized null
            activeCandidatesRev += 1L
            val rev = activeCandidatesRev
            safe {
                nativeStats("candidates") {
                    put("owner", activeOwner)
                    put("source", activeSource)
                    put("revision", rev)
                }
            }
        }
        out?.let { dispatchEffects(it) }
    }

    /** The label and token belong to the exact screen that supplied this callback.
     * Native consumes its offer once, even before the new projection reaches Compose. */
    fun chooseMonth(shown: StatsScreenState, token: String) {
        val out = synchronized(routeLock) {
            if (stopped || !activeVisible || activeOwner != shown.owner || activeSource != shown.source ||
                activeGeneration != shown.generation || activePeriod != shown.period || screenState.value != shown
            ) return
            val days = shown.view?.habits?.firstOrNull() ?: return
            if (token != days.previous?.token && token != days.next?.token) return
            checkProjection(shown, token)
        }
        out?.let { dispatchEffects(it) }
    }

    private fun checkProjection(screen: StatsScreenState, token: String? = null): JsonObject? = safe {
        nativeStats(if (token == null) "current" else "month") {
            attachFields(this)
            put("owner", screen.owner)
            put("source", screen.source)
            put("generation", screen.generation)
            put("sequence", screen.sequence)
            put("revision", screen.revision)
            put("browse", screen.browse)
            if (token != null) put("token", token)
            put("live", calendar().live(checkNotNull(screen.period)))
        }
    }

    fun calendarChanged() { boundary() }

    fun appBackgrounded() { hide() }

    fun accessChanged() { boundary() }

    fun sessionChanged(session: AppSession?) {
        if (stopped) return
        val scope = session?.scope
        val ineligibleEntry = session == null || session.offline || !session.verified || !session.statsOverview || !session.statsLookback
        val out = synchronized(routeLock) {
            val scopeChanged = lastEligibleScope != null && lastEligibleScope != scope
            if (ineligibleEntry || scopeChanged) invalidateDecemberRoute()
            lastEligibleScope = if (ineligibleEntry) null else scope
            if (ineligibleEntry || decemberEntryScope != scope) clearDecemberEntryLocked()
            if (rememberedFirstMs?.first != scope) rememberedFirstMs = null
            if (activeOwner == 0L || activeSource == 0L) {
                if (prefetchOwner != 0L && prefetchSource != 0L &&
                    (scope == null || session.offline || !session.verified || !session.statsOverview || prefetchScope != scope)
                ) {
                    return@synchronized retirePrefetchLocked()
                }
                return@synchronized null
            }
            if (activePage == "december" && (scope == null || session.offline || !session.verified || !session.statsOverview || !session.statsLookback || activeScope != scope)) {
                return@synchronized resetDecemberLocked(withdrawn = true, sendReset = true)
            }
            if (scope == null || session.offline || !session.verified || !session.statsOverview || activeScope != scope) {
                val owner = activeOwner
                val source = activeSource
                activeScope = null
                clearDisplayed()
                return@synchronized safe {
                    nativeStats("reset") {
                        put("owner", owner)
                        put("source", source)
                    }
                }?.also { activeGeneration = it["generation"]?.jsonPrimitive?.longOrNull ?: activeGeneration }
            }
            null
        }
        if (!ineligibleEntry) evaluateDecemberEntry()
        out?.let { dispatchEffects(it) }
    }

    fun shutdown() {
        synchronized(routeLock) { stopped = true; clearDecemberEntryLocked(); disarmMidnightLocked() }
        synchronized(timers) { timers.values.forEach(Job::cancel); timers.clear() }
        leave()
        workers.cancel()
        // Terminal path (2): retire every retained prepare synchronously once so the native slot
        // drains even when workers.cancel() cuts off a queued coroutine before entry. Granted
        // asks still deliver transport_ended(ask) independently on the transport's finally path.
        for (retire in pendingAttempts.values.toList()) {
            retire()
        }
    }

    // ---- LBQ effect dispatcher (runs outside all native/route locks on account workers) ----

    private fun JsonObject.effectsArray(): List<JsonObject> =
        (this["effects"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun dispatchEffects(response: JsonObject) {
        val owner = response["owner"]?.jsonPrimitive?.longOrNull ?: return
        val source = response["source"]?.jsonPrimitive?.longOrNull ?: 0L
        val respGen = response["generation"]?.jsonPrimitive?.longOrNull
        val respSelected = response["selected"]?.jsonPrimitive?.booleanOrNull
        var genAdvanced = false
        var withdrew = false
        var closeOut: JsonObject? = null
        synchronized(routeLock) {
            if (respSelected == false && respGen != null && respGen >= activeGeneration &&
                activeVisible && activeOwner == owner && activeSource == source && activePage == "december"
            ) {
                if (respGen > activeGeneration) activeGeneration = respGen
                closeOut = resetDecemberLocked(withdrawn = true, sendReset = true)
                withdrew = true
            } else if (respGen != null && activeVisible && activeOwner == owner && activeSource == source && respGen > activeGeneration) {
                activeGeneration = respGen
                if (activePage == "december") resetDecemberLocked(withdrawn = false, keepScope = currentScope())
                else clearDisplayed(keepFirstForScope = currentScope())
                genAdvanced = true
            }
        }
        if (withdrew) { evaluateDecemberEntry(); closeOut?.let(::dispatchEffects) }
        if (genAdvanced) armMidnight()

        val effects = response.effectsArray()
        if (effects.isEmpty()) return

        for (effect in effects) {
            when (effect["kind"]?.jsonPrimitive?.contentOrNull) {
                "cancel_timer" -> {
                    val token = effect["token"]?.jsonPrimitive?.longOrNull ?: continue
                    synchronized(timers) { timers.remove(owner to token)?.cancel() }
                }
                "revoke" -> {
                    val callId = effect["call"]?.jsonPrimitive?.longOrNull ?: continue
                    revokeCall(owner, callId)
                }
                "wait" -> {
                    val token = effect["token"]?.jsonPrimitive?.longOrNull ?: continue
                    val dueMs = effect["due_ms"]?.jsonPrimitive?.longOrNull ?: continue
                    scheduleWait(owner, source, token, dueMs)
                }
                "prepare" -> {
                    launchPrepare(owner, source, effect)
                }
                "show" -> {
                    if (isVisibleRoute(owner, source)) {
                        val gen = effect["generation"]?.jsonPrimitive?.longOrNull ?: continue
                        val seq = effect["sequence"]?.jsonPrimitive?.longOrNull ?: continue
                        val status = effect["status"]?.jsonPrimitive?.contentOrNull ?: continue
                        val browse = effect["browse"]?.jsonPrimitive?.longOrNull ?: continue
                        handleShow(owner, source, gen, seq, browse, status)
                    }
                }
                "failure" -> {
                    val rule = effect["rule"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val reason = effect["reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    safe { android.util.Log.w("NexusStats", "stats lookback ($rule) failed: $reason") }
                }
            }
        }
    }

    private fun scheduleWait(owner: Long, source: Long, token: Long, dueMs: Long) {
        val key = owner to token
        synchronized(timers) {
            if (stopped) return
            val check = safe {
                nativeStats("installable") {
                    put("owner", owner)
                    put("token", token)
                    put("due_ms", dueMs)
                }
            }
            if (check?.get("allowed")?.jsonPrimitive?.booleanOrNull != true) return
            val job = workers.launch {
                val waitMs = (dueMs - elapsedNow()).coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs)
                val self = coroutineContext[Job]
                synchronized(timers) { if (timers[key] === self) timers.remove(key) }
                val live = liveFor(owner, source)
                val out = safe {
                    nativeStats("timer") {
                        attachFields(this)
                        put("owner", owner)
                        put("source", source)
                        put("token", token)
                        put("now_ms", elapsedNow())
                        put("live", live ?: JsonNull)
                    }
                } ?: return@launch
                dispatchEffects(out)
            }
            timers.put(key, job)?.cancel()
        }
    }

    private fun launchPrepare(owner: Long, source: Long, effect: JsonObject) {
        val generation = effect["generation"]?.jsonPrimitive?.longOrNull ?: return
        val callId = effect["call"]?.jsonPrimitive?.longOrNull ?: return
        val attemptNum = effect["attempt"]?.jsonPrimitive?.longOrNull ?: return
        val scopeObj = effect["scope"] as? JsonObject ?: return
        val path = effect["path"]?.jsonPrimitive?.contentOrNull ?: return
        val body = effect["body"]?.jsonPrimitive?.contentOrNull ?: return
        val scope = AppScope(scopeObj)

        val attempt = StatsAttempt(
            owner = owner,
            source = source,
            generation = generation,
            call = callId,
            attempt = attemptNum,
            onAdmit = { att ->
                val live = liveFor(att.owner, att.source)
                val out = safe {
                    nativeStats("admit") {
                        attachFields(this)
                        put("owner", att.owner)
                        put("source", att.source)
                        put("generation", att.generation)
                        put("call", att.call)
                        put("attempt", att.attempt)
                        put("now_ms", elapsedNow())
                        put("live", live ?: JsonNull)
                    }
                }
                if (out != null) dispatchEffects(out)
                out?.get("allowed")?.jsonPrimitive?.booleanOrNull == true
            },
            onWrite = { machine, request, ask, atMs, offline, published, att ->
                val live = liveFor(att.owner, att.source)
                val out = Core.nexusCall(buildJsonObject {
                    put("machine", machine)
                    put("offline_here", offline)
                    put("stats_write", buildJsonObject {
                        put("request", request)
                        put("ask", ask)
                        put("at_ms", atMs)
                        put("owner", att.owner)
                        put("source", att.source)
                        put("generation", att.generation)
                        put("call", att.call)
                        put("attempt", att.attempt)
                        put("now_ms", elapsedNow())
                        put("check_published", true)
                        published?.let { put("published_scope", it.wire) }
                        put("live", live ?: JsonNull)
                    })
                })
                dispatchEffects(out)
                StatsAttempt.WriteDecision(
                    allowed = out["allowed"]?.jsonPrimitive?.booleanOrNull == true,
                    withdraw = out["withdraw"]?.jsonPrimitive?.booleanOrNull == true,
                )
            },
            onTransportEnded = { ask, att ->
                val live = liveFor(att.owner, att.source)
                val out = safe {
                    nativeStats("transport_ended") {
                        attachFields(this)
                        put("ask", ask)
                        put("owner", att.owner)
                        put("source", att.source)
                        put("generation", att.generation)
                        put("call", att.call)
                        put("attempt", att.attempt)
                        put("now_ms", elapsedNow())
                        put("live", live ?: JsonNull)
                    }
                }
                if (out != null) dispatchEffects(out)
            },
        )

        // Single-submission driver terminal gate: all four paths — (1) already-stopped entry,
        // (2) synchronous retire in shutdown(), (3) normal worker result (!admitted / NoRoom /
        // Checked / Unreachable / Stopped), and (4) CoroutineStart.ATOMIC finally — claim
        // `driverDoneSent` via compareAndSet(false, true) so driver_done/no_room fires at most once.
        val attemptKey = Triple(owner, callId, attemptNum)
        val driverDoneSent = AtomicBoolean(false)
        fun sendDriverDoneOnce(result: FeatureResult) {
            if (!driverDoneSent.compareAndSet(false, true)) return
            pendingAttempts.remove(attemptKey)
            submitDriverDone(attempt, result)
        }

        // Register for terminal path (2) (shutdown()) before checking `stopped` or launching.
        pendingAttempts[attemptKey] = { sendDriverDoneOnce(FeatureResult.Stopped) }
        // Terminal path (1): prepare arrived after shutdown() set `stopped`.
        if (stopped) {
            sendDriverDoneOnce(FeatureResult.Stopped)
            return
        }

        workers.launch(start = CoroutineStart.ATOMIC) {
            try {
                if (stopped || driverDoneSent.get()) return@launch
                val admitted = attempt.onAdmit(attempt)
                if (!admitted) {
                    // Terminal path (3a): admission refused.
                    sendDriverDoneOnce(FeatureResult.Stopped)
                    return@launch
                }
                val result = try {
                    postStats(scope, FeaturePost(path, body), attempt)
                } catch (_: CancellationException) {
                    FeatureResult.Stopped
                } catch (_: Exception) {
                    FeatureResult.Unreachable
                }
                if (result is FeatureResult.NoRoom) {
                    // Terminal path (3b): no_room claims the same AtomicBoolean gate as driver_done.
                    if (driverDoneSent.compareAndSet(false, true)) {
                        pendingAttempts.remove(attemptKey)
                        val live = liveFor(owner, source)
                        val out = safe {
                            nativeStats("no_room") {
                                attachFields(this)
                                put("owner", owner)
                                put("source", source)
                                put("generation", generation)
                                put("call", callId)
                                put("attempt", attemptNum)
                                put("now_ms", elapsedNow())
                                put("live", live ?: JsonNull)
                            }
                        }
                        if (out != null) dispatchEffects(out)
                    }
                } else {
                    if (result is FeatureResult.HelloPending || result is FeatureResult.NotAvailable) {
                        boundary()
                    }
                    // Terminal path (3c): normal Checked / Unreachable / Stopped driver_done.
                    sendDriverDoneOnce(result)
                }
            } finally {
                // Terminal path (4): fallback on cancellation/throw if paths (1)-(3) did not win.
                sendDriverDoneOnce(FeatureResult.Stopped)
            }
        }
    }

    private fun submitDriverDone(attempt: StatsAttempt, result: FeatureResult) {
        val live = liveFor(attempt.owner, attempt.source)
        val out = safe {
            nativeStats("driver_done") {
                attachFields(this)
                put("owner", attempt.owner)
                put("source", attempt.source)
                put("generation", attempt.generation)
                put("call", attempt.call)
                put("attempt", attempt.attempt)
                put("now_ms", elapsedNow())
                when (result) {
                    is FeatureResult.Checked -> {
                        put("status", result.status)
                        put("body", result.body)
                    }
                    FeatureResult.Unreachable -> put("transport", "unreachable")
                    else -> put("transport", "stopped")
                }
                put("live", live ?: JsonNull)
            }
        }
        if (out != null) {
            val hook = aroundDispatchForTests
            if (hook != null) hook(out) { dispatchEffects(out) } else dispatchEffects(out)
        }
    }

    private data class ShowSnapshot(
        val page: String,
        val scope: AppScope?,
        val period: Int?,
        val rev: Long,
        val cands: StatsCandidates,
    )

    private fun handleShow(owner: Long, source: Long, generation: Long, sequence: Long, browse: Long, status: String) {
        val snap = synchronized(routeLock) {
            if (!activeVisible || activeOwner != owner || activeSource != source || activeGeneration != generation || sequence < activeSequence) {
                return@synchronized null
            }
            val page = activePage ?: "stats"
            if (status == "cleared") {
                if (page == "december") resetDecemberLocked(withdrawn = decemberScreen.value.withdrawn, keepScope = currentScope())
                else clearDisplayed(keepFirstForScope = currentScope())
                activeSequence = sequence
                return@synchronized null
            }
            val period = if (page == "december") null else activePeriod ?: return@synchronized null
            ShowSnapshot(
                page = page,
                scope = activeScope ?: currentScope(),
                period = period,
                rev = activeCandidatesRev,
                cands = latestCandidates,
            )
        } ?: return
        val page = snap.page
        val scope = snap.scope
        val period = snap.period
        val rev = snap.rev
        val cands = snap.cands

        workers.launch(Dispatchers.Default) {
            val cal = calendar()
            val live = if (page == "december") cal.liveDecember(false) else cal.live(period!!)
            var projected: JsonObject? = null
            val callProject = {
                projected = safe {
                    nativeStats("project") {
                        attachFields(this)
                        put("owner", owner)
                        put("source", source)
                        put("generation", generation)
                        put("sequence", sequence)
                        put("revision", rev)
                        put("browse", browse)
                        put("artists", buildJsonArray {
                            for ((id, name) in cands.artists) add(buildJsonObject { put("id", id); put("name", name) })
                        })
                        put("albums", buildJsonArray {
                            for ((id, title, artist) in cands.albums) add(buildJsonObject {
                                put("id", id); put("title", title); put("artist", artist)
                            })
                        })
                        put("playlists", buildJsonArray {
                            for ((id, name) in cands.playlists) add(buildJsonObject { put("id", id); put("name", name) })
                        })
                        put("live", live)
                    }
                }
            }
            val projectHook = beforeProjectForTests
            if (projectHook != null) projectHook(page, generation, callProject) else callProject()
            val projectedOut = projected ?: return@launch
            dispatchEffects(projectedOut)
            val proj = projectedOut["projection"] as? JsonObject ?: return@launch
            if (proj["browse"]?.jsonPrimitive?.longOrNull != browse) return@launch
            var projStatus = proj["status"]?.jsonPrimitive?.contentOrNull ?: "cleared"
            var projWords = proj["words"]?.jsonPrimitive?.contentOrNull
            val projPeriod = if (page == "december") null else (proj["period"]?.jsonPrimitive?.intOrNull ?: period!!)
            val legacyOverview = proj["legacy_overview"]?.jsonPrimitive?.booleanOrNull == true
            val decemberViewJson = if (page == "december") proj["view"] as? JsonObject else null
            val view = if (page == "december") null else try {
                (proj["view"] as? JsonObject)?.let { StatsView.fromCoreJson(it, legacyOverview) }
            } catch (_: SerializationException) {
                projStatus = "error"
                projWords = StatsWords["unavailable"]
                null
            }
            val range = proj["range"] as? JsonObject

            val firstMs = if (page == "december") null else view?.firstMs ?: synchronized(routeLock) {
                rememberedFirstMs?.takeIf { it.first == scope }?.second
            }
            var filterChips = if (page == "december") emptyList() else decodeChips(proj["filters"] as? JsonArray)
            if (page != "december" && view?.firstMs != null) {
                val firstLocalMs = cal.localWallMillis(Instant.ofEpochMilli(view.firstMs)).coerceAtLeast(0L)
                val filterOut = safe {
                    nativeStats("projection_filters") {
                        attachFields(this)
                        put("owner", owner)
                        put("source", source)
                        put("generation", generation)
                        put("sequence", sequence)
                        put("revision", rev)
                        put("browse", browse)
                        put("first_ms", view.firstMs)
                        put("first_local_ms", firstLocalMs)
                        put("live", calendar().live(projPeriod!!))
                    }
                }
                if (filterOut != null) {
                    dispatchEffects(filterOut)
                    if (filterOut["allowed"]?.jsonPrimitive?.booleanOrNull != true) return@launch
                    filterChips = decodeChips(filterOut["filters"] as? JsonArray)
                }
            } else if (page != "december" && firstMs != null) {
                val interim = safe { cal.filters(firstMs) }
                if (!interim.isNullOrEmpty()) {
                    filterChips = if (projPeriod!! >= 1000 && interim.none { it.second == projPeriod }) {
                        interim + (projPeriod.toString() to projPeriod)
                    } else {
                        interim
                    }
                }
            }

            if (page == "december") {
                // Final current guard immediately before publishing to UI state.
                val guard = safe {
                    nativeStats("current") {
                        attachFields(this)
                        put("owner", owner)
                        put("source", source)
                        put("generation", generation)
                        put("sequence", sequence)
                        put("revision", rev)
                        put("browse", browse)
                        put("live", calendar().liveDecember(false))
                    }
                } ?: return@launch
                dispatchEffects(guard)
                if (guard["allowed"]?.jsonPrimitive?.booleanOrNull != true) return@launch

                val publish = {
                    synchronized(routeLock) {
                        if (
                            !activeVisible ||
                            activePage != page ||
                            activeOwner != owner ||
                            activeSource != source ||
                            activeGeneration != generation ||
                            activeScope != scope ||
                            currentScope() != scope ||
                            activeCandidatesRev != rev ||
                            sequence < activeSequence
                        ) return@synchronized
                        activeSequence = sequence
                        decemberScreen.value = DecemberScreenState(
                            owner = owner, source = source, generation = generation, sequence = sequence,
                            revision = rev, scope = scope, status = projStatus, viewJson = decemberViewJson, withdrawn = false,
                        )
                    }
                }
                val hook = aroundPublishForTests
                if (hook != null) hook(owner, source, generation, sequence, rev, projStatus, publish) else publish()
                return@launch
            }

            val next = StatsScreenState(
                owner = owner, source = source, generation = generation, sequence = sequence,
                revision = rev, browse = browse, scope = scope, period = projPeriod,
                status = projStatus, words = projWords, view = view, filters = filterChips,
                firstMs = firstMs, range = range,
            )
            fun publish() {
                // Accept the links and their screen together with respect to a month tap.
                // The native call returns effects, which we dispatch after unlocking.
                val guard = synchronized(routeLock) {
                    if (
                        !activeVisible ||
                        activePage != page ||
                        activeOwner != owner ||
                        activeSource != source ||
                        activeGeneration != generation ||
                        activeScope != scope ||
                        currentScope() != scope ||
                        activePeriod != projPeriod ||
                        activeCandidatesRev != rev ||
                        sequence < activeSequence
                    ) return
                    val result = checkProjection(next) ?: return
                    if (result["allowed"]?.jsonPrimitive?.booleanOrNull == true && currentScope() == scope) {
                        activeSequence = sequence
                        if (scope != null && view?.firstMs != null) rememberedFirstMs = scope to view.firstMs
                        screenState.value = next
                    }
                    result
                }
                dispatchEffects(guard)
            }
            val hook = aroundPublishForTests
            if (hook == null) {
                publish()
            } else {
                // The barrier must be able to pause an approved result while a newer
                // result publishes. Never wait on it under routeLock.
                val preflight = checkProjection(next) ?: return@launch
                dispatchEffects(preflight)
                if (preflight["allowed"]?.jsonPrimitive?.booleanOrNull == true) {
                    hook(owner, source, generation, sequence, rev, projStatus, ::publish)
                }
            }
        }
    }

    private fun decodeChips(array: JsonArray?): List<Pair<String, Int>> =
        array.orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val p = obj["period"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            label to p
        }

    // ---- One-action history deletion (`Core.nexusListening`, kept separate from reads) ----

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
                val placeCutoff = currentPlaceCutoff()
                clearHistory(now)
                resetAfterDelete(scope, now, placeCutoff)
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

    private fun resetAfterDelete(deletedScope: AppScope, atLife: AppScope, placeCutoff: Long) {
        var shouldBoundary = false
        val resetOut = synchronized(routeLock) {
            val now = currentScope()
            val scopeMatches = now == deletedScope || now == atLife
            if (rememberedFirstMs?.first == deletedScope || rememberedFirstMs?.first == atLife) rememberedFirstMs = null
            val activeAffected = activePage == "december" &&
                (activeScope == deletedScope || (activeScope == atLife && activePlaceId < placeCutoff))
            if (activeAffected) {
                shouldBoundary = scopeMatches
                resetDecemberLocked(withdrawn = true, sendReset = true, beforePlaceId = placeCutoff)
            } else {
                if (scopeMatches) invalidateDecemberRoute(beforePlaceId = placeCutoff)
                if (scopeMatches && activeVisible && activePeriod != null) clearDisplayed()
                shouldBoundary = scopeMatches && !(activePage == "december" && activeScope == atLife && activePlaceId >= placeCutoff)
                null
            }
        }
        resetOut?.let { dispatchEffects(it) }
        if (shouldBoundary) boundary()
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
        val placeCutoff = currentPlaceCutoff()
        if (shown["clear"]?.jsonPrimitive?.boolean == true && atLife != null) clearHistory(atLife)
        return when (shown.getValue("shown").jsonPrimitive.content) {
            "deleted" -> {
                resetAfterDelete(scope, atLife ?: scope, placeCutoff)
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

    /** A step of a delete before anything is written. `unreachableNotDeleted`: a delete's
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
