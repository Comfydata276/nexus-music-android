package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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
    private var loaded = false
    private var kept: JsonObject? = null

    suspend fun seed(owner: JsonObject, settings: Settings, account: String, added: Added, now: Long, allowed: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (!settings.sync || !allowed()) return@withContext false
            val (choices, tag) = Belongs.seedChoices(settings, account) ?: return@withContext false
            val dates = added.seedNotes() ?: return@withContext false
            work(owner, "seed", allowed) {
                put("enabled", true)
                put("local", buildJsonObject {
                    put("choices", choices)
                    put("choices_owned", true)
                    put("added", json.encodeToJsonElement(dates))
                    put("added_owned", true)
                    put("waiting_tag", tag)
                    put("now", now)
                })
            } != null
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
            val result = Core.nexusSharing(buildJsonObject {
                put("step", "record_state")
                put("turn", buildJsonObject {
                    put("owner", owner)
                    put("state", kept ?: JsonNull)
                    put("work", buildJsonObject { put("kind", kind); fields() })
                })
            }) as? JsonObject ?: throw IOException("The record state couldn't be read.")
            val after = result["state"] as? JsonObject ?: throw IOException("The record state couldn't be read.")
            if (!allowed()) return@withLock null
            if (after != kept) {
                loaded = false
                writeAtomically(file, after.toString().toByteArray(), durable = true)
                kept = after
                loaded = true
            }
            result["result"] ?: JsonNull
        }
    }

    private fun read(): JsonObject? = try {
        val bytes = Files.readAllBytes(file.toPath())
        org.medianexus.music.store.syncDirOrFail(file.parentFile!!)
        Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            ?: throw IOException("The record state couldn't be read.")
    } catch (_: NoSuchFileException) {
        null
    } catch (e: kotlinx.serialization.SerializationException) {
        throw IOException("The record state couldn't be read.", e)
    }

    private companion object {
        val json = Json { classDiscriminator = "kind"; encodeDefaults = true }
    }
}
