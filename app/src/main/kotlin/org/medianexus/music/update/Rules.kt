package org.medianexus.music.update

import kotlinx.serialization.Serializable
import org.medianexus.music.core.Core

/** Major, minor and patch, compared as numbers (the core's `update::Version`). */
data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version): Int = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    override fun toString() = "$major.$minor.$patch"
    internal fun list() = listOf(major, minor, patch)

    companion object {
        /** "0.9.1" as the app's own versionName is written (three plain numbers), or null. */
        fun of(text: String): Version? {
            val parts = text.split('.')
            if (parts.size != 3) return null
            val numbers = parts.map { part -> part.takeIf { it.isNotEmpty() && it.all(Char::isDigit) && (it == "0" || !it.startsWith('0')) }?.toIntOrNull() ?: return null }
            return Version(numbers[0], numbers[1], numbers[2])
        }

        internal fun of(list: List<Int>): Version = Version(list[0], list[1], list[2])
    }
}

/** One asset of a release as GitHub lists it (the core's `update::Asset`). */
@Serializable
data class Asset(val name: String, val url: String, val size: Long, val digest: String? = null)

/** One release as GitHub lists it (the core's `update::Listed`). */
@Serializable
data class Listed(val tag: String, val prerelease: Boolean, val draft: Boolean, val assets: List<Asset>, val page: String)

/** The release to offer: its place in the list, its version, whether it is a beta, and the
 *  APK's place among its assets (the core's `update::Chosen`). */
data class Chosen(val index: Int, val version: Version, val beta: Boolean, val asset: Int?)

/** Which of the core's two sources an address is fetched as: the releases' details on the
 *  API, or the APK, which starts at this repository's download link and may be redirected
 *  to the asset store. */
enum class Leg { DETAILS, DOWNLOAD }

/**
 * **The one seam between the updater and the rules it follows**, which are the shared core's
 * (`core/src/update.rs`, the same the Windows app follows): where a check starts, which
 * addresses may be fetched and which redirects followed, which release is offered, and a
 * version's code. Nothing in Kotlin decides any of these.
 *
 * The core the phone pins today names the Windows repository and its `Setup.exe` in these
 * rules; the core that takes a project (the brief's C35: the repository, the APK's name, the
 * origins) is what implements this, through `native/src/update.rs`. Until the phone pins it
 * there is no implementation in the app, and so no updater ([Updates.make] makes none).
 */
interface UpdateRules {
    /** Where a check starts: the latest release on Stable, the first page of all on Beta. */
    fun checkAddress(beta: Boolean): String

    /** `address` as the first address of a fetch of this kind, or null if it may not be. */
    fun start(leg: Leg, address: String): String?

    /** The address a redirect from `current` to `location` leads to, after `followed`
     *  redirects already, or null if it may not be followed. */
    fun redirect(leg: Leg, current: String, location: String, followed: Int): String?

    /** The release to offer above `installed` on the chosen channel, if any. */
    fun choose(listed: List<Listed>, installed: String, beta: Boolean): Chosen?

    /** A version's code (major x 1,000,000 + minor x 1,000 + patch), or null if it has none. */
    fun versionCode(version: Version): Long?
}

/** An offer as the core made it. Only the core makes one; `id` is its place among this
 *  updater's offers, which is what is handed back to ask about it. */
data class Offer(val id: Int, val version: Version, val beta: Boolean)

/** What a check's answer did (the core's `update::Answered`). */
sealed interface Answered {
    data object Stale : Answered
    data class Offered(val offer: Offer, val new: Boolean) : Answered
    data object Latest : Answered
}

/** What became of a finished download (the core's `update::Downloaded`). */
sealed interface Downloaded {
    data object Install : Downloaded
    data class Superseded(val heldBusy: Boolean) : Downloaded
}

/**
 * The offer, the checks and the download as one: **the core's `update::Offers`** (what may
 * be installed is decided there). One per updater, asked on the updater's own thread.
 */
