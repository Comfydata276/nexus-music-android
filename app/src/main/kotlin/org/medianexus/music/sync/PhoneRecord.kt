package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.medianexus.music.core.Change
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeaturePost
import org.medianexus.music.nexus.FeatureResult
import org.medianexus.music.nexus.Folders
import org.medianexus.music.nexus.KeptAccount
import org.medianexus.music.store.Added
import org.medianexus.music.store.Settings
import org.medianexus.music.store.writeAtomically

/**
 * The adopted profile's record and shared number stream. An edit or reservation is
 * usable only after the corresponding replacement state is on disk. No HTTP call
 * holds this lock and each returned value belongs to the supplied owner.
 */
internal class PhoneRecord(private val file: File, private val unreadable: () -> Unit = {}) {
    private val turn = Mutex()
    private val id = ids.incrementAndGet()
    private val writerFile = File(file.parentFile, "${file.nameWithoutExtension}-writer.json")
    private var opened = false
    private var durableOwner: JsonObject? = null
    private var journal: RecordJournal? = null
    private val writes = RecordWrites()

    internal suspend fun writeCounts(): JsonObject = turn.withLock { writes.read() }

    sealed interface SeedPlan {
        data object Ready : SeedPlan
        data object Waiting : SeedPlan
        data class Refused(val words: String) : SeedPlan
    }

    suspend fun seed(owner: JsonObject, settings: Settings, account: String, added: Added, now: Long, allowed: () -> Boolean): SeedPlan =
        withContext(Dispatchers.IO) {
            if (!settings.sync || !allowed()) return@withContext SeedPlan.Waiting
            val (choices, tag) = Belongs.seedChoices(settings, account) ?: return@withContext SeedPlan.Waiting
            val dates = added.seedNotes() ?: return@withContext SeedPlan.Refused(
                "This phone's playlist dates couldn't be read. Sharing will try again at the next start.",
            )
            val result = work(owner, "seed", allowed) {
                put("enabled", true)
                put("local", buildJsonObject {
                    put("choices", choices)
                    put("choices_owned", true)
                    put("added", json.encodeToJsonElement(dates))
                    put("added_owned", true)
                    put("waiting_tag", tag)
                    put("now", now)
                })
            } ?: return@withContext SeedPlan.Waiting
            val refused = ((result as? JsonObject)?.get("refused") as? JsonPrimitive)?.contentOrNull
            if (refused != null) SeedPlan.Refused(refused) else SeedPlan.Ready
        }

    /** Offline edits stay with the scope that was last made durable. */
    suspend fun keptOwner(allowed: () -> Boolean): JsonObject? = withContext(Dispatchers.IO) {
        turn.withLock {
            if (!allowed()) return@withLock null
            open()
            durableOwner
        }
    }

    suspend fun choice(owner: JsonObject, change: Change, now: Long, allowed: () -> Boolean): Boolean =
        work(owner, "choice", allowed) {
            put("at", now)
            put("change", json.encodeToJsonElement(Change.serializer(), change))
        } != null

