package org.medianexus.music.nexus

import kotlinx.coroutines.CancellableContinuation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** The core's session identity, with its unsigned numbers preserved for the trip back. */
internal class AppScope(val wire: JsonObject) {
    val life get() = wire["life"]

    val person: String?
        get() {
            val backend = wire["backend"] as? JsonPrimitive ?: return null
            val account = wire["account"] as? JsonPrimitive ?: return null
            return Folders.personOf(KeptAccount("", backend.content, account.content))
        }

    override fun equals(other: Any?) = other is AppScope && wire == other.wire
    override fun hashCode() = wire.hashCode()

    fun sameSession(other: AppScope) = wire - "life" == other.wire - "life"

    fun matchesKept(saved: JsonObject?): Boolean {
        saved ?: return false
        val revoke = saved["sign_out"] as? JsonObject ?: return false
        return saved["backend_id"] == wire["backend"] &&
            saved["account"] == wire["account"] &&
            revoke["session"] == wire["session"] &&
            saved["restore"] == wire["restore"] &&
            saved["life"] == life
    }
}

internal data class SharingSession(val app: AppSession, val capable: Boolean, val owner: JsonObject) {
    val scope get() = app.scope
    val person = Folders.personOf(KeptAccount("", (owner.getValue("backend") as JsonPrimitive).content, (owner.getValue("account") as JsonPrimitive).content))
}

internal data class SharingFetch(val scope: AppScope, val number: JsonPrimitive, val kind: String, val cursor: JsonPrimitive?) {
    companion object {
        fun read(value: JsonObject): SharingFetch? {
            val scope = value["scope"] as? JsonObject ?: return null
            val number = value["fetch"] as? JsonPrimitive ?: return null
            val kind = (value["kind"] as? JsonPrimitive)?.contentOrNull ?: return null
            return SharingFetch(AppScope(scope), number, kind, value["cursor"] as? JsonPrimitive)
        }
    }
}

/** `checking` (core C34): not verified, and the session's check is out or due within 15 s; the
 *  screens say "checking" exactly while it is true, "can't reach" otherwise. */
internal data class AppSession(val scope: AppScope, val offline: Boolean, val verified: Boolean, val statsOverview: Boolean = false, val checking: Boolean = false) {
    companion object {
        fun read(value: JsonObject): AppSession? {
            val scope = value["scope"] as? JsonObject ?: return null
            val offline = (value["offline"] as? JsonPrimitive)?.booleanOrNull ?: return null
            val verified = (value["verified"] as? JsonPrimitive)?.booleanOrNull ?: return null
            val checking = (value["checking"] as? JsonPrimitive)?.booleanOrNull ?: false
            return AppSession(AppScope(scope), offline, verified, checking = checking)
        }
    }
}

internal class FeaturePost(val path: String, val body: String) {
    val deletesHistory get() = path == "/nexus/api/delete-listening-data"

    companion object {
        fun read(value: JsonObject): FeaturePost? {
            val path = (value["path"] as? JsonPrimitive)?.contentOrNull ?: return null
            val body = (value["body"] as? JsonPrimitive)?.contentOrNull ?: return null
            return FeaturePost(path, body)
        }
    }
}

internal sealed interface FeatureResult {
    class Checked(val status: Int, val body: String, val clock: SharingClock.Sample? = null) : FeatureResult
    data object Stopped : FeatureResult
    data object Invalid : FeatureResult
    data object Unreachable : FeatureResult
    data object HelloPending : FeatureResult
    data object NotAvailable : FeatureResult

    companion object {
        fun fromCore(result: String, staged: Checked?): FeatureResult = when (result) {
            "checked" -> staged ?: Invalid
            "unreachable" -> Unreachable
            "invalid" -> Invalid
            "hello_pending" -> HelloPending
            "not_available" -> NotAvailable
            else -> Stopped
        }
    }
}

/** Staging belongs to the driver thread. The send grant also checks the caller's cancellation. */
internal class FeatureFlight(
    val scope: AppScope,
    val deletesHistory: Boolean,
    val sharing: Boolean,
    val continuation: CancellableContinuation<FeatureResult>,
    val allowed: () -> Boolean,
) {
    var ask: JsonPrimitive? = null
    var answer: FeatureResult.Checked? = null
}

/** A Rust Requests operation keeps this endpoint for its entire lifetime. */
internal class FeatureEndpoint(val nexus: Nexus, val scope: AppScope, private val allowed: () -> Boolean = { true }) {
    val identity = numbers.incrementAndGet()

    fun active(): Boolean = nexus.featureOnline(scope) && allowed()

    private companion object {
        val numbers = java.util.concurrent.atomic.AtomicLong()
    }
}
