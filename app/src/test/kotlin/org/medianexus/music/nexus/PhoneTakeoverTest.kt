package org.medianexus.music.nexus

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneTakeoverTest {
    @Test
    fun aMissedLocalPlayDetachesBeforeTheWorkerAndCountsOnce() = runTest {
        val eventLog = mutableListOf<JsonObject>()
        var diagnosticCount = 0
        var sends = 0
        lateinit var link: PhoneLink
        var steeringBeforeTakeover: Boolean? = null
        link = PhoneLink(
            backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { call, _ ->
                eventLog += call
                if ((call["event"] as? JsonObject)?.containsKey("takeover") == true) {
                    steeringBeforeTakeover = link.state.value?.route?.steering
                    read("""{"effects":[{"takeover_fallback":true}]}""")
                } else {
                    read("""{"snapshot":{
                        "steering":"Desk", "route_handle":3, "route_target":2,
                        "routing":{"steering":true, "displayed_playing":true},
                        "route_actions":[[],[],[],[],[],[],[],[],[],[5]],
                        "stale_route_actions":[[],[],[],[],[],[],[],[],[],[5]]
                    }}""")
                }
            },
            noteFallback = { diagnosticCount++ },
        )
        link.open(1, { sends++ }, {})
        link.ingress(read("""{
            "line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},
            "link_ready":true
        }"""))
        runCurrent()
        val missed = requireNotNull(link.state.value?.route).decide(LinkRouting.Origin.LOCAL_MAY_PLAY, LinkRouting.Input.PLAY)

        // This ingress will run ahead of the detach with the old native selection.
        link.wake()
        assertTrue(link.detachLocal(missed))
        assertNull(link.state.value)
        assertFalse(link.detachLocal(missed))
        assertEquals(1, eventLog.size)
        assertEquals(0, diagnosticCount)

        runCurrent()
        assertEquals(3, eventLog.size)
        assertNull("A queued turn published the retired route", steeringBeforeTakeover)
        assertEquals(read("""{"takeover":{"routing":3,"stale":false,"origin":9,"input":0}}"""), eventLog.last()["event"])
        assertEquals(1L, link.takeoverFallbacks.value)
        assertEquals(1, diagnosticCount)
        assertEquals(0, sends)
    }

    private fun read(text: String) = Json.parseToJsonElement(text).jsonObject
}
