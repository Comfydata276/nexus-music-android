package org.medianexus.music.nexus

import org.junit.Assert.assertSame
import org.junit.Test

class FeatureResultTest {
    @Test
    fun verificationPendingAndCapabilityAbsentStayDistinct() {
        val staged = FeatureResult.Checked(200, "{}")
        assertSame(FeatureResult.HelloPending, FeatureResult.fromCore("hello_pending", staged))
        assertSame(FeatureResult.NotAvailable, FeatureResult.fromCore("not_available", staged))
        assertSame(FeatureResult.Stopped, FeatureResult.fromCore("stopped", staged))
        assertSame(FeatureResult.Unreachable, FeatureResult.fromCore("unreachable", staged))
        val refused = FeatureResult.fromCore("no_room", staged)
        org.junit.Assert.assertNotSame(FeatureResult.Stopped, refused)
        org.junit.Assert.assertNotSame(FeatureResult.Unreachable, refused)
        assertSame(staged, FeatureResult.fromCore("checked", staged))
    }

    /** P80: core's C61 results, each as core names it; `done` carries the life it found. */
    @Test
    fun coresDeleteResultsAreReadAsCoreGivesThem() {
        val staged = FeatureResult.Checked(200, "{}")
        assertSame(FeatureResult.Unsure, FeatureResult.fromCore(kotlinx.serialization.json.JsonPrimitive("unsure"), staged))
        assertSame(FeatureResult.NotYet, FeatureResult.fromCore(kotlinx.serialization.json.JsonPrimitive("not_yet"), staged))
        org.junit.Assert.assertEquals(FeatureResult.Done(7), FeatureResult.fromCore(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"done":{"life":7}}"""), staged))
        assertSame(staged, FeatureResult.fromCore(kotlinx.serialization.json.JsonPrimitive("checked"), staged))
    }
}
