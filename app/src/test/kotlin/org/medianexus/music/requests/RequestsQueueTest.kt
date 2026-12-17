package org.medianexus.music.requests

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.nexus.AppScope

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsQueueTest {
    private fun scope(account: Long, session: Long = account, restore: Long = 1, life: Long = 1) = AppScope(
        buildJsonObject {
            put("backend", "backend-one")
            put("generation", 1)
            put("account", account)
            put("session", session)
            put("restore", restore)
            put("life", life)
        },
    )

    private class FakeTarget(override val scope: AppScope, var isActive: Boolean = true) : QueueTarget {
        override fun active(): Boolean = isActive
    }

    private fun row(job: Long, title: String, detail: String) = QueueRow(job, title, detail)

    @Test
    fun cadenceDecidesZeroReadsWhenHiddenLockedUnusableOrIdle() {
        // Behind another app, locked, car-only, Offline/signed-out: 0 reads even if everything is active.
        assertNull(queuePollDelayMillis(inFront = false, interactive = true, usable = true, onRequestsPage = true, hasLive = true, ownWorkInFlight = true, hasError = true))
        assertNull(queuePollDelayMillis(inFront = true, interactive = false, usable = true, onRequestsPage = true, hasLive = true, ownWorkInFlight = true, hasError = true))
        assertNull(queuePollDelayMillis(inFront = false, interactive = false, usable = true, onRequestsPage = true, hasLive = true, ownWorkInFlight = true, hasError = true))
        assertNull(queuePollDelayMillis(inFront = true, interactive = true, usable = false, onRequestsPage = true, hasLive = true, ownWorkInFlight = true, hasError = true))
        // Idle in front: 0 reads on Requests and elsewhere.
        assertNull(queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = true, hasLive = false, ownWorkInFlight = false, hasError = false))
        assertNull(queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = false, hasLive = false, ownWorkInFlight = false, hasError = false))
    }

    @Test
    fun cadenceDecidesThreeSecondsOnRequestsAndTenSecondsElsewhereOrOnError() {
        assertEquals(QUEUE_ON_PAGE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = true, hasLive = true, ownWorkInFlight = false, hasError = false))
        assertEquals(QUEUE_ON_PAGE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = true, hasLive = false, ownWorkInFlight = true, hasError = false))
        assertEquals(QUEUE_ELSEWHERE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = false, hasLive = true, ownWorkInFlight = false, hasError = false))
        assertEquals(QUEUE_ELSEWHERE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = false, hasLive = false, ownWorkInFlight = true, hasError = false))
        assertEquals(QUEUE_ELSEWHERE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = true, hasLive = false, ownWorkInFlight = false, hasError = true))
        assertEquals(QUEUE_ELSEWHERE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = true, hasLive = true, ownWorkInFlight = false, hasError = true))
        assertEquals(QUEUE_ELSEWHERE_MILLIS, queuePollDelayMillis(inFront = true, interactive = true, usable = true, onRequestsPage = false, hasLive = false, ownWorkInFlight = false, hasError = true))
    }

    @Test
    fun libraryRowDropsItsCountWhileNotConnected() {
        // One live row on the server, the phone in Offline mode (not connected): plain "Requests", as Windows.
        val view = QueueView(scope(account = 1), listOf(row(1, "List of albums", "0 of 6 added")), sidebar = "Requests (1)")
        assertEquals("Requests", libraryRequestsLabel(view, connected = false, plain = "Requests"))
        // The same view while connected keeps its count; no view at all is plain.
        assertEquals("Requests (1)", libraryRequestsLabel(view, connected = true, plain = "Requests"))
        assertEquals("Requests", libraryRequestsLabel(null, connected = true, plain = "Requests"))
        // The view itself is kept (the page does not empty while Offline).
        assertEquals("Requests (1)", view.sidebar)
    }

    @Test
    fun applyChecksAccountAndSessionAndPreservesRowsAcrossErrors() {
        val a1 = scope(account = 1, session = 10, life = 1)
        val a1NewLife = scope(account = 1, session = 10, life = 2)
        val a1NewSession = scope(account = 1, session = 11, life = 1)
        val b = scope(account = 2, session = 20, life = 1)
        val personA = checkNotNull(a1.person)

        val live = listOf(row(1, "List of albums", "3 of 6 added"))
        val failed = listOf(row(2, "Iron Kite", "Alder Shore · Requests couldn't be reached in time. Request it again."))

        val first = applyQueueReply(QueueView(), personA, a1, a1, QueueReply.Got(live, failed, "Requests (1)"))
        assertEquals(live, first.view.inProgress)
        assertEquals(failed, first.view.failed)
        assertEquals("Requests (1)", first.view.sidebar)
        assertNull(first.view.error)
        assertTrue(first.liveChanged)
        assertFalse(first.recovered)

        // Same live rows with updated life (same session): accepted, liveChanged false.
        val same = applyQueueReply(first.view, personA, a1NewLife, a1NewLife, QueueReply.Got(live, failed, "Requests (1)"))
        assertFalse(same.liveChanged)
        assertFalse(same.recovered)

        // Error keeps existing rows and sets error.
        val err = applyQueueReply(first.view, personA, a1, a1, QueueReply.Failed("Requests can't be reached right now. Nexus Music will retry."))
        assertEquals(live, err.view.inProgress)
        assertEquals(failed, err.view.failed)
        assertEquals("Requests can't be reached right now. Nexus Music will retry.", err.view.error)
        assertFalse(err.liveChanged)
        assertFalse(err.recovered)

        // Next good read recovers.
        val rec = applyQueueReply(err.view, personA, a1, a1, QueueReply.Got(emptyList(), failed, "Requests"))
        assertTrue(rec.liveChanged)
        assertTrue(rec.recovered)
        assertNull(rec.view.error)
        assertEquals("Requests", rec.view.sidebar)

        // Cross-session reply is dropped and clears stale rows.
        val staleSession = applyQueueReply(first.view, personA, a1NewSession, a1, QueueReply.Got(live, emptyList(), "Requests (1)"))
        assertTrue(staleSession.view.inProgress.isEmpty())
        assertTrue(staleSession.view.failed.isEmpty())

        // Cross-account reply is dropped and never leaks into forScope(b).
        val wrongAccount = applyQueueReply(first.view, personA, b, b, QueueReply.Got(live, emptyList(), "Requests (1)"))
        assertTrue(wrongAccount.view.inProgress.isEmpty())
        assertTrue(first.view.forScope(b).inProgress.isEmpty())
        assertTrue(first.view.forScope(a1NewSession).inProgress.isEmpty())
        assertEquals(live, first.view.forScope(a1NewLife).inProgress)
    }

    @Test
    fun parseQueueReplyDecodesRowsSidebarErrorAndStopped() {
        val got = parseQueueReply(buildJsonObject {
            put("in_progress", buildJsonArray {
                add(buildJsonObject { put("job", 7); put("title", "List of albums"); put("detail", "2 of 6 added") })
            })
            put("failed", buildJsonArray {
                add(buildJsonObject { put("job", 8); put("title", "Glass Tide"); put("detail", "Quillon Vane · That album isn't listed among the artist's releases.") })
            })
            put("sidebar", "Requests (1)")
        })
        assertEquals(
            QueueReply.Got(
                inProgress = listOf(row(7, "List of albums", "2 of 6 added")),
                failed = listOf(row(8, "Glass Tide", "Quillon Vane · That album isn't listed among the artist's releases.")),
                sidebar = "Requests (1)",
            ),
            got,
        )
        assertEquals(QueueReply.Stopped, parseQueueReply(buildJsonObject { put("stopped", true) }))
        assertEquals(QueueReply.Failed("Requests can't be reached right now."), parseQueueReply(buildJsonObject { put("error", "Requests can't be reached right now.") }))
    }

    /** P94 (C79): the queue's items, as core read them, worked out again by core's
     *  project_queue_shown with the list this phone's own batch block shows: that list is not
     *  also a row, still counts, and everything else stays. */
    @Test
    fun p94TheListInThisPhonesOwnBlockIsNotAlsoARowButStillCounts() {
        fun item(job: Long, kind: String, title: String, state: String) =
            """{"job":$job,"kind":"$kind","release":null,"artist_id":null,"title":"$title","artist":"${if (title.isEmpty()) "" else "Quillon Vane"}","cover":"","state":$state}"""
        val items = Json.parseToJsonElement(listOf(
            item(1, "batch", "", """{"state":"batch_working","added":0,"total":6}"""),
            item(2, "album", "Glass Orchard", """{"state":"queued"}"""),
            item(3, "batch", "", """{"state":"waiting_for_you","pending":1,"total":3,"can_resolve":false}"""),
            item(4, "album", "Iron Kite", """{"state":"failed","reason":"lidarr_unavailable"}"""),
        ).joinToString(",", "[", "]"))
        // A read, as the phone keeps it: core's answer to Call::Queue is these rows with the items it
        // read (native's p94_the_rows_again_leave_out_the_list_in_this_phones_block).
        val rows = Core.nexusRequestStep(buildJsonObject { put("step", "queue_shown"); put("items", items); put("shown", JsonNull) })
        val read = parseQueueReply(JsonObject(rows + ("items" to items)))
        val a1 = scope(1)
        val view = applyQueueReply(QueueView(), checkNotNull(a1.person), a1, a1, read).view
        assertEquals(items, view.items)
        assertEquals(listOf(1L, 2L, 3L), view.inProgress.map { it.job })
        assertEquals("Requests (3)", view.sidebar)

        val shown = view.showing(JsonPrimitive(1))
        assertEquals("the list in the block is not also a row", listOf(2L, 3L), shown.inProgress.map { it.job })
        assertEquals(listOf(row(2, "Glass Orchard", "Quillon Vane · Queued")), shown.inProgress.take(1))
        assertEquals("the Library row still counts it", "Requests (3)", libraryRequestsLabel(shown, connected = true, plain = "Requests"))
        assertEquals("plain while not connected (P91)", "Requests", libraryRequestsLabel(shown, connected = false, plain = "Requests"))
        assertEquals("Didn't go through is never trimmed", view.failed, shown.failed)
        assertEquals(listOf(4L), shown.failed.map { it.job })
        assertEquals("the block moved on: a row again", listOf(1L, 2L, 3L), view.showing(JsonPrimitive(9)).inProgress.map { it.job })
        assertEquals("nothing in the block: every row", view.inProgress, view.showing(null).inProgress)
        assertEquals("a failed list in the block hides nothing", view.inProgress, view.showing(JsonPrimitive(4)).inProgress)
        assertEquals("nothing read: nothing to show", QueueView(), QueueView().showing(JsonPrimitive(1)))
    }

    /** A list that failed as a whole reads in the block, with its songs and why, not also under "Didn't go through". */
    @Test
    fun p99AFailedListInTheBlockIsNotAlsoUnderDidntGoThrough() {
        val items = Json.parseToJsonElement((1..4).joinToString(",", "[", "]") { job ->
            val state = if (job == 1) """{"state":"batch_working","added":0,"total":6}""" else """{"state":"failed","reason":"lidarr_unavailable"}"""
            """{"job":$job,"kind":"batch","release":null,"artist_id":null,"title":"","artist":"","cover":"","state":$state}"""
        })
        val rows = Core.nexusRequestStep(buildJsonObject { put("step", "queue_shown"); put("items", items); put("shown", JsonNull) })
        val got = parseQueueReply(JsonObject(rows + ("items" to items))) as QueueReply.Got
        val view = QueueView(inProgress = got.inProgress, failed = got.failed, sidebar = got.sidebar, items = got.items)
        assertEquals(listOf(2L, 3L, 4L), view.failed.map { it.job })
        fun own(job: Int?, vararg ended: Int) = ServerBatch.View(job = job?.let { JsonPrimitive(it) }, ended = ended.map { ServerBatch.View(job = JsonPrimitive(it)) })
        fun shown(own: ServerBatch.View?) = view.beside(own).let { it.inProgress.map(QueueRow::job) to it.failed.map(QueueRow::job) }
        assertEquals("the one in the block", listOf(1L) to listOf(3L, 4L), shown(own(2)))
        assertEquals("and those that ended before it", emptyList<Long>() to listOf(4L), shown(own(1, 3, 2)))
        assertEquals("the block gave way", listOf(1L) to listOf(2L, 3L, 4L), shown(own(null)))
        assertEquals(shown(own(null)), shown(null))
    }

    @Test fun p104FailureStaysVisibleBesideAskedRows() {
        val queue = QueueView(inProgress = listOf(row(3, "Tides", "Queued")))
        assertTrue(showEmptyRequestsNotice("Could not check downloads", true, false, false, queue))
        assertFalse(showEmptyRequestsNotice("Nothing yet", false, false, false, queue))
    }

    @Test
    fun emptyNoticeHiddenWhenQueueHasLiveOrFailedRowsButGenuineFailureStillShown() {
        val emptyMsg = "You haven't asked for any music yet. Search for something that isn't in your library to make a request."
        val live = QueueView(inProgress = listOf(row(1, "List of albums", "0 of 6 added")))
        val failed = QueueView(failed = listOf(row(2, "Glass Tide", "Not found")))
        assertTrue(showEmptyRequestsNotice(emptyMsg, waitingFailed = false, pendingEmpty = true, arrivedEmpty = true, queue = QueueView()))
        assertFalse(showEmptyRequestsNotice(emptyMsg, waitingFailed = false, pendingEmpty = true, arrivedEmpty = true, queue = live))
        assertFalse(showEmptyRequestsNotice(emptyMsg, waitingFailed = false, pendingEmpty = true, arrivedEmpty = true, queue = failed))
        assertTrue(showEmptyRequestsNotice("Requests can't be reached right now.", waitingFailed = true, pendingEmpty = true, arrivedEmpty = true, queue = live))
    }

    /** P94: the list's own row is gone, so the block's lines keep "You haven't asked…" hidden. */
    @Test
    fun p94EmptyNoticeHiddenWhileThisPhonesBlockShowsAList() {
        val emptyMsg = "You haven't asked for any music yet. Search for something that isn't in your library to make a request."
        assertFalse(showEmptyRequestsNotice(emptyMsg, waitingFailed = false, pendingEmpty = true, arrivedEmpty = true, queue = QueueView(), ownLines = true))
        assertTrue(showEmptyRequestsNotice(emptyMsg, waitingFailed = false, pendingEmpty = true, arrivedEmpty = true, queue = QueueView(), ownLines = false))
        assertTrue("a genuine failure is still said", showEmptyRequestsNotice("Requests can't be reached right now.", waitingFailed = true, pendingEmpty = true, arrivedEmpty = true, queue = QueueView(), ownLines = true))
    }

    @Test
    fun idleSignInReadsOnceThenZeroOverFiveMinutesAndEnteringRequestsReadsOnce() = runTest {
        val a = scope(1)
        val target = MutableStateFlow<QueueTarget?>(FakeTarget(a))
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        val onPage = MutableStateFlow(false)
        val ownWork = MutableStateFlow(false)
        val reads = AtomicInteger(0)

        val q = RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { true },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                reads.incrementAndGet()
                QueueReply.Got(emptyList(), emptyList(), "Requests")
            },
        )
        runCurrent()
        assertEquals("sign-in triggers one immediate read", 1, reads.get())
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals("idle makes zero further reads over 5 minutes", 1, reads.get())

        // Entering Requests page triggers one immediate read.
        onPage.value = true
        runCurrent()
        assertEquals("entering Requests triggers one read", 2, reads.get())
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals("idle on Requests makes no reads of its own", 2, reads.get())
        // P97: the page's own slow refresh, while the page is on screen, reads once each time.
        repeat(3) {
            q.pageRefreshed()
            runCurrent()
            advanceTimeBy(30_000)
            runCurrent()
        }
        assertEquals("one read per page refresh while the page is on screen", 5, reads.get())

        // Leaving Requests while idle makes zero reads.
        onPage.value = false
        runCurrent()
        assertEquals("leaving Requests triggers zero reads", 5, reads.get())
        // And zero while the page is not on screen, refresh or no refresh, over 3 minutes.
        repeat(6) {
            q.pageRefreshed()
            advanceTimeBy(30_000)
            runCurrent()
        }
        assertEquals("zero reads while the page is not on screen", 5, reads.get())
        // On the page but the app behind another one: zero reads too.
        front.value = false
        onPage.value = true
        runCurrent()
        repeat(6) {
            q.pageRefreshed()
            advanceTimeBy(30_000)
            runCurrent()
        }
        assertEquals("zero reads while the app is not in front", 5, reads.get())
        assertEquals("Requests", q.state.value.sidebar)
    }

    @Test
    fun liveQueuePollsAtThreeSecondsOnRequestsTenSecondsElsewhereAndStopsWhenDone() = runTest {
        val a = scope(1)
        val target = MutableStateFlow<QueueTarget?>(FakeTarget(a))
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        val onPage = MutableStateFlow(true)
        val ownWork = MutableStateFlow(false)
        val reads = AtomicInteger(0)
        var live = listOf(row(1, "List of albums", "1 of 6 added"))

        val q = RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { true },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                reads.incrementAndGet()
                QueueReply.Got(live, emptyList(), if (live.isEmpty()) "Requests" else "Requests (${live.size})")
            },
        )
        runCurrent()
        assertEquals(1, reads.get())
        assertEquals(1L, q.liveChanges.value)

        // 9 s on Requests -> 3 more reads (at 3 s, 6 s, 9 s).
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(4, reads.get())

        // Leave Requests (still in front) -> 10 s cadence, no immediate read on leave.
        onPage.value = false
        runCurrent()
        assertEquals(4, reads.get())
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(6, reads.get())

        // Finish on server -> next read sees empty, liveChanges increments, then 0 reads over 5 minutes.
        live = emptyList()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(7, reads.get())
        assertEquals(2L, q.liveChanges.value)
        assertTrue(q.state.value.inProgress.isEmpty())
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals("zero reads once idle", 7, reads.get())
    }

    @Test
    fun ownWorkInFlightPollsWithEmptyQueueUntilWorkEnds() = runTest {
        val a = scope(1)
        val target = MutableStateFlow<QueueTarget?>(FakeTarget(a))
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        val onPage = MutableStateFlow(true)
        val ownWork = MutableStateFlow(false)
        val reads = AtomicInteger(0)

        RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { true },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                reads.incrementAndGet()
                QueueReply.Got(emptyList(), emptyList(), "Requests")
            },
        )
        runCurrent()
        assertEquals(1, reads.get())

        ownWork.value = true
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals("polls every 3 s on Requests while own work in flight", 4, reads.get())

        ownWork.value = false
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("stops immediately when own work ends and queue empty", 4, reads.get())
    }

    @Test
    fun backgroundLockAndOfflineMakeZeroReadsThenOneReadOnReturn() = runTest {
        val a = scope(1)
        val fake = FakeTarget(a)
        val target = MutableStateFlow<QueueTarget?>(fake)
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        var screenOn = true
        val onPage = MutableStateFlow(true)
        val ownWork = MutableStateFlow(false)
        val reads = AtomicInteger(0)

        RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { screenOn },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                reads.incrementAndGet()
                QueueReply.Got(listOf(row(1, "List of albums", "2 of 6 added")), emptyList(), "Requests (1)")
            },
        )
        runCurrent()
        assertEquals(1, reads.get())

        // Leave app (Home) for 2 minutes: 0 reads.
        front.value = false
        target.value = null
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals("0 reads while behind another app", 1, reads.get())

        // Return to front: 1 immediate read.
        front.value = true
        target.value = fake
        runCurrent()
        assertEquals("1 immediate read on return from Home", 2, reads.get())

        // Lock screen for 2 minutes: 0 reads.
        screenOn = false
        front.value = false
        target.value = null
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals("0 reads while locked", 2, reads.get())

        // Unlock and return: 1 immediate read.
        screenOn = true
        front.value = true
        target.value = fake
        runCurrent()
        assertEquals("1 immediate read on unlock", 3, reads.get())

        // Offline mode for 2 minutes (still in front, screen on): 0 reads.
        fake.isActive = false
        target.value = null
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals("0 reads in Offline mode", 3, reads.get())

        // Online again: 1 immediate read.
        fake.isActive = true
        target.value = fake
        runCurrent()
        assertEquals("1 immediate read back online", 4, reads.get())
    }

    @Test
    fun serializedSingleWriterNeverOverlapsAndDiscardsStaleAccountReply() = runTest {
        val a = scope(1)
        val b = scope(2)
        val target = MutableStateFlow<QueueTarget?>(FakeTarget(a))
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        val onPage = MutableStateFlow(true)
        val ownWork = MutableStateFlow(false)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val firstGate = CompletableDeferred<Unit>()

        val q = RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { true },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                val n = calls.incrementAndGet()
                try {
                    if (n == 1) firstGate.await()
                    QueueReply.Got(listOf(row(n.toLong(), "Album $n", "Queued")), emptyList(), "Requests (1)")
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )
        runCurrent()
        assertEquals(1, calls.get())
        // Multiple refreshes while read 1 is slow coalesce into a single follow-up read, never overlapping.
        q.refresh()
        q.refresh()
        runCurrent()
        assertEquals(1, calls.get())
        firstGate.complete(Unit)
        runCurrent()
        assertEquals(1, maxInFlight.get())
        assertEquals(2, calls.get())
        assertEquals("Album 2", q.state.value.inProgress.single().title)

        // Switching scope to account B clears account A's rows immediately.
        curScope.value = b
        target.value = FakeTarget(b)
        runCurrent()
        assertTrue(q.state.value.inProgress.isEmpty())
        assertTrue(q.state.value.forScope(b).inProgress.isEmpty())
    }

    @Test
    fun p102NoRoomRetriesTheReadWithoutShowingAnOutage() = runTest {
        val a = scope(1)
        var reads = 0
        val queue = RequestsQueue(
            person = checkNotNull(a.person), scope = backgroundScope,
            liveTarget = MutableStateFlow<QueueTarget?>(FakeTarget(a)), currentScope = MutableStateFlow<AppScope?>(a),
            front = MutableStateFlow(true), interactive = { true }, requestsPage = MutableStateFlow(true), ownWork = MutableStateFlow(false),
            read = {
                if (++reads == 1) throw org.medianexus.music.core.CoreHttp.Busy()
                QueueReply.Got(emptyList(), emptyList(), "Requests")
            },
            onRecovered = { error("never down") },
        )
        runCurrent()
        assertEquals(1, reads)
        assertNull(queue.state.value.error)
        advanceTimeBy(11_000)
        runCurrent()
        assertEquals(2, reads)
    }

    @Test
    fun readErrorRetriesEveryTenSecondsWhileInFrontThenRecoversAndStops() = runTest {
        val a = scope(1)
        val target = MutableStateFlow<QueueTarget?>(FakeTarget(a))
        val curScope = MutableStateFlow<AppScope?>(a)
        val front = MutableStateFlow(true)
        val onPage = MutableStateFlow(true)
        val ownWork = MutableStateFlow(false)
        var down = true
        val reads = AtomicInteger(0)
        val recovered = AtomicInteger(0)

        val q = RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = target,
            currentScope = curScope,
            front = front,
            interactive = { true },
            requestsPage = onPage,
            ownWork = ownWork,
            read = {
                reads.incrementAndGet()
                if (down) QueueReply.Failed("Requests can't be reached right now. Nexus Music will retry.")
                else QueueReply.Got(emptyList(), emptyList(), "Requests")
            },
            onRecovered = { recovered.incrementAndGet() },
        )
        runCurrent()
        assertEquals(1, reads.get())
        assertEquals("Requests can't be reached right now. Nexus Music will retry.", q.state.value.error)

        // Retries at 10 s (not 3 s) while down.
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(1, reads.get())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, reads.get())

        // Server recovers at next 10 s retry -> clears error, fires onRecovered, then goes idle.
        down = false
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, reads.get())
        assertNull(q.state.value.error)
        assertEquals(1, recovered.get())

        advanceTimeBy(120_000)
        runCurrent()
        assertEquals("zero reads after idle recovery", 3, reads.get())
    }

    @Test
    fun finishedLiveAlbumsMarkOnlyExternalRequestedJobsAndSkipFailedOrOwn() = runTest {
        val a = scope(1)
        val conn = 42L
        val target = object : QueueTarget {
            override val scope: AppScope = a
            override val connection: Long = conn
            override fun active(): Boolean = true
        }
        val items = { body: String -> Json.parseToJsonElement(body) }
        val liveOwn = items("""[{"job":1,"kind":"album","release":"rg-own","title":"Ruby Orchard","artist":"Ruby Vane","cover":"","state":{"state":"working"}}]""")
        val liveOther = items("""[{"job":2,"kind":"album","release":"rg-other","title":"Amber Orchard","artist":"Amber Vane","cover":"","state":{"state":"working"}}]""")
        val liveFail = items("""[{"job":3,"kind":"album","release":"rg-fail","title":"Indigo Orchard","artist":"Indigo Vane","cover":"","state":{"state":"working"}}]""")
        val failedItem = items("""[{"job":3,"kind":"album","release":"rg-fail","title":"Indigo Orchard","artist":"Indigo Vane","cover":"","state":{"state":"failed","reason":"lidarr_refused"}}]""")

        val replies = ArrayDeque<QueueReply>(listOf(
            QueueReply.Got(listOf(row(1, "Ruby Orchard", "Ruby Vane · Adding now")), emptyList(), "Requests (1)", liveOwn),
            QueueReply.Got(emptyList(), emptyList(), "Requests", items("[]")),
            QueueReply.Got(listOf(row(2, "Amber Orchard", "Amber Vane · Adding now")), emptyList(), "Requests (1)", liveOther),
            QueueReply.Got(emptyList(), emptyList(), "Requests", items("[]")),
            QueueReply.Got(listOf(row(3, "Indigo Orchard", "Indigo Vane · Adding now")), emptyList(), "Requests (1)", liveFail),
            QueueReply.Got(emptyList(), listOf(row(3, "Indigo Orchard", "Indigo Vane · The request could not be completed. Try again in a moment.")), "Requests", failedItem),
        ))
        var own = setOf("rg-own")
        val requested = mutableListOf<Pair<Long, List<String>>>()
        val q = RequestsQueue(
            person = checkNotNull(a.person),
            scope = backgroundScope,
            liveTarget = MutableStateFlow<QueueTarget?>(target),
            currentScope = MutableStateFlow<AppScope?>(a),
            front = MutableStateFlow(true),
            interactive = { true },
            requestsPage = MutableStateFlow(false),
            ownWork = MutableStateFlow(false),
            read = { replies.removeFirst() },
            ownAlbumsNow = { under -> if (under == conn) own else emptySet() },
            onAlbumsRequested = { under, releases -> requested += under to releases },
        )
        runCurrent()
        // Own request ends before the queue's next read: must still be recognized as own and skipped.
        own = emptySet()
        q.refresh()
        runCurrent()
        assertTrue("own album job must not emit external mark", requested.isEmpty())

        // External (or post-restart) live album succeeds -> emits release to mark silently.
        q.refresh()
        runCurrent()
        q.refresh()
        runCurrent()
        assertEquals(listOf(conn to listOf("rg-other")), requested)

        // External (or post-restart) live album fails -> must not be marked requested.
        q.refresh()
        runCurrent()
        q.refresh()
        runCurrent()
        assertEquals(listOf(conn to listOf("rg-other")), requested)
    }

    @Test
    fun vanishedJobForSameReleaseWithNewerFailureOrRetryIsNotMarkedRequested() = runTest {
        val a = scope(1)
        val person = checkNotNull(a.person)
        val conn = 42L
        val items = { body: String -> Json.parseToJsonElement(body) }
        val jobALive = items("""[{"job":10,"kind":"album","release":"rg-retry","title":"Hazel Orchard","artist":"Hazel Vane","cover":"","state":{"state":"working"}}]""")
        val jobBFailed = items("""[{"job":11,"kind":"album","release":"rg-retry","title":"Hazel Orchard","artist":"Hazel Vane","cover":"","state":{"state":"failed","reason":"lidarr_refused"}}]""")
        val jobBLive = items("""[{"job":11,"kind":"album","release":"rg-retry","title":"Hazel Orchard","artist":"Hazel Vane","cover":"","state":{"state":"working"}}]""")

        // Pure applyQueueReply: job A live and seen -> A gone, only newer job B's failure for same release listed.
        val first = applyQueueReply(
            QueueView(), person, a, a,
            QueueReply.Got(listOf(row(10, "Hazel Orchard", "Hazel Vane · Adding now")), emptyList(), "Requests (1)", jobALive),
        )
        val afterRetryFailed = applyQueueReply(
            first.view, person, a, a,
            QueueReply.Got(emptyList(), listOf(row(11, "Hazel Orchard", "Hazel Vane · The request could not be completed. Try again in a moment.")), "Requests", jobBFailed),
        )
        assertTrue("vanished A with B failed for same release must not mark Requested", afterRetryFailed.finishedRequested.isEmpty())

        // Pure applyQueueReply: job A gone while retry job B for same release is still live -> not marked yet.
        val afterRetryLive = applyQueueReply(
            first.view, person, a, a,
            QueueReply.Got(listOf(row(11, "Hazel Orchard", "Hazel Vane · Adding now")), emptyList(), "Requests (1)", jobBLive),
        )
        assertTrue("vanished A while retry B is still live must not mark Requested", afterRetryLive.finishedRequested.isEmpty())

        // Through RequestsQueue: callback never fires when A vanishes and only B's failure for the same release is listed.
        val target = object : QueueTarget {
            override val scope: AppScope = a
            override val connection: Long = conn
            override fun active(): Boolean = true
        }
        val replies = ArrayDeque<QueueReply>(listOf(
            QueueReply.Got(listOf(row(10, "Hazel Orchard", "Hazel Vane · Adding now")), emptyList(), "Requests (1)", jobALive),
            QueueReply.Got(emptyList(), listOf(row(11, "Hazel Orchard", "Hazel Vane · The request could not be completed. Try again in a moment.")), "Requests", jobBFailed),
        ))
        val requested = mutableListOf<Pair<Long, List<String>>>()
        val q = RequestsQueue(
            person = person,
            scope = backgroundScope,
            liveTarget = MutableStateFlow<QueueTarget?>(target),
            currentScope = MutableStateFlow<AppScope?>(a),
            front = MutableStateFlow(true),
            interactive = { true },
            requestsPage = MutableStateFlow(false),
            ownWork = MutableStateFlow(false),
            read = { replies.removeFirst() },
            onAlbumsRequested = { under, releases -> requested += under to releases },
        )
        runCurrent()
        assertEquals(setOf("rg-retry"), q.state.value.liveAlbums(conn))
        q.refresh()
        runCurrent()
        assertTrue(q.state.value.liveAlbums(conn).isEmpty())
        assertTrue("must not mark Requested when newer failure exists for same release", requested.isEmpty())
    }

    @Test
    fun onAlbumsRequestedRunsBeforeQueuePublishesUnlockedRow() = runTest {
        val a = scope(1)
        val person = checkNotNull(a.person)
        val conn = 79L
        val release = "5e1f0000-0000-4000-8000-000000001901"
        val liveItem = buildJsonArray {
            add(buildJsonObject {
                put("job", 15)
                put("kind", "album")
                put("release", release)
                put("artist_id", "5e1f0000-0000-4000-8000-000000000019")
                put("title", "Birch Orchard")
                put("artist", "Birch Vane")
                put("cover", "")
                put("state", buildJsonObject { put("state", "working") })
            })
        }
        val target = object : QueueTarget {
            override val scope: AppScope = a
            override val connection: Long = conn
            override fun active(): Boolean = true
        }
        val replies = ArrayDeque<QueueReply>(listOf(
            QueueReply.Got(listOf(row(15, "Birch Orchard", "Birch Vane · Adding now")), emptyList(), "Requests (1)", liveItem),
            QueueReply.Got(emptyList(), emptyList(), "Requests", buildJsonArray {}),
        ))
        val acceptedRecorded = java.util.concurrent.atomic.AtomicBoolean(false)
        val liveStillPresentDuringCallback = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var q: RequestsQueue
        q = RequestsQueue(
            person = person,
            scope = backgroundScope,
            liveTarget = MutableStateFlow<QueueTarget?>(target),
            currentScope = MutableStateFlow<AppScope?>(a),
            front = MutableStateFlow(true),
            interactive = { true },
            requestsPage = MutableStateFlow(false),
            ownWork = MutableStateFlow(false),
            read = { replies.removeFirst() },
            onAlbumsRequested = { _, releases ->
                if (release in releases) {
                    liveStillPresentDuringCallback.set(release in q.state.value.liveAlbums(conn))
                    acceptedRecorded.set(true)
                }
            },
        )
        runCurrent()
        assertEquals(setOf(release), q.state.value.liveAlbums(conn))
        q.refresh()
        runCurrent()
        assertTrue("acceptance callback must have run", acceptedRecorded.get())
        assertTrue("queue must record acceptance BEFORE publishing the unlocked row", liveStillPresentDuringCallback.get())
        assertTrue(q.state.value.liveAlbums(conn).isEmpty())
    }

    @Test
    fun playbackContainsZeroReferencesToRequests() {
        val playbackDir = File("src/main/kotlin/org/medianexus/music/playback")
        assertTrue(playbackDir.isDirectory)
        val hits = playbackDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { idx, line ->
                if (line.contains("RequestsQueue") || line.contains("RequestsRouter") || line.contains("RequestsPages") || line.contains("org.medianexus.music.requests")) {
                    "${file.name}:${idx + 1}: $line"
                } else null
            }
        }.toList()
        assertEquals("playback/ must not reference requests", emptyList<String>(), hits)
    }
}
