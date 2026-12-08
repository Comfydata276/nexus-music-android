package org.medianexus.music.nexus

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P80 N2 (C61 K6, K7, L2): how a history delete ends, as core ends it, said for the account it
 * was made for. Core's results stand in for the machine here (each as `postFeature` delivers
 * them); the words are the bridge's `shown` (core's own sentences), and whether that account's
 * history goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class DeleteEndTest {
    private val scope = AppScope(buildJsonObject {
        put("generation", 2); put("backend", BackendStandIn.BACKEND_ID); put("account", 7)
        put("session", 11); put("restore", 1); put("life", 1)
    })

    private fun atLife(life: Long) = AppScope(JsonObject(scope.wire + ("life" to JsonPrimitive(life))))

    private fun checked(kind: String, life: Long = 1): FeatureResult.Checked {
        val out = Core.nexusStandIn(buildJsonObject {
            put("kind", kind); put("backend", BackendStandIn.BACKEND_ID); put("life", life); put("count", 1)
        })
        return FeatureResult.Checked(out.status, out.bytes.decodeToString())
    }

    private class Run(val result: ListeningResult<AppScope>, val cleared: List<AppScope>, val said: List<String>, val deletes: Int)

    /** One delete: the stats and the grant answered; the delete's own call ends in `spend`
     *  (core's result); `grant` in place of the grant's when given. `signedIn`: core still has
     *  the session it was made under. `watched`: the sheet that started it is still there. */
    private fun delete(
        spend: FeatureResult, signedIn: Boolean = true, watched: Boolean = true, grant: FeatureResult? = null,
    ): Run {
        val cleared = CopyOnWriteArrayList<AppScope>()
        val said = CopyOnWriteArrayList<String>()
        var deletes = 0
        val listening = AccountListening(
            currentScope = { scope.takeIf { signedIn } },
            post = { _, request ->
                when (request.path) {
                    "/nexus/api/events/stats" -> checked("stats")
                    "/nexus/api/grant" -> grant ?: checked("granted")
                    "/nexus/api/delete-listening-data" -> { deletes++; spend }
                    else -> error("unexpected ${request.path}")
                }
            },
            clearHistory = { cleared += it },
            coreScope = { scope.takeIf { signedIn } },
            say = { said += it },
        )
        val receiver = AccountListening.Receiver().takeIf { watched }
        val result = runBlocking { listening.delete(scope, SignInTest.PASSWORD, receiver) }
        return Run(result, cleared, said, deletes)
    }

    private fun words(run: Run) = (run.result as ListeningResult.Error).words

    /** Done, by the server's own answer or by core's reconciliation of a lost one: deleted, its
     *  history cleared at the life the delete moved it to, the sheet closed. */
    @Test
    fun aDoneDeleteClearsThatAccountsHistoryAtItsNewLife() {
        for ((case, spend) in listOf("answered" to checked("signed_out", life = 2), "reconciled" to FeatureResult.Done(2))) {
            val run = delete(spend)
            assertEquals(case, ListeningResult.Done(atLife(2)), run.result)
            assertEquals(case, listOf(atLife(2)), run.cleared)
            assertEquals(case, 1, run.deletes)
            assertTrue(case, run.said.isEmpty())
        }
    }

    /** Not known is said as not known, never done or not done; what core saw ("nothing deleted
     *  yet") as what was seen; never written: nothing was deleted. None clears anything. */
    @Test
    fun aDeleteNotKnownOrNotDoneSaysSoAndClearsNothing() {
        val cases = listOf(
            FeatureResult.Unsure to "couldn't confirm whether your listening history was deleted",
            FeatureResult.NotYet to "shows nothing deleted yet",
            FeatureResult.Unreachable to "so nothing was deleted",
        )
        for ((spend, part) in cases) {
            val run = delete(spend)
            assertTrue("$spend: ${words(run)}", words(run).contains(part))
            assertTrue("$spend", run.cleared.isEmpty() && !(run.result as ListeningResult.Error).elsewhere)
        }
        // The grant not reached: nothing was written, so nothing was deleted.
        val run = delete(checked("signed_out", 2), grant = FeatureResult.Unreachable)
        assertTrue(words(run), words(run).contains("so nothing was deleted"))
        assertEquals(0, run.deletes)
        // A definite refusal is said as one (N4), not as "can't reach".
        val refused = delete(checked("signed_out", 2), grant = checked("wrong_login"))
        assertTrue(words(refused), !words(refused).contains("reach"))
        assertEquals(0, refused.deletes)
    }

    /** Signed out since (or another account in): said for that account, as a toast, never on
     *  the next one's sheet; its history goes only if it was done. */
    @Test
    fun aDeleteEndingAfterSignOutIsSaidForThatAccount() {
        val done = delete(FeatureResult.Done(2), signedIn = false)
        assertTrue((done.result as ListeningResult.Error).elsewhere)
        assertEquals(listOf("The listening history of the account you signed out of was deleted."), done.said)
        assertEquals(listOf(atLife(2)), done.cleared)
        for (unknown in listOf(FeatureResult.Unsure, FeatureResult.NotYet)) {
            val run = delete(unknown, signedIn = false)
            assertTrue("$unknown", run.said.single().startsWith("You signed out before your Nexus server confirmed"))
            assertTrue("$unknown", run.cleared.isEmpty())
        }
        val stopped = delete(FeatureResult.Stopped, signedIn = false)
        assertEquals(listOf("Nothing was deleted from the account you signed out of."), stopped.said)
        assertTrue(stopped.cleared.isEmpty())
    }

    /** With Settings' row not on screen (the screen left while it was out), the end is still
     *  said, as a toast, and a done delete still clears; on screen, it is said there only. */
    @Test
    fun aDeleteEndingWithItsScreenGoneIsStillSaid() {
        val done = delete(FeatureResult.Done(2), watched = false)
        assertEquals(listOf(atLife(2)), done.cleared)
        assertEquals(1, done.said.size)
        val unsure = delete(FeatureResult.Unsure, watched = false)
        assertTrue(unsure.said.single().contains("couldn't confirm"))
        assertTrue(delete(FeatureResult.Unsure, watched = true).said.isEmpty())
    }

    /**
     * P80 closing round (C2): the activity recreated while a delete is out (a font size changed
     * in Android's settings): the sheet that started it goes and a new Settings screen comes,
     * which did not start it. The end is offered exactly once, as a toast; the new screen does
     * not silence it. With nothing recreated, the sheet says it and no toast is offered.
     */
    @Test
    fun aDeleteWhoseScreenWasMadeAnewIsSaidOnceAsAToast() {
        for (recreated in listOf(true, false)) {
            val said = CopyOnWriteArrayList<String>()
            val answer = kotlinx.coroutines.CompletableDeferred<FeatureResult>()
            val asked = java.util.concurrent.CountDownLatch(1)
            val listening = AccountListening(
                currentScope = { scope },
                post = { _, request ->
                    when (request.path) {
                        "/nexus/api/events/stats" -> checked("stats")
                        "/nexus/api/grant" -> checked("granted")
                        "/nexus/api/delete-listening-data" -> { asked.countDown(); answer.await() }
                        else -> error("unexpected ${request.path}")
                    }
                },
                clearHistory = {},
                coreScope = { scope },
                say = { said += it },
            )
            val first = AccountListening.Receiver()
            @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
            val out = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.Default) {
                listening.delete(scope, SignInTest.PASSWORD, first)
            }
            assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val second = if (recreated) {
                first.gone()
                AccountListening.Receiver()
            } else null
            answer.complete(FeatureResult.Done(2))
            val result = runBlocking { out.await() }
            assertEquals(ListeningResult.Done(atLife(2)), result)
            if (recreated) {
                assertEquals("offered once, as a toast", listOf(StatsWords["deleted"]), said.toList())
                assertTrue(second!!.alive)
            } else {
                assertTrue("the sheet says it", said.isEmpty())
            }
        }
    }
}
