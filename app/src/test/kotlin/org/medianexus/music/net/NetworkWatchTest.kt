package org.medianexus.music.net

import android.net.ConnectivityManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NetworkWatchTest {
    @Test
    fun routeReplacementReachesTheAccountEvenIfNetworkDownWasNotCollected() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val manager = shadowOf(checkNotNull(app.getSystemService(ConnectivityManager::class.java)))
        val registered = manager.networkCallbacks.toSet()
        val watch = NetworkWatch(app, followDefaultRoute = true)
        val android = (manager.networkCallbacks - registered).single()
        val oldRoute = ShadowNetwork.newInstance(43)
        val newRoute = ShadowNetwork.newInstance(44)
        val account = mutableListOf<String>()
        watch.watchDefaultRoute(backgroundScope) { account += "route changed" }
        watch.onBack = { account += "network up" }
        android.onAvailable(oldRoute)
        runCurrent()
        account.clear()
        val allowConnectivity = CompletableDeferred<Unit>()
        backgroundScope.launch {
            watch.state.collect {
                if (!it.connected) account += "network down"
                allowConnectivity.await()
            }
        }
        runCurrent()

        // The old route collector can see null while the connectivity
        // consumer still sees its earlier connected value.
        android.onLost(oldRoute)
        assertNull(watch.defaultRoute.value)
        assertFalse(watch.state.value.connected)
        runCurrent()
        android.onAvailable(newRoute)
        allowConnectivity.complete(Unit)
        runCurrent()
        assertEquals(listOf("route changed", "network up"), account)

        // Even a round trip that leaves the current route unchanged has two
        // transport boundaries. A stale loss and a duplicate arrival add none.
        android.onAvailable(oldRoute)
        android.onAvailable(newRoute)
        android.onLost(oldRoute)
        android.onAvailable(newRoute)
        runCurrent()
        assertEquals(listOf("route changed", "network up", "route changed", "route changed"), account)
    }
}
