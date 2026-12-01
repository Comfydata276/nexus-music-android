package org.medianexus.music.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.medianexus.music.net.Song

/**
 * Every song kept on the phone keeps its cover with it, however it came to be kept: fetched
 * ahead, loaded by the player for the next song, or played (the app out of sight, the screen
 * off, the car). Offline it shows its cover in the player, on the lock screen and in the car.
 *
 * The cover is fetched at [CoverStore.SIZE] (what those three ask for) at the moment its song
 * is first kept whole, which is when the song itself has just come over the network on the
 * network it is on now. Never offline, when nothing comes, and never with Android's Data
 * Saver on: fetching ahead fetches nothing then, and a cover is only ever fetched ahead of
 * being shown (review of P36, 6). A song read again from what is kept fetches nothing. The cover stays while its song is kept ([CoverStore]'s
 * `keep`), and is an ordinary cover again, trimmed by the budget, once the song goes.
 */
class KeptCovers(private val index: KeptIndex, private val covers: CoverStore, private val scope: CoroutineScope) {
    /** A read of the kept song under `key` has closed; `whole`: it is kept whole now. Returns
     *  the cover's fetch, if one was started. */
    fun closed(key: String, song: Song, whole: Boolean, offline: Boolean, dataSaver: Boolean): Job? {
        if (!whole) {
            index.gone(key)
            return null
        }
        val newly = index.kept(key, song)
        if (!newly || offline || dataSaver) return null
        val cover = song.coverArt.ifEmpty { null } ?: return null
        if (covers.kept(cover) != null) return null
        return scope.launch { covers.keepAhead(cover) }
    }
}
