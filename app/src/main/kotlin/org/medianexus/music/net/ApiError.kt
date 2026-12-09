package org.medianexus.music.net

/**
 * Why a call to the server failed. The message is what a person is shown, worded as the
 * Windows app words it.
 *
 * Messages can reach the screen, logs and crash reports, so they never carry the server's
 * address, certificate details, a signed address or token, or what the server sent; and an
 * error never carries the exception it came from, whose message might. (Windows includes
 * the underlying error's text; the phone deliberately doesn't.)
 */
sealed class ApiError(message: String) : Exception(message) {
    /** The server could not be reached at all; or, `answered`, it answered but the secure
     *  connection with it failed (its certificate, its TLS): then it is there, and nothing
     *  about the way to it (the local-network permission above all) is to blame. `unsent`:
     *  the request certainly never left the phone (no connection could be made to send it
     *  on, or offline mode): what it asked for certainly wasn't done. */
    class Network(val detail: String, val answered: Boolean = false, val unsent: Boolean = false) : ApiError("Can't reach the server. $detail")

    /** The server answered, but not with a Subsonic response (wrong URL, proxy page, …). */
    class NotSubsonic(val detail: String) :
        ApiError("That address didn't answer like a Navidrome server. $detail")

    /** The server understood the request and refused it. `serverMessage` is its own words,
     *  or empty when they were withheld because they could give something away (see
     *  `Subsonic.safeServerMessage`). */
    class Server(val code: Long, val serverMessage: String, val httpStatus: Int = 200) : ApiError(
        when (code) {
            40L -> "Wrong username or password."
            50L -> "This account isn't allowed to do that."
            70L -> "The server couldn't find that item."
            else -> if (serverMessage.isEmpty()) "The server reported an error (code $code)." else "The server reported: $serverMessage"
        },
    )

    /** Whether the server turned the sign-in itself away (a wrong or unusable password or
     *  key), as against refusing one request or failing in some other way. */
    val signInRefused: Boolean get() = this is Server && code in 40L..44L

    override fun toString(): String = "${javaClass.simpleName}: $message"
}
