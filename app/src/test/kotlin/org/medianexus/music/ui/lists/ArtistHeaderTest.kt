package org.medianexus.music.ui.lists

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.R
import org.medianexus.music.library.Library
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.PageCache

/** An artist page's header, Popular/Songs heading (R4) and no "Fans also like" request (R1). */
class ArtistHeaderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun theHeaderPlaysTheAlbumsAsThePageDrawsThemAlbumsThenSingles() {
        val artist = Artist(
            id = "ar1", name = "Juniper Vale",
            albums = listOf(
                Album(id = "single", name = "New Single", year = 2024, releaseTypes = listOf("Single")),
                Album(id = "old", name = "Slow Rivers", year = 2018),
                Album(id = "new", name = "Harbour", year = 2022),
                Album(id = "ep", name = "An EP", year = 2020, releaseTypes = listOf("EP")),
            ),
        )
        // Drawn: Albums (newest first), then Singles and EPs (newest first). It used to play
        // them all by year, the single first.
        assertEquals(listOf("new", "old", "single", "ep"), playedByHeader(artist).map { it.id })
    }

    @Test
    fun headingIsPopularWhenPresentAndSongsWhenAbsent() {
        assertEquals(R.string.popular, artistSongsHeading(hasPopular = true))
        assertEquals(R.string.songs, artistSongsHeading(hasPopular = false))
    }

    @Test
    fun artistPageNeverRequestsFansAlsoLikeWhileRequestsSimilarOutsideStillWorks() = runBlocking {
        val paths = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                paths += path
                val body = when {
                    path.endsWith("/getTopSongs") -> """{"subsonic-response":{"status":"ok","version":"1.16.1","topSongs":{"song":[{"id":"s1","title":"Harbour Lights","artist":"Juniper Vale","artistId":"ar1"}]}}}"""
                    path.endsWith("/getArtistInfo2") -> """{"subsonic-response":{"status":"ok","version":"1.16.1","artistInfo2":{"similarArtist":[{"id":"-1","name":"Moss Valley"},{"id":"ar2","name":"Rowan Reed"}]}}}"""
                    else -> """{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""
                }
                return MockResponse.Builder().setHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        try {
            val api = Subsonic(server.url("/").toString(), "maple-tester", "sesame", OkHttpClient(), OfflineSwitch())
            val library = Library(api, PageCache(folder.newFolder(), this, Dispatchers.IO))
            val popular = loadArtistPopular(library, "Juniper Vale")
            assertEquals(listOf("s1"), popular.map { it.id })
            assertTrue("expected getTopSongs", paths.any { it.endsWith("/getTopSongs") })
            assertFalse("artist page must never call getArtistInfo2 (Fans also like)", paths.any { it.endsWith("/getArtistInfo2") })

            // Requests' outside-library suggestions still use similarOutside (includeNotPresent).
            assertEquals(listOf("Moss Valley"), api.similarOutside("ar1"))
            assertTrue(paths.any { it.endsWith("/getArtistInfo2") })
        } finally {
            server.close()
        }
    }
}
