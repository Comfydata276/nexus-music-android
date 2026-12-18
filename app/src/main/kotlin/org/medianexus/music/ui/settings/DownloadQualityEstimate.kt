package org.medianexus.music.ui.settings

import kotlin.math.roundToInt

/** Average song length assumed for the download-size estimate, in seconds (3 min 30 s). */
private const val ESTIMATE_SONG_SECONDS = 210.0

/** One gigabyte in decimal bytes, for the download-size estimate. */
private const val ESTIMATE_GB_BYTES = 1_000_000_000.0

/** CD-quality (44.1 kHz, 16-bit, stereo) FLAC rate assumed for Lossless, in kbps. */
private const val LOSSLESS_ESTIMATE_KBPS = 900

/**
 * Roughly how many 3 min 30 s songs fit in 1 GB (1,000,000,000 bytes) at [bitrateKbps]
 * (0 = Lossless, taken as 900 kbps CD-quality FLAC). Rounded to the nearest 10 from 100 up,
 * and to the nearest 5 below 100.
 */
internal fun songsPerGb(bitrateKbps: Int): Int {
    val kbps = if (bitrateKbps == 0) LOSSLESS_ESTIMATE_KBPS else bitrateKbps
    require(kbps > 0) { "bitrate must be 0 (lossless) or positive, was $bitrateKbps" }
    val bytesPerSong = kbps * 1000.0 / 8.0 * ESTIMATE_SONG_SECONDS
    val raw = ESTIMATE_GB_BYTES / bytesPerSong
    return if (raw >= 100.0) (raw / 10.0).roundToInt() * 10 else (raw / 5.0).roundToInt() * 5
}

/** The estimate line shown on each download quality option (label only). */
internal fun downloadQualityEstimate(bitrateKbps: Int): String {
    val songs = songsPerGb(bitrateKbps)
    return if (bitrateKbps == 0) {
        "Original files · about $songs songs per GB"
    } else {
        "$bitrateKbps kbps · about $songs songs per GB"
    }
}
