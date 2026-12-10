package org.medianexus.music.requests

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeatureEndpoint
import org.medianexus.music.nexus.Nexus

internal object RequestsWords {
    private val words by lazy { Core.nexusRequestStep(buildJsonObject { put("step", "words") }) }
    operator fun get(name: String): String = words.getValue(name).jsonPrimitive.content
}

internal data class RequestsAccess(
    val scope: AppScope? = null,
    val decision: String? = null,
    val observation: String? = null,
    val endpoint: FeatureEndpoint? = null,
) {
    val showsRequests get() = decision == "server"
    val disabled get() = decision == "disabled"
    val reachable get() = observation == "server"
}

/** Each probe belongs to the foreground and the current Nexus session. The core interprets
 * failures against the last checked decision for that session. */
class RequestsRouter internal constructor(
    internal val front: StateFlow<Boolean>,
    internal val interactive: () -> Boolean,
    private val requestsInterval: Long = 30_000,
    private val otherInterval: Long = 300_000,
) {
    private val refresh = MutableStateFlow(0L)
    val requestsPage = MutableStateFlow(false)
    private val selected = MutableStateFlow(RequestsAccess())
    internal val access: StateFlow<RequestsAccess> = selected
    private val usable = MutableStateFlow<FeatureEndpoint?>(null)
    internal val liveEndpoint: StateFlow<FeatureEndpoint?> = usable

    fun refresh() = refresh.update { it + 1 }

    internal fun forPerson(person: String): FeatureEndpoint? = selected.value.endpoint?.takeIf {
        it.scope.person == person && it.active()
    }

    fun visibleTo(person: String): Boolean = access.value.let { it.scope?.person == person && it.showsRequests }

    internal suspend fun follow(nexus: Nexus) {
        var lastScope: AppScope? = null
        var lastProbe = 0L
        var lastForced = 0L
        var uponReturn = true
        fun now() = System.nanoTime() / 1_000_000
        // (The session without `checking`: a flip of it alone is no reason to probe again. M3.)
        val session = nexus.appSession.map { it?.copy(checking = false) }.distinctUntilChanged()
        combine(nexus.requestsScope, session, front, requestsPage, refresh) { scope, session, visible, onPage, asked ->
            Probe(scope, session, visible, onPage, asked)
        }.distinctUntilChanged().collectLatest { (scope, session, visible, onPage, forced) ->
            if (scope == null) {
                selected.value = RequestsAccess()
                usable.value = null
                uponReturn = true
                return@collectLatest
            }

            val prior = selected.value.takeIf { it.scope?.sameSession(scope) == true }
            selected.value = RequestsAccess(scope, prior?.decision, prior?.observation, prior?.endpoint?.takeIf { it.scope == scope })
            if (session == null || session.scope != scope || !visible || !interactive() || session.offline || !session.verified) {
                usable.value = null
                uponReturn = true
                return@collectLatest
            }
            val interval = if (onPage) requestsInterval else otherInterval
            if (!uponReturn && lastScope == scope && lastForced == forced) {
                delay((lastProbe + interval - now()).coerceAtLeast(0))
            }
            val probe = FeatureEndpoint(nexus, scope) { front.value && interactive() }
            while (probe.active()) {
                lastScope = scope
                lastForced = forced
                lastProbe = now()
                uponReturn = false
                val previous = selected.value.decision
                val reply = try {
                    Core.nexusRequestsStatus(probe, previous)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed(previous)
                }
                if (!probe.active()) {
                    usable.value = null
                    return@collectLatest
                }
                val decision = reply["decision"]?.jsonPrimitive?.contentOrNull
                val state = reply["state"]?.jsonPrimitive?.contentOrNull
                val endpoint = if (decision == "server") selected.value.endpoint ?: endpoint(nexus, scope) else null
                selected.value = RequestsAccess(scope, decision, state, endpoint)
                usable.value = endpoint?.takeIf { state == "server" }
                delay((lastProbe + interval - now()).coerceAtLeast(1))
            }
        }
    }

    internal fun temporarilyUnavailable(endpoint: FeatureEndpoint) {
        selected.update { current ->
            if (current.endpoint === endpoint && current.reachable) current.copy(observation = "unavailable")
            else current
        }
        usable.update { current -> if (current === endpoint) null else current }
    }

    private fun endpoint(nexus: Nexus, scope: AppScope): FeatureEndpoint {
        lateinit var endpoint: FeatureEndpoint
        endpoint = FeatureEndpoint(nexus, scope) {
            front.value && interactive() && selected.value.let { it.endpoint === endpoint && it.reachable }
        }
        return endpoint
    }

    private fun failed(previous: String?): JsonObject = Core.nexusRequestStep(buildJsonObject {
        put("step", "status_unavailable")
        previous?.let { put("previous", it) }
    })

    private data class Probe(
        val scope: AppScope?,
        val session: org.medianexus.music.nexus.AppSession?,
        val visible: Boolean,
        val onPage: Boolean,
        val refresh: Long,
    )
}
