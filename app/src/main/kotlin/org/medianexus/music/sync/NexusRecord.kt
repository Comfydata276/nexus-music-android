package org.medianexus.music.sync

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException
import org.medianexus.music.core.Shown
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeaturePost
import org.medianexus.music.nexus.FeatureResult
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.SharingFetch
import org.medianexus.music.nexus.SharingSession
import org.medianexus.music.store.Account
import org.medianexus.music.store.Added
import org.medianexus.music.store.SettingsStore

/** Sharing posts (the shared record and the saved queue) in flight at once: of core's app
 *  calls in flight, what requests leave them (see `RequestsDoor`). */
internal const val SHARING_POSTS = 2

/** Runs the local record turns and the authenticated record traffic for one account. */
internal class NexusRecord(
    private val account: Account,
    private val profile: SharingProfile,
    private val settings: SettingsStore,
    private val added: Added,
    private val nexus: Nexus,
    worker: CoroutineScope,
    private val current: () -> Boolean,
    private val note: (String) -> Unit,
) {
    private val phone get() = profile.record
    private val local = Mutex()
    // A confirmed write advances the replica's observed revision. Keep it from
    // overtaking the checked pages of a read, which would force storage to reopen
    // and replay the journal. The HTTP write itself can still proceed.
    private val replicaRead = Mutex()
    private val sharingPosts = Semaphore(SHARING_POSTS)
    private val send = Channel<Unit>(Channel.CONFLATED)
    private var shown: Shown? = null
    private val waiting = MutableStateFlow<String?>(null)
    val notice = waiting.asStateFlow()
    private val pending = MutableStateFlow(false)
    val hasWaiting = pending.asStateFlow()

    suspend fun refreshNotice() = working {
        if (profile.blocked.value) return@working null
        val owner = phone.keptOwner(::currentSettings) ?: return@working null
        waiting.value = phone.notice(owner, ::currentSettings)
        Unit
    }

    init {
        worker.launch(Dispatchers.IO) {
            for (wake in send) working { flush() }
        }
    }

    fun changed() {
        send.trySend(Unit)
    }

    private fun currentSettings() = current() && Belongs.ready(settings.value, account.key)

    fun turn(scope: AppScope): SharingSession? = nexus.sharingSession.value?.takeIf {
        !profile.blocked.value && it.scope == scope && it.capable && it.app.verified && belongs(it) && nexus.featureOnline(scope) &&
            currentSettings() && settings.value.sync
    }

    fun active(scope: AppScope): Boolean = profile.cutOver && turn(scope) != null

    private fun belongs(session: SharingSession): Boolean =
        session.person == account.nexusPerson

    suspend fun start(session: SharingSession, resumedLegacy: () -> Unit, drain: suspend () -> Unit): Boolean = local.withLock {
        val still = networkGuard(session.scope)
        if (!still()) return@withLock false
        if (!profile.cutOver && !profile.cutOver(
                drain, before = added::discardSharingDates, abandoned = {
                    added.discardSharingDates()
                    resumedLegacy()
                },
            ) {
                when (val plan = phone.seed(session.owner, settings.value, account.key, added, seconds(), still)) {
                    PhoneRecord.SeedPlan.Ready -> true
                    PhoneRecord.SeedPlan.Waiting -> false
                    is PhoneRecord.SeedPlan.Refused -> {
                        profile.rememberRefusal(plan.words)
                        false
                    }
                }
            }) return@withLock false
        phone.shown(session.owner, still)?.let { publish(it, still) }
        changed()
        true
    }

    suspend fun choose(did: Chosen.Did): Boolean = local.withLock {
        profile.open()
        if (profile.blocked.value) return@withLock true
        if (!profile.cutOver) return@withLock false
        if (!currentSettings()) return@withLock true
        working {
            val owner = phone.keptOwner(::currentSettings) ?: return@working null
            val at = seconds()
            Chosen.shared(did)?.let { if (!phone.choice(owner, it, at, ::currentSettings)) return@working null }
            settings.commit { before ->
                if (currentSettings() && Belongs.ready(before, account.key)) Chosen.here(before, did, at) else before
            }
            phone.shown(owner, ::currentSettings)?.let { publish(it, ::currentSettings) }
            refreshNotice()
            changed()
        }
        true
    }

    suspend fun fetch(fetch: SharingFetch): JsonPrimitive? =
        working { replicaRead.withLock { readRecord(fetch) } }

    private suspend fun readRecord(fetch: SharingFetch): JsonPrimitive? {
        val turn = turn(fetch.scope)?.takeIf { profile.cutOver } ?: return null
        val still = networkGuard(turn.scope)
        val base = phone.openRead(turn.owner, still) ?: return null
        var cursor: JsonObject = buildJsonObject { put("start", base["revision"] ?: JsonNull) }
        val replies = ArrayList<FeatureResult.Checked>()
        repeat(MAX_RECORD_PAGES) {
            val reply = request("record_read", turn.scope, still) { put("cursor", cursor) } ?: return null
            val page = answer("record_read", turn.scope, reply) ?: return null
            replies.add(reply)
            val next = page["next_cursor"] as? JsonObject
            if (next != null) {
                cursor = next
            } else {
                return local.withLock {
                    val projection = phone.applyRead(turn.owner, turn.scope, base, replies, still) ?: return@withLock null
                    if (projection is JsonObject && !publish(projection, still)) return@withLock null
                    changed()
                    ((page["page"] as? JsonObject)?.get("window") as? JsonObject)?.get("through") as? JsonPrimitive
                }
            }
        }
        return null
    }

    private suspend fun flush() {
        val session = nexus.sharingSession.value
        val turn = session?.let { turn(it.scope) }
        if (turn == null || !profile.cutOver) {
            // Date intents can still be in Added while the record outbox is unable to send.
            val paused = {
                profile.cutOver && !profile.blocked.value && currentSettings() && settings.value.sync &&
                    session != null && session == nexus.sharingSession.value && belongs(session) &&
                    session.app.verified && !session.capable
            }
            pending.value = paused() &&
                (added.pendingDates().isNotEmpty() || phone.pending(checkNotNull(session).owner, paused)) && paused()
            return
        }
        pending.value = false
        val still = networkGuard(turn.scope)
        // A checked response supplies the only clock sample. The core/server judge
        // whether the edit time can be used and retain a retryable edit.
        var changed = false
        var reconcile = false
        try {
            local.withLock {
                val pending = added.pendingDates()
                if (pending.isNotEmpty()) phone.dates(turn.owner, pending, still)?.let { through ->
                    if (still()) added.datesHandedOver(through)
                }
            }
            while (still()) {
                val post = phone.reserve(turn.owner, seconds(), still) ?: return
                val reply = checkedPost(turn.scope, post, still) ?: return
                if (reply.status != 200) return
                org.medianexus.music.downloads.CrashPoints.reached("nexus-record-before-ack")
                val disposition = replicaRead.withLock {
                    local.withLock {
                        (phone.finish(turn.owner, turn.scope, reply, still) as? JsonPrimitive)?.contentOrNull
                    }
                }
                when (disposition) {
                    "confirmed" -> {
                        changed = true
                        reconcile = true
                    }
                    "held" -> changed = true
                    "confirmed_seed", "reserve_again" -> Unit
                    else -> return
                }
            }
        } finally {
            if (changed && still()) {
                local.withLock {
                    phone.shown(turn.owner, still)?.let { publish(it, still) }
                }
                if (reconcile && still()) nexus.refreshSharing(turn.scope)
            }
            refreshNotice()
        }
    }

    fun networkGuard(scope: AppScope): () -> Boolean {
        val standing = settings.value.syncOffs
        return { settings.value.syncOffs == standing && turn(scope) != null }
    }

    private suspend fun publish(projection: JsonObject, allowed: () -> Boolean): Boolean {
        if (!allowed()) return false
        var next: Shown? = null
        val kept = settings.commit { before ->
            if (!allowed() || !Belongs.ready(before, account.key)) before
            else Chosen.withRecord(before, projection, shown).let { (after, visible) -> next = visible; after }
        }
        if (!kept || !allowed()) return false
        shown = next
        val dates = projection["dates"] ?: return true
        added.projectRecord(Json.decodeFromJsonElement(
            kotlinx.serialization.builtins.MapSerializer(
                String.serializer(), kotlinx.serialization.builtins.MapSerializer(String.serializer(), org.medianexus.music.core.Note.serializer()),
            ), dates,
        ), allowed)
        return allowed()
    }

    internal suspend fun request(
        step: String, scope: AppScope, allowed: () -> Boolean, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): FeatureResult.Checked? {
        if (!allowed()) return null
        val wire = Core.nexusSharing(buildJsonObject {
            put("step", step)
            put("scope", scope.wire)
            fields()
        }) as? JsonObject ?: return null
        val post = FeaturePost.read(wire) ?: return null
        return checkedPost(scope, post, allowed)
    }

    internal suspend fun checkedPost(scope: AppScope, request: FeaturePost, allowed: () -> Boolean): FeatureResult.Checked? =
        sharingPosts.withPermit {
            // (Core gives the result as decided, P80 N1: sharing's own permit is checked here.)
            if (allowed()) (nexus.postFeature(scope, request, allowed, sharing = true) as? FeatureResult.Checked)?.takeIf { allowed() } else null
        }

    internal fun answer(route: String, scope: AppScope, result: FeatureResult.Checked): JsonObject? {
        if (result.status != 200) return null
        return Core.nexusSharing(buildJsonObject {
            put("step", "answer")
            put("route", route)
            put("scope", scope.wire)
            put("status", result.status)
            put("body", result.body)
        }) as? JsonObject
    }

    internal suspend fun <T> working(act: suspend () -> T?): T? = try {
        act()
    } catch (_: IOException) {
        note("in step: the shared record couldn't be kept")
        null
    } catch (_: CoreException) {
        note("in step: the shared record couldn't be read")
        null
    }

    private fun seconds() = System.currentTimeMillis() / 1000

    private companion object {
        // Core accepts at most 20,000 records in each replica, with 500 rows a page.
        // A moving server can advance or restart a window while we read it.
        const val MAX_RECORD_PAGES = 80
    }
}
