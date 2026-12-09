package org.medianexus.music.net

import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * P76 F4: a reading made again and again (an own list looked at every 30 s) whose answer is
 * usually byte for byte the one kept. Set around the reading: the answer's body is hashed
 * (SHA-256) as it arrives, and when it is the same as `kept`, it is not decoded at all and
 * [Same] is thrown in place of a value. `seen` is the hash of what did arrive.
 */
class SameBody(val kept: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SameBody> {
        fun hash(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Volatile var seen: String? = null

    /** The answer was the one kept: nothing was decoded. */
    class Same : Exception()
}