interface Offers {
    fun offer(): Offer?
    fun busy(): Boolean
    fun ticket(): Long
    fun answered(ticket: Long, found: Pair<Version, Boolean>?): Answered
    fun channelChanged(beta: Boolean): Boolean
    fun allowed(offer: Offer, betaChannel: Boolean): Boolean
    fun startDownload(betaChannel: Boolean): Offer?
    fun downloadDone(fetched: Offer, betaChannel: Boolean): Downloaded
}

/** [UpdateRules] as the core has them for the phone (`update::ANDROID`), through the library
 *  (`native/src/update.rs`); with `standIn` (a debug build only: `Endpoints.forBuild`), the
 *  same rules at the stand-in's origins. */
class CoreRules(standIn: StandIn?) : UpdateRules {
    private val origins = standIn?.let { Core.UpdateStandIn(it.api, it.site, it.assets) }

    private fun ask(call: String, beta: Boolean = false, leg: Leg? = null, address: String = "", current: String = "", location: String = "", followed: Int = 0, listed: List<Listed> = emptyList(), installed: String = "", version: Version? = null) =
        Core.updateRules(Core.UpdateRulesIn(
            origins, call, beta, leg?.name?.lowercase().orEmpty(), address, current, location, followed,
            listed.map { l -> Core.UpdateListed(l.tag, l.prerelease, l.draft, l.assets.map { Core.UpdateAsset(it.name, it.url, it.size, it.digest) }, l.page) },
            installed, version?.list(),
        ))

    override fun checkAddress(beta: Boolean): String = ask("check_url", beta = beta).address ?: error("the core gave no address")
    override fun start(leg: Leg, address: String): String? = ask("start", leg = leg, address = address).address
    override fun redirect(leg: Leg, current: String, location: String, followed: Int): String? = ask("redirect", leg = leg, current = current, location = location, followed = followed).address
    override fun choose(listed: List<Listed>, installed: String, beta: Boolean): Chosen? =
        ask("choose", beta = beta, listed = listed, installed = installed).chosen?.let { Chosen(it.index, Version.of(it.version), it.beta, it.asset) }
    override fun versionCode(version: Version): Long? = ask("version_code", version = version).code
}

/** [Offers] as the core runs them, through the library (`native/src/update.rs`). */
class CoreOffers : Offers, AutoCloseable {
    private val updater = Core.updateOpen()

    private fun ask(call: String, ticket: Long = 0, found: Core.UpdateFound? = null, beta: Boolean = false, offer: Int = 0) =
        Core.updateOffers(Core.UpdateOffersIn(updater, call, ticket, found, beta, offer))

    private fun Core.UpdateOffer.made() = Offer(id, Version.of(version), beta)

    override fun offer(): Offer? = ask("state").offer?.made()
    override fun busy(): Boolean = ask("state").busy
    override fun ticket(): Long = ask("ticket").ticket ?: error("the core gave no ticket")

    override fun answered(ticket: Long, found: Pair<Version, Boolean>?): Answered {
        val out = ask("answered", ticket = ticket, found = found?.let { Core.UpdateFound(it.first.list(), it.second) })
        return when (out.answered) {
            "stale" -> Answered.Stale
            "latest" -> Answered.Latest
            "offered" -> Answered.Offered(out.offer?.made() ?: error("an offer with nothing on offer"), out.new == true)
            else -> error("the core answered ${out.answered}")
        }
    }

    override fun channelChanged(beta: Boolean): Boolean = ask("channel_changed", beta = beta).withdrew == true
    override fun allowed(offer: Offer, betaChannel: Boolean): Boolean = ask("allowed", beta = betaChannel, offer = offer.id).allowed == true
    override fun startDownload(betaChannel: Boolean): Offer? = ask("start_download", beta = betaChannel).started?.made()

    override fun downloadDone(fetched: Offer, betaChannel: Boolean): Downloaded {
        val out = ask("download_done", beta = betaChannel, offer = fetched.id)
        return if (out.downloaded == "install") Downloaded.Install else Downloaded.Superseded(out.heldBusy == true)
    }

    override fun close() = Core.updateClose(updater)
}
