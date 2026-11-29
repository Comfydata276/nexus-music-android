package org.medianexus.music.nexus

import java.security.SecureRandom
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core

@Serializable
internal data class ListeningStats(
    val starts: ULong,
    val recent: List<Recent>,
    @SerialName("can_delete") val canDelete: Boolean,
) {
    @Serializable
    data class Recent(
        val title: String,
        val artist: String,
        val album: String,
        @SerialName("at_ms") val atMs: Long,
        val whenPlayed: String = "",
    )
}

internal sealed interface ListeningResult<out T> {
    data class Done<T>(val value: T) : ListeningResult<T>
    data class Error(val words: String, val owner: AppScope? = null, val waitS: Long? = null) : ListeningResult<Nothing>
}

/** The last fetched page is for this session and life, including when Offline. */
internal class AccountListening(
    private val currentScope: () -> AppScope?,
    private val post: suspend (AppScope, FeaturePost) -> FeatureResult,
    private val clearRecentlyPlayed: suspend (AppScope) -> Unit,
) {
    constructor(nexus: Nexus, clearRecentlyPlayed: suspend (AppScope) -> Unit) :
        this({ nexus.appSession.value?.scope }, { scope, request -> nexus.postFeature(scope, request) }, clearRecentlyPlayed)

    data class Page(val scope: AppScope, val stats: ListeningStats)

    private val kept = MutableStateFlow<Page?>(null)
    val page: StateFlow<Page?> = kept
    private val random by lazy { SecureRandom() }

    fun cached(scope: AppScope?): ListeningStats? = kept.value?.takeIf { it.scope == scope }?.stats

    @Synchronized
    fun sessionChanged(scope: AppScope?) {
        if (kept.value?.scope != scope) kept.value = null
    }

    @Synchronized
    private fun save(scope: AppScope, stats: ListeningStats): ListeningStats {
        if (currentScope() == scope) kept.value = Page(scope, stats)
        return stats
    }

    suspend fun read(scope: AppScope): ListeningResult<ListeningStats> = inBackground {
        val answer = fetchStats(scope)
        val result = step(scope, "read") { put("answer", answer) }
        val stats = Json.decodeFromJsonElement<ListeningStats>(result)
        val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        ListeningResult.Done(save(scope, stats.copy(
            recent = stats.recent.map { it.copy(whenPlayed = format.format(Date(it.atMs))) },
        )))
    }

    suspend fun delete(scope: AppScope, password: String): ListeningResult<AppScope> = inBackground {
        val stats = try {
            fetchStats(scope)
        } catch (error: ListeningFailure) {
            val now = currentScope()
            if (now != null && now.sameSession(scope) && now != scope) {
                withContext(NonCancellable) { clearRecentlyPlayed(now) }
                save(now, ListeningStats(0u, emptyList(), true))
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
        save(now, ListeningStats(0u, emptyList(), true))
        val confirmed = currentScope()?.takeIf { it.sameSession(scope) && it.life == confirmation["life"] }
        ListeningResult.Done(confirmed ?: throw ListeningFailure(STOPPED))
    }

    private suspend fun fetchStats(scope: AppScope): JsonObject = send(scope, step(scope, "stats"))

    private suspend fun send(scope: AppScope, command: JsonObject): JsonObject {
        val request = FeaturePost.read(command) ?: throw ListeningFailure(INVALID)
        return when (val answer = post(scope, request)) {
            is FeatureResult.Checked -> buildJsonObject { put("status", answer.status); put("body", answer.body) }
            FeatureResult.Invalid, FeatureResult.NotAvailable -> throw ListeningFailure(INVALID)
            FeatureResult.Stopped, FeatureResult.HelloPending -> throw ListeningFailure(STOPPED)
            FeatureResult.Unreachable -> throw ListeningFailure("Couldn't reach your Nexus server.")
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
