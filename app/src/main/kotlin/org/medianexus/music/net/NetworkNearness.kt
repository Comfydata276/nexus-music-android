package org.medianexus.music.net

import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.medianexus.music.net.LocalNetwork.Nearness

internal object NetworkNearness {
    private const val LOOKUP_MILLIS = 3_000L

    /** How near `host` is, its name looked up by `lookup` if it is one (a few seconds
     *  at the most: a name that can't be looked up can't be reached either, and isn't
     *  blamed on the permission). */
    suspend fun nearnessOf(host: String, homeNetwork: Boolean = true, lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): Nearness? {
        val judged = LocalNetwork.judgeHost(host) ?: run {
            val found = CoroutineScope(Dispatchers.IO).async { runCatching { lookup(host) }.getOrNull() }
            val addresses = withTimeoutOrNull(LOOKUP_MILLIS) { found.await() }
            if (addresses.isNullOrEmpty()) return null
            val each = addresses.map { address -> address.hostAddress?.let { LocalNetwork.judgeHost(it.substringBefore('%')) } ?: Nearness.MAYBE }
            when {
                each.all { it == Nearness.LOCAL } -> Nearness.LOCAL
                each.any { it != Nearness.NOT } -> Nearness.MAYBE
                else -> Nearness.NOT
            }
        }
        // (Certain only on a network Android restricts: Wi-Fi or Ethernet, not a VPN.)
        return if (judged == Nearness.LOCAL && !homeNetwork) Nearness.MAYBE else judged
    }
}
