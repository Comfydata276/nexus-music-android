package org.medianexus.music.ui

import android.view.Choreographer
import androidx.compose.ui.platform.AndroidUiDispatcher
import java.io.File
import kotlin.coroutines.ContinuationInterceptor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * For every test class that draws with Compose (P99, P100). Compose passes a change on from the main thread,
 * and asks for that again only once it has been done. Robolectric throws the main thread's waiting work away
 * after each test: an earlier test of the same process (of any class) that ended just after a change left
 * Compose waiting for good, and no later change was ever drawn. Before each test, what was left is done.
 *
 * A test that only checks that something is NOT drawn would pass on such a silent screen: let it first wait
 * for something that is.
 */
class ComposeAwake : ExternalResource() {
    override fun before() {
        val main = AndroidUiDispatcher.Main[ContinuationInterceptor]!!
        val left = try {
            AndroidUiDispatcher::class.java.getDeclaredField("dispatchCallback").apply { isAccessible = true }.get(main)
        } catch (e: ReflectiveOperationException) {
            throw AssertionError("Compose's AndroidUiDispatcher has changed (no dispatchCallback): see ComposeAwake", e)
        }
        (left as Runnable).run()
        (left as Choreographer.FrameCallback).doFrame(System.nanoTime())
    }
}

class ComposeAwakeEverywhereTest {
    @Test
    fun everyClassThatDrawsWithComposeHasTheRule() {
        val drawing = (File("src/test/kotlin").walk() + File("src/testDebug/kotlin").walk()).filter { it.name.endsWith("Test.kt") && "setContent {" in it.readText() }
        assertEquals(emptyList<String>(), drawing.filter { "ComposeAwake()" !in it.readText() }.map { it.name }.toList())
    }
}
