package org.medianexus.music

/** Run the same tests with the pre-I2 clocks via -PnexusTestClocks=original. */
internal val fastTestClocks = when (val mode = System.getProperty("nexus.test.clocks") ?: "fast") {
    "fast" -> true
    "original" -> false
    else -> error("Unknown test clocks: $mode")
}
