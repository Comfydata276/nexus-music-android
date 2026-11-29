package org.medianexus.music.requests

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.store.writeAtomically

/** Saves the owner-scoped notice before deleting the files it describes. Connection files and
 * sealed credentials are unlinked without opening them or asking Android Keystore for a key.
 * The batch preference is the only field copied from the old connection file. */
internal class RequestsUpgrade(
    private val files: File,
    private val cache: File,
    private val privateFiles: File,
) {
    @Serializable
    private data class State(
        val complete: Boolean = false,
        val notices: Map<String, String> = emptyMap(),
        val batchSingles: Map<String, Boolean> = emptyMap(),
    )

    private val record = File(privateFiles, "requests-upgrade.json")
    private val turn = Mutex()
    private val pending = MutableStateFlow<Map<String, String>>(emptyMap())
    val notices = pending.asStateFlow()
    private val preferences = MutableStateFlow<Map<String, Boolean>?>(null)
    val batchSingles = preferences.asStateFlow()

    suspend fun run() = onDisk {
        val before = read()
        if (before.complete) {
            preferences.value = before.batchSingles
            pending.value = before.notices
            return@onDisk
        }
        val accounts = children(File(files, "accounts")).filter(File::isDirectory)
        val next = before.notices.toMutableMap()
        val singles = before.batchSingles.toMutableMap()
        for (account in accounts) {
            val text = summary(account)
            if (text.isNotBlank() && account.name !in next) next[account.name] = text
            if (account.name !in singles) previousSingles(account)?.let { singles[account.name] = it }
        }
        val prepared = State(notices = next, batchSingles = singles)
        if (prepared != before) keep(prepared)
        preferences.value = singles

        val credentials = File(privateFiles, "requests")
        if (credentials.exists() && !credentials.deleteRecursively()) throw IOException()
        for (account in accounts) {
            for (file in children(account).filter { retired(it.name, accountFiles) }) remove(file)
        }
        for (account in children(File(cache, "accounts")).filter(File::isDirectory)) {
            for (file in children(File(account, "pages")).filter { retired(it.name, requestPages) }) remove(file)
        }
        val covers = File(cache, "web-covers")
        if (covers.exists() && !covers.deleteRecursively()) throw IOException()
        keep(prepared.copy(complete = true))
        pending.value = next
    }.also {
        preferences.compareAndSet(null, emptyMap())
    }

    suspend fun acknowledge(account: String) = onDisk {
        val current = read()
        if (current.complete && account in current.notices) {
            val remaining = current.notices - account
            keep(current.copy(notices = remaining))
            pending.value = remaining
        }
    }

    suspend fun setBatchSingles(account: String, include: Boolean) = onDisk {
        val current = read()
        val next = current.batchSingles + (account to include)
        keep(current.copy(batchSingles = next))
        preferences.value = next
    }

    private fun previousSingles(account: File): Boolean? {
        val text = legacyText(account, "requests.json") ?: return null
        val item = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        val preference = item?.get("singles") as? JsonPrimitive
        return preference?.takeUnless { it.isString }?.booleanOrNull
    }

    private fun summary(dir: File): String {
        val asked = legacyText(dir, "asked.json")
        val batch = legacyText(dir, "asking.json")
        if (asked == null && batch == null) return ""
        return Core.nexusRequestStep(buildJsonObject {
            put("step", "retired")
            asked?.let { put("asked", it) }
            batch?.let { put("batch", it) }
        }).getValue("notice").jsonPrimitive.content
    }

    private fun legacyText(dir: File, name: String): String? {
        val file = File(dir, name)
        if (!file.isFile) {
            return if (children(dir).any { retired(it.name, setOf(name)) && it.isFile }) "[" else null
        }
        if (file.length() > MAX_NOTICE_SOURCE) return "["
        return try {
            file.readText()
        } catch (_: IOException) {
            "["
        }
    }

    private fun read(): State {
        if (!record.exists()) return State()
        val text = record.readText()
        return try {
            Json.decodeFromString<State>(text)
        } catch (_: IllegalArgumentException) {
            State()
        }
    }

    private fun keep(state: State) = writeAtomically(record, Json.encodeToString(state).encodeToByteArray(), durable = true)

    private suspend fun onDisk(action: () -> Unit): Boolean = withContext(Dispatchers.IO) {
        turn.withLock {
            try {
                action()
                true
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: org.medianexus.music.core.CoreException) {
                false
            }
        }
    }

    private companion object {
        const val MAX_NOTICE_SOURCE = 2 * 1024 * 1024
        val accountFiles = setOf("requests.on", "requests.json", "asked.json", "asking.json", "arrivals.json", "suggestions.json")
        val requestPages = setOf("requests.json", "outside-artist.json", "outside-album.json", "outside-search.json")

        fun children(dir: File): Array<File> = dir.listFiles() ?: if (dir.exists()) throw IOException() else emptyArray()

        fun remove(file: File) {
            if (!file.delete() && file.exists()) throw IOException()
        }

        fun retired(name: String, names: Set<String>): Boolean = names.any { retired ->
            name == retired || name == "$retired.part" || name == "$retired.tmp" ||
                (name.startsWith(".$retired.") && name.endsWith(".tmp")) ||
                name.startsWith("${retired.substringBeforeLast('.')}.damaged-")
        }
    }
}
