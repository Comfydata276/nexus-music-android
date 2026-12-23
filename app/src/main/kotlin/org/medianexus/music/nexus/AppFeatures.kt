package org.medianexus.music.nexus

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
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
internal data class AppSession(
    val scope: AppScope, val offline: Boolean, val verified: Boolean, val statsOverview: Boolean = false,
    val checking: Boolean = false, val lyricsSearch: Boolean = false, val statsLookback: Boolean = false,
    /** The account's name, never its email address. */
    val name: String = "",
) {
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
    data object NoRoom : FeatureResult
    data object HelloPending : FeatureResult
    data object NotAvailable : FeatureResult
    /** C61: a deed that changes data for good (a delete) was written, its answer could not be
     *  read or never came, and nothing core could read since settled it: not known. */
    data object Unsure : FeatureResult
    /** C61 (K6): a written delete whose answer was lost, that core's reads found done: the
     *  account's history life is now [life]. */
    data class Done(val life: Long) : FeatureResult
    /** C61 (K6): a written delete whose answer was lost, and core's reads up to its limit still
     *  showed the history: said as what was seen. */
    data object NotYet : FeatureResult

    companion object {
        fun fromCore(result: String, staged: Checked?): FeatureResult = when (result) {
            "checked" -> staged ?: Invalid
            "unreachable" -> Unreachable
            "no_room" -> NoRoom
            "invalid" -> Invalid
            "hello_pending" -> HelloPending
            "not_available" -> NotAvailable
            "unsure" -> Unsure
            "not_yet" -> NotYet
            else -> Stopped
        }

        /** Core's `AppResult` as its JSON gives it: a name, or `{"done":{"life":N}}`. */
        fun fromCore(result: JsonElement, staged: Checked?): FeatureResult = when (result) {
            is JsonPrimitive -> result.contentOrNull?.let { fromCore(it, staged) } ?: Stopped
            is JsonObject -> ((result["done"] as? JsonObject)?.get("life") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                ?.let(::Done) ?: Stopped
            else -> Stopped
        }
    }
}

/**
 * LBQ stats read attempt carried through `Nexus.postFeature`, `FeatureFlight`, and `Line.kt`'s
 * header write boundary.
 */
internal class StatsAttempt(
    val owner: Long,
    val source: Long,
    val generation: Long,
    val call: Long,
    val attempt: Long,
    val onAdmit: (StatsAttempt) -> Boolean,
    val onWrite: (
        machine: Long,
        request: Long,
        ask: Long,
        atMs: Long,
        offline: Boolean,
        published: AppScope?,
        attempt: StatsAttempt,
    ) -> WriteDecision,
    val onTransportEnded: (ask: Long, attempt: StatsAttempt) -> Unit,
) {
    data class WriteDecision(val allowed: Boolean, val withdraw: Boolean)
}

/**
 * One app call, from its `app_post` until core's result for it is delivered (P80 N1, C61 L1/L2):
 * only core completes it (`app_result`), and the phone tells core when it took that result
 * (`app_taken`). Staging belongs to the driver thread. [givenUp]: the caller stopped waiting
 * (core was told `app_cancelled`); nothing more is written for it.
 */
internal class FeatureFlight(
    val scope: AppScope,
    val deletesHistory: Boolean,
    val sharing: Boolean,
    val done: CompletableDeferred<FeatureResult>,
    val allowed: () -> Boolean,
    val stats: StatsAttempt? = null,
) {
    var ask: JsonPrimitive? = null
    var answer: FeatureResult.Checked? = null
    @Volatile var givenUp: Boolean = false
    @Volatile var localWithdraw: Boolean = false
}

/** A Rust Requests operation keeps this endpoint for its entire lifetime. */
internal class FeatureEndpoint(val nexus: Nexus, val scope: AppScope, private val allowed: () -> Boolean = { true }) {
    val identity = numbers.incrementAndGet()

    fun active(): Boolean = nexus.featureOnline(scope) && allowed()

    private companion object {
        val numbers = java.util.concurrent.atomic.AtomicLong()
    }
}
