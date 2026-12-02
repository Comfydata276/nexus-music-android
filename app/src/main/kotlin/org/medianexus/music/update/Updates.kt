package org.medianexus.music.update

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.medianexus.music.BuildConfig
import org.medianexus.music.Graph
import org.medianexus.music.playback.CarPresence

/**
 * The origins the updater may use, when they are not GitHub's: **only ever in a debug build**,
 * the test rig's stand-in for GitHub on devbox (`DebugUpdates`). A release build has no way to
 * name any: its `DebugUpdates` gives none, and [Endpoints.forBuild] takes none outside a debug
 * build either.
 */
data class StandIn(val api: String, val site: String, val assets: List<String>)

object Endpoints {
    /** The stand-in to use, or null for GitHub itself (the core's project for the phone). */
    fun forBuild(debug: Boolean, standIn: StandIn?): StandIn? = if (debug) standIn else null
}

/** Makes the updater from the app's parts, and keeps it told how things stand. */
object Updates {
    /** **The core's rules for the phone's repository** (`update::ANDROID`, C35): which
     *  release is offered, which addresses may be fetched, a version's code. */
    private fun rules(standIn: StandIn?): UpdateRules = CoreRules(standIn)

    fun make(context: Context, graph: Graph): Updater? {
        // The JVM tests boot the real app hundreds of times: none of them makes an updater, which
        // would ask GitHub (on 2 Dec a test run spent the owner's GitHub allowance this way). The
        // updater's own tests make theirs with a stand-in for GitHub. (A debug build only: the
        // Gradle test task sets this; nothing on a phone does.)
        if (BuildConfig.DEBUG && System.getProperty("nexus.updater.off") == "1") return null
        val standIn = Endpoints.forBuild(BuildConfig.DEBUG, DebugUpdates.standIn(context))
        val rules = rules(standIn)
        val offers = CoreOffers()
        val installer = Installer(context)
        val app = object : Updater.AppSide {
            override val installed: String = BuildConfig.VERSION_NAME
            override val builtAsBeta: Boolean = BuildConfig.NEXUS_PRERELEASE
            override val packageName: String = context.packageName
            private val own by lazy { Apk.own(context) }
            override fun installedCode(): Long = Apk.installedCode(context)
            override fun signers(): Set<String> = own
            override fun read(file: File): Apk.Read = Apk.read(context, file)
            override fun mayInstall(): Boolean = context.packageManager.canRequestPackageInstalls()
            override fun commit(file: File, sha256: String, lastLook: () -> String?): Updater.Committed = installer.commit(file, sha256, lastLook)
            override fun live(): Updater.Live = Updater.Live(
                // Sounding, or asked to play and not yet sounding (playWhenReady before the player
                // has left idle counts: PlaybackService).
                sounding = graph.sounding.value,
                car = carNow(context, graph),
                downloading = downloading(),
                writing = writing(),
                onScreen = graph.front.value,
            )
            override fun windowDelayMs(): Long = DebugUpdates.windowDelayMs(context)
            override fun abandonLeftOver() = installer.abandonLeftOver()
            override fun downloading(): Boolean = graph.accounts.state.value?.downloads?.state?.value?.busy == true
            override fun writing(): Boolean = graph.queueSaver.writing || graph.accounts.state.value?.held?.sending == true
            override fun tellUpdated(version: String): Boolean = UpdatedNotice.post(context, version)
            override fun clearUpdated() = UpdatedNotice.clear(context)
            override fun spaceFor(folder: File): Long = try {
                val storage = context.getSystemService(android.os.storage.StorageManager::class.java)
                storage.getAllocatableBytes(storage.getUuidForPath(folder))
            } catch (_: java.io.IOException) {
                0L
            }
        }
        return Updater(
            rules = rules,
            offers = offers,
            source = GitHubSource(graph.http, rules),
            store = UpdateStore(File(context.filesDir, "update-state.json")),
            folder = File(context.noBackupFilesDir, "update"),
            app = app,
            scope = graph.scope,
            note = { graph.diagnostics.note(it) },
            noteNow = { graph.diagnostics.note(it, now = true) },
        ).also { if (standIn != null) graph.diagnostics.note("Update: a debug build, checking the stand-in for GitHub") }
    }

    /** Android Auto asked now (its provider, as `CarPresence` reads it), not as its last
     *  broadcast said; if it cannot be read, what the app last heard. */
    private fun carNow(context: Context, graph: Graph): Boolean = when (CarPresence.read(context)) {
        CarPresence.PROJECTION -> true
        null -> (graph.car?.state ?: updatesCar?.state)?.value?.connected == true
        else -> false
    }

    /** The car's presence the updater made for itself (with one-host off the app has none). */
    @Volatile private var updatesCar: CarPresence? = null

    /** Tells the updater how things stand from now on (the music, the car, the screens, the
     *  network, offline mode), then starts it. */
    suspend fun follow(context: Context, graph: Graph, updater: Updater) {
        val car: StateFlow<CarPresence.Seen> = graph.car?.state ?: CarPresence().also { it.listen(context); updatesCar = it }.state
        val offline: kotlinx.coroutines.flow.Flow<Boolean> = graph.settings.state.map { it.offline }
        val facts = combine(graph.sounding, car, graph.front, graph.network.state, offline) { sounding, inCar, front, network, off ->
            Updater.Around(sounding = sounding, car = inCar.connected, onScreen = front, connected = network.connected, unmetered = network.unmetered, offline = off)
        }.distinctUntilChanged()
        var first = true
        facts.collect { now ->
            updater.around(now)
            if (first) {
                first = false
                updater.start()
            }
        }
    }
}
