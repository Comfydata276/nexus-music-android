package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.medianexus.music.core.Change
import org.medianexus.music.core.Core
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeaturePost
import org.medianexus.music.nexus.FeatureResult
import org.medianexus.music.store.Added
import org.medianexus.music.store.Settings
import org.medianexus.music.store.writeAtomically

/**
 * The adopted profile's record and shared number stream. An edit or reservation is
 * usable only after the corresponding replacement state is on disk. No HTTP call
 * holds this lock and each returned value belongs to the supplied owner.
 */
internal class PhoneRecord(private val file: File) {
    private val turn = Mutex()
    private val writerFile = File(file.parentFile, "${file.nameWithoutExtension}-writer.json")
    private var loaded = false
    private var kept: JsonObject? = null
    private var checkpointGeneration = ORIGINAL_GENERATION

    sealed interface SeedPlan {
        data object Ready : SeedPlan
        data object Waiting : SeedPlan
        data class Refused(val words: String) : SeedPlan
    }

    suspend fun seed(owner: JsonObject, settings: Settings, account: String, added: Added, now: Long, allowed: () -> Boolean): SeedPlan =
        withContext(Dispatchers.IO) {
            if (!settings.sync || !allowed()) return@withContext SeedPlan.Waiting
            val (choices, tag) = Belongs.seedChoices(settings, account) ?: return@withContext SeedPlan.Waiting
            val dates = added.seedNotes() ?: return@withContext SeedPlan.Waiting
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
            if (!loaded) {
                kept = read()
                loaded = true
            }
            (kept?.get("stream") as? JsonObject)?.get("scope") as? JsonObject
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

    suspend fun shown(owner: JsonObject, allowed: () -> Boolean): JsonObject? =
        work(owner, "shown", allowed) as? JsonObject

    suspend fun openRead(owner: JsonObject, allowed: () -> Boolean): JsonObject? =
        work(owner, "open_read", allowed) as? JsonObject

    suspend fun applyRead(
        owner: JsonObject, scope: AppScope, base: JsonObject, replies: List<FeatureResult.Checked>, allowed: () -> Boolean,
    ): JsonObject? = work(owner, "apply_read", allowed) {
        put("scope", scope.wire)
        put("base", base)
        put("replies", kotlinx.serialization.json.JsonArray(replies.map { reply ->
            buildJsonObject { put("status", reply.status); put("body", reply.body) }
        }))
    } as? JsonObject

    suspend fun acknowledgedQueueChoice(owner: JsonObject, allowed: () -> Boolean): JsonElement? =
        work(owner, "queue_acknowledged", allowed)

    suspend fun abandonQueueWrite(owner: JsonObject, allowed: () -> Boolean) {
        work(owner, "queue_abandon", allowed)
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

    private suspend fun work(
        owner: JsonObject, kind: String, allowed: () -> Boolean, fields: JsonObjectBuilder.() -> Unit = {},
    ): JsonElement? = withContext(Dispatchers.IO) {
        turn.withLock {
            if (!allowed()) return@withLock null
            if (!loaded) {
                kept = read()
                loaded = true
            }
            val before = kept
            val queueOnly = kind.startsWith("queue_")
            val beforeScope = (before?.get("stream") as? JsonObject)?.get("scope")
            // Record work alone carries the replica and outbox to a newer restore.
            if (queueOnly && beforeScope != owner) return@withLock null
            val input = if (queueOnly && before != null) queueState(before) else before
            val result = Core.nexusSharing(buildJsonObject {
                put("step", "record_state")
                put("turn", buildJsonObject {
                    put("owner", owner)
                    put("state", input ?: JsonNull)
                    put("work", buildJsonObject { put("kind", kind); fields() })
                })
            }) as? JsonObject ?: throw IOException("The record state couldn't be read.")
            if (!allowed()) return@withLock null
            val outcome = result["result"] ?: JsonNull
            if (kind == "seed" && (outcome as? JsonObject)?.containsKey("refused") == true) return@withLock outcome
            val after = result["state"] as? JsonObject ?: throw IOException("The record state couldn't be read.")
            val next = if (queueOnly && before != null) JsonObject(before + writerFields(after)) else after
            if (next != before) {
                val onlyWriter = before != null && beforeScope == owner &&
                    (queueOnly || before - WRITER_FIELDS == next - WRITER_FIELDS)
                loaded = false
                if (onlyWriter) {
                    keep(writerFile, writerFields(next), checkpointGeneration)
                } else {
                    val generation = UUID.randomUUID().toString()
                    keep(file, next, generation)
                    checkpointGeneration = generation
                }
                kept = next
                loaded = true
            }
            outcome
        }
    }

    private fun writerFields(state: JsonObject): Map<String, JsonElement> = state.filterKeys { it in WRITER_FIELDS }

    // The queue uses the exact shared stream without decoding the record replica.
    private fun queueState(state: JsonObject): JsonObject = buildJsonObject {
        writerFields(state).forEach { (key, value) -> put(key, value) }
        put("pending", JsonArray(emptyList()))
        put("held", JsonArray(emptyList()))
        put("seed", "waiting_for_local")
        put("revision", JsonNull)
        put("observed", 0)
        put("items", JsonArray(emptyList()))
    }

    private fun keep(path: File, state: Map<String, JsonElement>, generation: String) {
        writeAtomically(path, JsonObject(state + (GENERATION to JsonPrimitive(generation))).toString().toByteArray(), durable = true)
    }

    private fun read(): JsonObject? {
        val base = read(file) ?: return null
        checkpointGeneration = base[GENERATION]?.let {
            (it as? JsonPrimitive)?.takeIf { field -> field.isString }?.content
                ?: throw IOException("The shared checkpoint generation couldn't be read.")
        } ?: ORIGINAL_GENERATION
        val writer = read(writerFile)
        val fresh = writer?.takeIf { (it[GENERATION] as? JsonPrimitive)?.contentOrNull == checkpointGeneration }
        if (fresh != null && writerFields(fresh).keys != WRITER_FIELDS) throw IOException("The shared writer state couldn't be read.")
        return JsonObject(base - GENERATION + fresh?.let(::writerFields).orEmpty())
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
        val WRITER_FIELDS = setOf("stream", "queue")
        const val GENERATION = "_writer_generation"
        const val ORIGINAL_GENERATION = "before-split"
        val json = Json { classDiscriminator = "kind"; encodeDefaults = true }
    }
}
