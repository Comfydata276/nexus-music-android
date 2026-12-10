package org.medianexus.music.nexus

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.Graph
import org.medianexus.music.graph
import org.medianexus.music.net.Handed
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** P89 F4 oracle: Graph's Nexus.Side.checkMusic always reports "no_answer" to core when the
 *  account graph is absent or when checkLogin returns null. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class GraphCheckMusicTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val graphs = mutableListOf<Graph>()

    private object PlainBox : SecretBox {
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }

    @After
    fun stop() {
        for (graph in graphs + listOf(app.graph)) {
            graph.nexus?.stop()
            graph.http.dispatcher.cancelAll()
            val closing = graph.accounts.state.value?.close()
            runBlocking {
                withTimeout(15_000) {
                    graph.scope.coroutineContext[Job]?.cancelAndJoin()
                    closing?.join()
                }
            }
            graph.http.connectionPool.evictAll()
        }
    }

    private fun sideOf(nexus: Nexus): Nexus.Side {
        val field = Nexus::class.java.getDeclaredField("side")
        field.isAccessible = true
        return field.get(nexus) as Nexus.Side
    }

    @Test
    fun absentAccountGraphReportsNoAnswerToCore() = runBlocking {
        val graph = Graph(app, PlainBox).also { graphs += it }
        graph.started()
        withTimeout(15_000) { while (graph.nexus?.started != true) delay(10) }
        val nexus = graph.nexus!!
        val side = sideOf(nexus)

        assertNull(graph.accounts.state.value)
        val absentDone = CompletableDeferred<String>()
        side.checkMusic("4", "7") { outcome ->
            nexus.musicChecked("4", "7", outcome)
            absentDone.complete(outcome)
        }
        assertEquals("no_answer", withTimeout(2_000) { absentDone.await() })
    }

    @Test
    fun nullCheckLoginReportsNoAnswerToCore() = runBlocking {
        val graph = Graph(app, PlainBox).also { graphs += it }
        graph.started()
        withTimeout(15_000) { while (graph.nexus?.started != true) delay(10) }
        val nexus = graph.nexus!!
        val side = sideOf(nexus)

        graph.session.handed(
            KeptMusic(address = "http://127.0.0.1:1", name = "wren", handed = Handed(salt = "s1", token = "tok_f4_null", count = "1")),
            KeptAccount(backend = "http://127.0.0.1:2", backendId = "b1", account = "1"),
            generation = "1",
        )
        withTimeout(5_000) { while (graph.accounts.state.value == null) delay(10) }
        assertNotNull(graph.accounts.state.value)
        val nullDone = CompletableDeferred<String>()
        side.checkMusic("999", "999") { outcome ->
            nexus.musicChecked("999", "999", outcome)
            nullDone.complete(outcome)
        }
        assertEquals("no_answer", withTimeout(2_000) { nullDone.await() })
    }
}