    suspend fun dates(owner: JsonObject, batches: List<Added.DateIntent>, allowed: () -> Boolean): Long? =
        (work(owner, "dates", allowed) {
            put("batches", json.encodeToJsonElement(batches))
        } as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()

    suspend fun reserve(owner: JsonObject, now: Long, allowed: () -> Boolean): FeaturePost? =
        (work(owner, "reserve", allowed) { put("sent_at", now) } as? JsonObject)?.let(FeaturePost::read)

    suspend fun finish(owner: JsonObject, scope: AppScope, reply: FeatureResult.Checked, allowed: () -> Boolean): JsonElement? =
        work(owner, "finish", allowed) {
            put("scope", scope.wire)
            put("status", reply.status)
            put("body", reply.body)
        }

    suspend fun notice(owner: JsonObject, allowed: () -> Boolean): String? =
        (work(owner, "notice", allowed) as? JsonPrimitive)?.contentOrNull

    suspend fun pending(owner: JsonObject, allowed: () -> Boolean): Boolean =
        work(owner, "pending", allowed) == JsonPrimitive(true)

    suspend fun shown(owner: JsonObject, allowed: () -> Boolean): JsonObject? =
        work(owner, "shown", allowed) as? JsonObject

    suspend fun openRead(owner: JsonObject, allowed: () -> Boolean): JsonObject? =
        work(owner, "open_read", allowed) as? JsonObject

    suspend fun applyRead(
        owner: JsonObject, scope: AppScope, base: JsonObject, replies: List<FeatureResult.Checked>, allowed: () -> Boolean,
    ): JsonElement? = work(owner, "apply_read", allowed) {
        put("scope", scope.wire)
        put("base", base)
        put("replies", kotlinx.serialization.json.JsonArray(replies.map { reply ->
            buildJsonObject { put("status", reply.status); put("body", reply.body) }
        }))
    }

    suspend fun acknowledgedQueueChoice(owner: JsonObject, allowed: () -> Boolean): JsonElement? =
        work(owner, "queue_acknowledged", allowed)

    suspend fun abandonQueueWrite(owner: JsonObject, allowed: () -> Boolean) {
        work(owner, "queue_abandon", allowed)
    }

    /** Forget the local capture without disturbing the record outbox or its write numbering. */
    suspend fun forgetQueue(person: String) = withContext(Dispatchers.IO) {
        turn.withLock {
            open()
            val owner = durableOwner ?: return@withLock
            val backend = (owner["backend"] as? JsonPrimitive)?.contentOrNull ?: return@withLock
            val account = (owner["account"] as? JsonPrimitive)?.contentOrNull ?: return@withLock
            if (Folders.personOf(KeptAccount("", backend, account)) != person) return@withLock
            try {
                resident("turn") {
                    put("entry", buildJsonObject {
                        put("owner", owner)
                        put("work", buildJsonObject { put("kind", "queue_forget") })
                    })
                }
                // Replace the checkpoint even after an acknowledged capture: old journal
                // entries still contain the queue and would otherwise survive on disk.
                checkpoint()
                RecordJournal.discardObsolete(file)
                Files.deleteIfExists(writerFile.toPath())
                org.medianexus.music.store.syncDirOrFail(file.parentFile!!)
            } catch (error: Exception) {
                close()
                throw error
            }
        }
    }

    suspend fun reserveQueue(
        owner: JsonObject, choice: JsonElement, capture: JsonObject, now: Long, clock: JsonObject?, allowed: () -> Boolean,
    ): FeaturePost? = (work(owner, "queue_reserve", allowed) {
        put("choice", choice)
        put("capture", capture)
        put("sent_at", now)
        put("clock", clock ?: JsonNull)
    } as? JsonObject)?.let(FeaturePost::read)

    suspend fun finishQueue(
        owner: JsonObject, scope: AppScope, reply: FeatureResult.Checked, allowed: () -> Boolean,
    ): JsonObject? = work(owner, "queue_finish", allowed) {
        put("scope", scope.wire)
        put("status", reply.status)
        put("body", reply.body)
    } as? JsonObject

    /** A transport failure must release the shared number stream even if playback paused. */
    suspend fun settleQueueWrite(
        owner: JsonObject,
        scope: AppScope,
        allowed: () -> Boolean,
        send: suspend () -> FeatureResult.Checked?,
    ): JsonObject? {
        var finished: JsonObject? = null
        try {
            val reply = send()?.takeIf { it.status == 200 } ?: return null
            finished = finishQueue(owner, scope, reply, allowed)
            return finished
        } finally {
            if (finished == null) withContext(NonCancellable) {
                // The queue writer is serialized. A move to a new owner is still
                // rejected by the storage turn itself.
                abandonQueueWrite(owner) { true }
            }
        }
    }

    private suspend fun work(
        owner: JsonObject, kind: String, allowed: () -> Boolean, fields: JsonObjectBuilder.() -> Unit = {},
    ): JsonElement? = withContext(Dispatchers.IO) {
        turn.withLock {
            if (!allowed()) return@withLock null
            open()
            if (journal == null && kind != "seed") {
                unreadable()
                throw IOException("The sharing checkpoint is missing.")
            }
            val queueOnly = kind.startsWith("queue_")
            if (queueOnly && durableOwner != owner) return@withLock null
            try {
                if (!opened) {
                    resident("open") { put("owner", owner); put("base", JsonNull) }
                    opened = true
                }
                val entry = buildJsonObject {
                    put("owner", owner)
                    put("work", buildJsonObject { put("kind", kind); fields() })
                }
                val outcome = resident("turn") { put("entry", entry) } as? JsonObject
                    ?: throw IOException("The shared record couldn't be read.")
                if (!allowed()) {
                    close()
                    return@withLock null
                }
                val result = outcome["result"] ?: JsonNull
                if ((outcome["changed"] as? JsonPrimitive)?.booleanOrNull == true) {
                    val log = journal
                    if (log == null) {
                        checkpoint()
                    } else {
                        log.append(entry)
                        val finished = (outcome["seed_finished"] as? JsonPrimitive)?.booleanOrNull == true
                        // Ordinary queue traffic seals small parts without rewriting the base.
                        // Keep long-lived logs bounded when actual record work is done.
                        val seeding = (outcome["seed_active"] as? JsonPrimitive)?.booleanOrNull == true
                        if (finished || !seeding && !queueOnly && kind != "reserve" && log.count >= COMPACT_AT) checkpoint()
                    }
                    durableOwner = owner
                } else if (durableOwner == null) {
                    close()
                }
                result
            } catch (error: Exception) {
                close()
                throw error
            }
        }
    }

    private fun resident(kind: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonElement =
        Core.nexusSharing(buildJsonObject {
            put("step", "record_resident")
            put("action", buildJsonObject {
                put("id", id)
                put("kind", kind)
                fields()
            })
        })

    private fun open() {
        if (opened) return
        try {
            openCheckpoint()
        } catch (error: Exception) {
            close()
            if (error is IOException || error is CoreException || error is IllegalArgumentException) unreadable()
            throw error
        }
    }

    private fun openCheckpoint() {
        val base = read(file) ?: return
        val generation = base[GENERATION]?.let {
            (it as? JsonPrimitive)?.takeIf { field -> field.isString }?.content
                ?.takeIf { field -> field.matches(GENERATION_SHAPE) }
                ?: throw IOException("The shared checkpoint generation couldn't be read.")
        } ?: ORIGINAL_GENERATION
        val writer = read(writerFile)
        val fresh = writer?.takeIf { (it[GENERATION] as? JsonPrimitive)?.contentOrNull == generation }
        val olderFields = fresh?.filterKeys { it in WRITER_FIELDS }.orEmpty()
        if (fresh != null && olderFields.keys != WRITER_FIELDS) throw IOException("The shared writer state couldn't be read.")
        val state = JsonObject(base - GENERATION + olderFields)
        val owner = (state["stream"] as? JsonObject)?.get("scope") as? JsonObject
            ?: throw IOException("The owner of the shared record couldn't be read.")
        val log = RecordJournal(file, generation, writes)
        resident("open") { put("owner", owner); put("base", state) }
        opened = true
        durableOwner = owner
        log.replay { entries ->
            val result = resident("replay") { put("entries", JsonArray(entries)) } as? JsonObject
            durableOwner = result?.get("owner") as? JsonObject
                ?: throw IOException("The owner of the record journal couldn't be read.")
        }
        journal = log
    }

    private fun checkpoint() {
        val state = resident("snapshot") as? JsonObject ?: throw IOException("The shared record couldn't be read.")
        val generation = UUID.randomUUID().toString()
        val bytes = JsonObject(state + (GENERATION to JsonPrimitive(generation))).toString().toByteArray()
        writeAtomically(file, bytes, durable = true)
        writes.baseCount++
        writes.bytes += bytes.size
        writes.fileFlushes++
        writes.directoryFlushes++
        journal?.discard()
        writerFile.delete()
        journal = RecordJournal(file, generation, writes)
    }

    private fun close() {
        if (opened) runCatching { resident("close") }
        opened = false
        durableOwner = null
        journal = null
    }

    private fun read(path: File): JsonObject? = try {
        val bytes = Files.readAllBytes(path.toPath())
        org.medianexus.music.store.syncDirOrFail(path.parentFile!!)
        Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            ?: throw IOException("The record state couldn't be read.")
    } catch (_: NoSuchFileException) {
        null
    } catch (e: kotlinx.serialization.SerializationException) {
        throw IOException("The record state couldn't be read.", e)
    }

    private companion object {
        val ids = AtomicLong()
        val GENERATION_SHAPE = Regex("[A-Za-z0-9-]{1,64}")
        const val COMPACT_AT = 4096
        val WRITER_FIELDS = setOf("stream", "queue")
        const val GENERATION = "_writer_generation"
        const val ORIGINAL_GENERATION = "before-split"
        val json = Json { classDiscriminator = "kind"; encodeDefaults = true }
    }
}
