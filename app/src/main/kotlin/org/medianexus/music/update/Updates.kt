package org.medianexus.music.update

import android.content.Context
import java.io.File
import kotlinx.coroutines.launch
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

    internal fun make(context: Context, graph: Graph, carPresence: CarPresence): Updater? {
        // The JVM tests boot the real app hundreds of times: none of them makes an updater, which
        // would ask GitHub (on 2 Dec a test run spent the owner's GitHub allowance this way). The
        // updater's own tests make theirs with a stand-in for GitHub. (A debug build only: the
        // Gradle test task sets this; nothing on a phone does.)
        if (BuildConfig.DEBUG && System.getProperty("nexus.updater.off") == "1") return null
        val standIn = Endpoints.forBuild(BuildConfig.DEBUG, DebugUpdates.standIn(context))
        val rules = rules(standIn)
        val offers = CoreOffers()
        val gate = InstallGate.app
        gate.playLeak = { graph.scope.launch { graph.diagnostics.note("Update: an unfinished Play reservation reached its leak guard") } }
        val installer = Installer(context, gate)
        val car = CarAsk({ carNow(context) })
        val app = object : Updater.AppSide {
            override val installed: String = BuildConfig.VERSION_NAME
            override val builtAsBeta: Boolean = BuildConfig.NEXUS_PRERELEASE
            override val packageName: String = context.packageName
            private val own by lazy { Apk.own(context) }
            override fun installedCode(): Long = Apk.installedCode(context)
            override fun signers(): Set<String> = own
            override fun read(file: File): Apk.Read = Apk.read(context, file)
            override fun mayInstall(): Boolean = context.packageManager.canRequestPackageInstalls()
            override fun commit(file: File, sha256: String, opened: (Int) -> Unit, committed: (Int) -> Unit, lastLook: (Updater.Slow) -> String?): Updater.Committed =
                installer.commit(file, sha256, opened = { id ->
                    if (DebugUpdates.installerFault(context) == "pause-before-record") {
                        graph.diagnostics.note("Update: (debug) Android opened session $id before the record", now = true)
                        Thread.sleep(15_000)
                    }
                    opened(id)
                }, committed = committed, slow = ::slow, lastLook = lastLook)
            override fun slow(): Updater.Slow {
                val permission = mayInstall()
                return Updater.Slow(car = car.now(), mayInstall = permission)
            }
            override fun quick(): Updater.Quick = Updater.Quick(
                // Sounding, or asked to play and not yet sounding (playWhenReady before the player
                // has left idle counts: PlaybackService), or a Play on its way (InstallGate).
                sounding = music(graph) || gate.playPending(),
                downloading = downloading(),
                writing = writing(),
                onScreen = graph.front.value,
                car = carPresence.state.value.connected,
                peerPaused = graph.nexus?.peerPauseForUpdate() == true,
            )
            override fun windowDelayMs(): Long = DebugUpdates.windowDelayMs(context)
            override fun sessions(): List<Int> = installer.sessions()
            override fun abandon(session: Int): Boolean = installer.abandon(session)
            override fun downloading(): Boolean =
                graph.accounts.state.value?.downloads?.state?.value?.let { it.busy || it.removing } == true
            override fun writing(): Boolean = gate.writing || graph.queueSaver.writing || graph.accounts.state.value?.held?.sending == true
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
            gate = gate,
            note = { graph.diagnostics.note(it) },
            noteNow = { graph.diagnostics.note(it, now = true) },
        ).also { if (standIn != null) graph.diagnostics.note("Update: a debug build, checking the stand-in for GitHub") }
    }

    /**
     * Android Auto asked now (its provider, as `CarPresence` asks it), not as its last broadcast
     * said (review of P41, round 2, M2): projecting is [Car.CONNECTED]; no Android Auto here, or
     * its answer that it is not projecting, is [Car.NOT_CONNECTED]; an error, a null cursor or
     * no row is [Car.UNKNOWN], never "not connected". Blocking: [CarAsk] gives it its own
     * thread and a deadline. (A debug build can be made to fail or hang here, for the rig.)
     */
    private fun carNow(context: Context): Car {
        when (DebugUpdates.carRead(context)) {
            "fail" -> return Car.UNKNOWN
            // (Stuck for as long as the file says so, as a provider that hangs and then
            // comes back.)
            "hang" -> while (DebugUpdates.carRead(context) == "hang") Thread.sleep(1_000)
        }
        return when (val reading = CarPresence.ask(context)) {
            CarPresence.Reading.Absent -> Car.NOT_CONNECTED
            CarPresence.Reading.Unreadable -> Car.UNKNOWN
            is CarPresence.Reading.Answer -> if (reading.state == CarPresence.PROJECTION) Car.CONNECTED else Car.NOT_CONNECTED
        }
    }

    /**
     * Whether music plays, as the updater counts it: here, or in a Jam this person is in or is
     * joining. In a Jam nothing sounds here, but the app stopped to be replaced is out of it and
     * keeps nothing to come back with. So the Jam is waited for in every way music is, by hand
     * too, and the quiet minute begins when it is left.
     */
    internal fun music(graph: Graph): Boolean = graph.sounding.value || graph.jams.placeHeld

    internal fun musics(graph: Graph): kotlinx.coroutines.flow.Flow<Boolean> =
        combine(graph.sounding, graph.jams.placeHolds) { sounding, jam -> sounding || jam }.distinctUntilChanged()

    /** Tells the updater how things stand from now on (the music, the car, the screens, the
     *  network, offline mode), then starts it. */
    internal suspend fun follow(graph: Graph, updater: Updater, carPresence: CarPresence) {
        val car = carPresence.state
        val playback = combine(musics(graph), InstallGate.app.pendingPlay) { sounding, pending -> sounding to pending }
        val offline: kotlinx.coroutines.flow.Flow<Boolean> = graph.settings.state.map { it.offline }
        val facts = combine(playback, car, graph.front, graph.network.state, offline) { (sounding, pending), inCar, front, network, off ->
            Updater.Around(sounding = sounding, car = inCar.connected, onScreen = front, connected = network.connected, unmetered = network.unmetered, offline = off, startingPlayback = pending)
        }.distinctUntilChanged()
        var first = true
        facts.collect { now ->
            updater.around(now)
            if (first) {
                first = false
                updater.start()
                InstallReplies.attach { session, status, confirm -> updater.installAnswered(session, status, confirm) }
            }
        }
    }
}
