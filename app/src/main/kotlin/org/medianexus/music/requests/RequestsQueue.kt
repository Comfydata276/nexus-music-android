package org.medianexus.music.requests

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeatureEndpoint

internal const val QUEUE_ON_PAGE_MILLIS = 3_000L
internal const val QUEUE_ELSEWHERE_MILLIS = 10_000L

internal data class QueueRow(val job: Long, val title: String, val detail: String)

internal data class LiveAlbum(val job: Long, val release: String, val title: String, val artist: String)

internal sealed interface FinishedAlbum {
    val job: Long
    val release: String
    val title: String

    data class Requested(override val job: Long, override val release: String, override val title: String) : FinishedAlbum
    data class Failed(override val job: Long, override val release: String, override val title: String, val words: String) : FinishedAlbum
}

internal data class QueueView(
    val scope: AppScope? = null,
    val inProgress: List<QueueRow> = emptyList(),
    val failed: List<QueueRow> = emptyList(),
    val sidebar: String = "",
    val error: String? = null,
    val items: JsonElement? = null,
    val connection: Long? = null,
) {
    internal fun liveAlbumRows(under: Long? = null): List<LiveAlbum> {
        if (under != null && connection != null && connection != under || inProgress.isEmpty()) return emptyList()
        val live = inProgress.mapTo(hashSetOf()) { it.job }
        return (items as? JsonArray).orEmpty().mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            if ((row["kind"] as? JsonPrimitive)?.contentOrNull != "album") return@mapNotNull null
            val job = (row["job"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            if (job !in live) return@mapNotNull null
            val release = (row["release"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            LiveAlbum(
                job = job,
                release = release,
                title = (row["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                artist = (row["artist"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }
    }

    fun liveAlbums(under: Long): Set<String> = liveAlbumRows(under).mapTo(hashSetOf()) { it.release }

    val hasLive: Boolean get() = inProgress.isNotEmpty()
    val hasError: Boolean get() = error != null
    fun forScope(current: AppScope?): QueueView = if (current != null && scope?.sameSession(current) == true) this else QueueView()
    /** The rows again, worked out by core from the items last read (no call), with the list this
     *  phone's own batch block shows left out: it is not shown twice, and still counts (C79). */
    fun showing(job: JsonPrimitive?): QueueView {
        val step = buildJsonObject { put("step", "queue_shown"); put("items", items ?: return this@QueueView); put("shown", job ?: JsonNull) }
        val got = runCatching { parseQueueReply(org.medianexus.music.core.Core.nexusRequestStep(step)) }.getOrNull() as? QueueReply.Got ?: return this
        return copy(inProgress = got.inProgress, failed = got.failed, sidebar = got.sidebar)
    }
    /** The same beside all the batch block shows: a list that failed reads there, with its songs and why,
     *  and under "Didn't go through" only once the block gives way (P99, as the PC's `beside_block`). */
    fun beside(own: ServerBatch.View?): QueueView {
        val there = (own?.ended.orEmpty() + listOfNotNull(own)).mapNotNull { it.job?.longOrNull }.toSet()
        return showing(own?.job).let { it.copy(failed = it.failed.filter { row -> row.job !in there }) }
    }
}

/** The Library row's words: "Requests (n)" from the queue view only while connected (as the
 *  Requests page hides its queue then); Offline keeps the view but shows plain words. */
internal fun libraryRequestsLabel(queue: QueueView?, connected: Boolean, plain: String): String =
    queue?.sidebar?.takeIf { connected && it.isNotEmpty() } ?: plain

internal sealed interface QueueReply {
    data class Got(val inProgress: List<QueueRow>, val failed: List<QueueRow>, val sidebar: String, val items: JsonElement? = null) : QueueReply
    data class Failed(val words: String) : QueueReply
    data object Stopped : QueueReply
}

internal data class QueueApplied(
    val view: QueueView,
    val liveChanged: Boolean = false,
    val recovered: Boolean = false,
    val finishedAlbums: List<FinishedAlbum> = emptyList(),
)

internal interface QueueTarget {
    val scope: AppScope
    val connection: Long? get() = null
    fun active(): Boolean
}

internal class EndpointQueueTarget(val endpoint: FeatureEndpoint) : QueueTarget {
    override val scope: AppScope get() = endpoint.scope
    override val connection: Long get() = endpoint.identity
    override fun active(): Boolean = endpoint.active()
}

/** Pure cadence decision for the next automatic `Call::Queue` poll, or `null` when idle/stopped. */
internal fun queuePollDelayMillis(
    inFront: Boolean, interactive: Boolean, usable: Boolean, onRequestsPage: Boolean,
    hasLive: Boolean, ownWorkInFlight: Boolean, hasError: Boolean,
): Long? {
    val active = hasLive || ownWorkInFlight
    if (!inFront || !interactive || !usable || !(active || hasError)) return null
    return if (active && !hasError && onRequestsPage) QUEUE_ON_PAGE_MILLIS else QUEUE_ELSEWHERE_MILLIS
}

/** Pure apply of a `Call::Queue` reply, fenced by account and session. */
internal fun applyQueueReply(
    current: QueueView, person: String, desiredScope: AppScope?, askedScope: AppScope, reply: QueueReply,
): QueueApplied {
    val desired = desiredScope?.takeIf { it.person == person }
    if (desired == null || askedScope.person != person || !desired.sameSession(askedScope)) {
        return QueueApplied(if (current.forScope(desired) == current) current else QueueView())
    }
    val base = if (current.scope?.sameSession(desired) == true) current else QueueView(scope = desired)
    return when (reply) {
        QueueReply.Stopped -> QueueApplied(base)
        is QueueReply.Failed -> QueueApplied(base.copy(scope = desired, error = reply.words))
        is QueueReply.Got -> {
            val next = QueueView(desired, reply.inProgress, reply.failed, reply.sidebar, error = null, items = reply.items)
            val stillLive = next.inProgress.mapTo(hashSetOf()) { it.job }
            val failedByJob = next.failed.associateBy { it.job }
            val finished = base.liveAlbumRows().mapNotNull { album ->
                if (album.job in stillLive) return@mapNotNull null
                val failed = failedByJob[album.job]
                if (failed != null) {
                    val prefix = "${album.artist} · "
                    val why = if (album.artist.isNotEmpty() && failed.detail.startsWith(prefix)) failed.detail.removePrefix(prefix) else failed.detail
                    FinishedAlbum.Failed(album.job, album.release, album.title, why)
                } else {
                    FinishedAlbum.Requested(album.job, album.release, album.title)
                }
            }
            QueueApplied(next, liveChanged = base.inProgress != next.inProgress, recovered = base.error != null, finishedAlbums = finished)
        }
    }
}

internal fun parseQueueReply(answer: JsonObject): QueueReply {
    if ((answer["stopped"] as? JsonPrimitive)?.booleanOrNull == true) return QueueReply.Stopped
    (answer["error"] as? JsonPrimitive)?.contentOrNull?.let { return QueueReply.Failed(it) }
    fun rows(key: String) = (answer[key] as? JsonArray).orEmpty().mapNotNull { entry ->
        val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
        val job = obj["job"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        QueueRow(job, title, obj["detail"]?.jsonPrimitive?.contentOrNull ?: "")
    }
    return QueueReply.Got(rows("in_progress"), rows("failed"), (answer["sidebar"] as? JsonPrimitive)?.contentOrNull.orEmpty(), answer["items"])
}

internal fun showEmptyRequestsNotice(
    waitingEmpty: String, waitingFailed: Boolean, pendingEmpty: Boolean, arrivedEmpty: Boolean, queue: QueueView,
    ownLines: Boolean = false,
): Boolean = waitingEmpty.isNotEmpty() && (waitingFailed ||
    (pendingEmpty && arrivedEmpty && queue.inProgress.isEmpty() && queue.failed.isEmpty() && !ownLines))

/** Single-writer account-scoped reader for `Call::Queue` (read-only). */
internal class RequestsQueue(
    private val person: String,
    scope: CoroutineScope,
    private val liveTarget: StateFlow<QueueTarget?>,
    private val currentScope: StateFlow<AppScope?>,
    private val front: StateFlow<Boolean>,
    private val interactive: () -> Boolean,
    private val requestsPage: StateFlow<Boolean>,
    private val ownWork: Flow<Boolean>,
    private val read: suspend (QueueTarget) -> QueueReply,
    private val onRecovered: () -> Unit = {},
    private val ownAlbumsNow: (Long) -> Set<String> = { emptySet() },
    private val onAlbumsFinished: (Long, List<FinishedAlbum>) -> Unit = { _, _ -> },
) {
    private val shown = MutableStateFlow(QueueView())
    val state: StateFlow<QueueView> = shown.asStateFlow()
    private val changes = MutableStateFlow(0L)
    val liveChanges: StateFlow<Long> = changes.asStateFlow()
    private val manualRefresh = MutableStateFlow(0L)
    private val workActive = MutableStateFlow(false)

    fun refresh() = manualRefresh.update { it + 1 }

    /** The Requests page's own slow refresh, while it is on screen: the queue is read again with
     *  it, so a list started elsewhere (on the PC) shows with nothing touched; off the page,
     *  nothing (P97). The reader's own gates still hold (in front, unlocked, a usable session). */
    fun pageRefreshed() {
        if (requestsPage.value) refresh()
    }

    private data class SessionKey(val scope: AppScope) {
        override fun equals(other: Any?) = other is SessionKey && scope.sameSession(other.scope)
        override fun hashCode() = (scope.wire - "life").hashCode()
    }
    private data class Trigger(val onPage: Boolean, val working: Boolean, val refresh: Long)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { ownWork.distinctUntilChanged().collect { workActive.value = it } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            currentScope.collect { active ->
                val keep = active?.takeIf { it.person == person }
                shown.update { view -> if (view.forScope(keep) == view) view else QueueView() }
            }
        }
        scope.launch {
            combine(liveTarget, front) { target, visible ->
                target?.takeIf { visible && it.scope.person == person && it.active() }?.let { SessionKey(it.scope) }
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) return@collectLatest
                val triggers = combine(requestsPage, workActive, manualRefresh, ::Trigger).distinctUntilChanged()
                var onPage = requestsPage.value
                var seenRefresh = manualRefresh.value
                var refusedLocally = false
                var readNow = true
                val ownJobs = HashSet<Long>()
                while (true) {
                    if (readNow) {
                        val target = liveTarget.value ?: return@collectLatest
                        if (!front.value || !interactive() || target.scope.person != person || !target.active()) return@collectLatest
                        seenRefresh = manualRefresh.value
                        onPage = requestsPage.value
                        refusedLocally = false
                        val ownBefore = target.connection?.let(ownAlbumsNow).orEmpty()
                        val reply = try { read(target) }
                            catch (_: org.medianexus.music.core.CoreHttp.Busy) { refusedLocally = true; QueueReply.Stopped }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { QueueReply.Failed(RequestsWords["unavailable"]) }
                        val desired = currentScope.value?.takeIf { it.person == person }
                        val previousConnection = shown.value.connection
                        val applied = applyQueueReply(shown.value, person, desired, target.scope, reply)
                        val nextConnection = if (reply is QueueReply.Got && applied.view.scope != null) target.connection else null
                        shown.value = if (nextConnection != null) applied.view.copy(connection = nextConnection) else applied.view
                        if (applied.liveChanged) changes.update { it + 1 }
                        if (reply is QueueReply.Got && nextConnection != null) {
                            val own = ownBefore + ownAlbumsNow(nextConnection)
                            val stillLive = applied.view.inProgress.mapTo(hashSetOf()) { it.job }
                            for (album in applied.view.liveAlbumRows(nextConnection)) {
                                if (album.release in own) ownJobs += album.job
                            }
                            if (applied.finishedAlbums.isNotEmpty() && (previousConnection == null || previousConnection == nextConnection)) {
                                val external = applied.finishedAlbums.filterNot { it.job in ownJobs || it.release in own }
                                if (external.isNotEmpty()) onAlbumsFinished(nextConnection, external)
                            }
                            ownJobs.retainAll(stillLive)
                        }
                        if (applied.recovered) onRecovered()
                        if (desired == null || !desired.sameSession(target.scope)) return@collectLatest
                    }
                    val cur = Trigger(requestsPage.value, workActive.value, manualRefresh.value)
                    if (cur.refresh != seenRefresh || (cur.onPage && !onPage)) { readNow = true; continue }
                    onPage = cur.onPage
                    val delayMs = queuePollDelayMillis(front.value, interactive(), liveTarget.value?.active() == true, onPage, shown.value.hasLive, cur.working, shown.value.hasError || refusedLocally)
                    val next = if (delayMs == null) triggers.first { it != cur } else withTimeoutOrNull(delayMs) { triggers.first { it != cur } }
                    readNow = next == null || next.refresh != seenRefresh || (next.onPage && !onPage)
                    if (!readNow && next != null) onPage = next.onPage
                }
            }
        }
    }
}
