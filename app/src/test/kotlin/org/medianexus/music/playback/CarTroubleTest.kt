package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.net.ApiError

class CarTroubleTest {
    @Test
    fun theKindOfFailureComesFromTheErrorNeverFromItsWords() {
        assertEquals(CarTrouble.UNREACHABLE, CarTrouble.of(ApiError.Network("The connection timed out."), blocked = false))
        assertEquals(CarTrouble.LOCAL_NETWORK, CarTrouble.of(ApiError.Network("The connection timed out."), blocked = true))
        assertEquals(CarTrouble.NOT_UNDERSTOOD, CarTrouble.of(ApiError.NotSubsonic("Unexpected response from getAlbum (at $.song)."), blocked = false))
        assertEquals(CarTrouble.SIGN_IN, CarTrouble.of(ApiError.Server(40, "Wrong username or password"), blocked = false))
        assertEquals(CarTrouble.SIGN_IN, CarTrouble.of(ApiError.Server(41, "Token authentication not supported"), blocked = false))
        assertEquals(CarTrouble.NOT_ALLOWED, CarTrouble.of(ApiError.Server(50, "User is not authorized"), blocked = false))
        assertEquals(CarTrouble.NOT_FOUND, CarTrouble.of(ApiError.Server(70, "data not found"), blocked = false))
        // Whatever it said, in whatever words.
        for (words in listOf("", "open /srv/music/x.flac: permission denied", "Something like: Can't reach the server"))
            assertEquals(CarTrouble.REFUSED, CarTrouble.of(ApiError.Server(0, words), blocked = false))
        // A server that answered is not "out of reach", allowed to reach the home network or not.
        assertEquals(CarTrouble.REFUSED, CarTrouble.of(ApiError.Server(10, "Required parameter is missing"), blocked = true))
    }

    /** P75r R4: failed car browse shows "Tap to try again" for 5xx (including structured Subsonic
     *  5xx envelopes), NotSubsonic, and unblocked network errors. Only Android 17's local-network
     *  permission remedy sends a session error on a browse. */
    @Test
    fun retryableAndSessionErrorRulesForCarBrowse() {
        org.junit.Assert.assertTrue(CarTree.retryable(ApiError.Network("timed out"), blocked = false))
        org.junit.Assert.assertFalse(CarTree.retryable(ApiError.Network("timed out"), blocked = true))
        org.junit.Assert.assertTrue(CarTree.retryable(ApiError.NotSubsonic("Check the address (HTTP status 502)."), blocked = false))
        org.junit.Assert.assertTrue(CarTree.retryable(ApiError.NotSubsonic("Check the address (HTTP status 502)."), blocked = true))
        org.junit.Assert.assertTrue(CarTree.retryable(ApiError.Server(0, "down", httpStatus = 503), blocked = false))
        org.junit.Assert.assertFalse(CarTree.retryable(ApiError.Server(40, "Wrong username or password", httpStatus = 503), blocked = false))
        org.junit.Assert.assertFalse(CarTree.retryable(ApiError.Server(40, "Wrong username or password"), blocked = false))
        org.junit.Assert.assertFalse(CarTree.retryable(ApiError.Server(70, "not found"), blocked = false))

        org.junit.Assert.assertTrue(CarTrouble.sendsSessionErrorOnBrowse(CarTrouble.LOCAL_NETWORK))
        org.junit.Assert.assertTrue(CarTrouble.sendsSessionErrorOnBrowse(CarTrouble.SIGN_IN))
        for (kind in CarTrouble.entries.filter { it != CarTrouble.LOCAL_NETWORK && it != CarTrouble.SIGN_IN }) {
            org.junit.Assert.assertFalse("$kind must not send session error on browse", CarTrouble.sendsSessionErrorOnBrowse(kind))
        }
    }
}
