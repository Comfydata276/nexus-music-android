package org.medianexus.carprobe

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Connects to another app's media service the way Android Auto does, uses it the way a
 * car would, and says what worked.
 *
 * Android Auto is, to a media app, a `MediaBrowserCompat` and a `MediaControllerCompat`
 * living in another app: it finds the service, asks for the root with a set of hints,
 * lists children, loads artwork through content addresses, searches, and sends transport
 * commands, among them "play from search", which is how a spoken request arrives. This
 * does each of those from its own process and checks the answers against what the car
 * needs and what docs/DESIGN.md promises.
 *
 * It runs as an instrumentation so that one `am instrument` command starts it, prints its
 * findings and ends; scripts/carcheck wraps that. What it cannot tell you (how Google
 * draws the result, what the Assistant hears) is set out in docs/TESTING.md.
 */
class Probe : Instrumentation() {
    private lateinit var args: Bundle
    private lateinit var target: String
    private val results = mutableListOf<JSONObject>()
    private var limitMs = 10_000L

    private var browser: MediaBrowserCompat? = null
    private var controller: MediaControllerCompat? = null
    @Volatile private var state: PlaybackStateCompat? = null
    @Volatile private var metadata: MediaMetadataCompat? = null
    @Volatile private var queue: List<MediaSessionCompat.QueueItem>? = null

    /** How many times the session has sent its queue. */
    @Volatile private var queuesSent = 0
    @Volatile private var stateChanges = 0
    // Some errors are shown for a moment and withdrawn at once (Media3 does this for errors
    // that do not stop playback), so the last one seen is kept, with when it was seen.
    @Volatile private var lastError: String? = null
    @Volatile private var lastErrorAt = 0L

    override fun onCreate(arguments: Bundle?) {
        args = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        val out = Bundle()
        try {
            target = args.getString("target") ?: throw IllegalArgumentException("no target package given")
            limitMs = args.getString("limit_ms")?.toLong() ?: limitMs
            run()
        } catch (e: Throwable) {
            record("probe", "FAIL", "The probe itself", "stopped early: $e\n" + e.stackTrace.take(6).joinToString("\n") { "    at $it" })
        }
        runCatching { onMain { browser?.disconnect() } }
        val failed = results.count { it.getString("status") == "FAIL" }
        val warned = results.count { it.getString("status") == "WARN" }
        val passed = results.count { it.getString("status") == "PASS" }
        val report = JSONObject().put("target", args.getString("target")).put("passed", passed)
            .put("failed", failed).put("warnings", warned).put("results", JSONArray(results))
        out.putString(REPORT_KEY_STREAMRESULT, "\nRESULT: $passed passed, $failed failed, $warned warnings\nPROBE_JSON:$report\n")
        finish(Activity.RESULT_OK, out)
    }

    // --- the run ---------------------------------------------------------------------------

    private fun run() {
        val mode = args.getString("mode") ?: "full"
        say("Car probe against $target (mode: $mode)")
        val trusted = android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?.contains(context.packageName) == true
        val knownHost = args.getString("known_host") == "true"
        record("probe.trusted", "INFO", "Connecting as",
            when {
                trusted -> "a trusted caller, as Android Auto is (this probe has notification access)"
                knownHost -> "a caller Android does not trust, which the app has been told to know by its signing certificate: as Android Auto is known, on a phone where it holds no notification access"
                else -> "an untrusted caller: an ordinary app with no special access. Android Auto is not one of these."
            })
        if (mode == "whoami") {
            // For scripts/carcheck --known-host: the certificate this probe is signed with, as
            // the system has it, for a debug build of the app to be told.
            say("PROBE_CERT:${certificate()}")
            return
        }
        val service = discover() ?: return
        if (knownHost) {
            if (trusted) {
                record("known_host.untrusted", "FAIL", "Connects without Android's trust", "the probe still has notification access, so being let in proves nothing about the list")
                return
            }
            // Cold, as a car asks first: the app must know its list before anything is running.
            shell("am force-stop $target")
            SystemClock.sleep(500)
            val connected = connect(service, "known_host.admitted", "A caller Android doesn't trust is let in as a known host, by package name and signing certificate")
            if (!connected) return
            onMain { browser?.disconnect() }
            browser = null
            controller = null
        }
        if (mode == "play" || mode == "pause") {
            // For scripts/measure: start (or stop) whatever the app would resume, nothing else.
            if (!connect(service, "connect", "Connects")) return
            if (mode == "pause") { quiet(); return }
            // "-e media_id <id>": choose that item, as a car does from a list; otherwise
            // just press play.
            val chosen = args.getString("media_id")
            onMain { if (chosen != null) controls.playFromMediaId(chosen, null) else controls.play() }
            val ms = waitFor { playing() }
            check("play", if (chosen != null) "Choosing an item starts playback" else "Play with nothing chosen starts playback", ms >= 0, whyNotPlaying(),
                "now ${nowPlaying()}; the car is shown a queue of ${queue?.size}", ms)
            if (ms >= 0 && chosen != null) nowPlayingArt()
            return
        }
        if (mode == "steps") {
            steps(service)
            return
        }
        if (mode == "order_reconnect") {
            orderReconnect(service)
            return
        }
        if (args.getString("cold") != "false") {
            shell("am force-stop $target")
            SystemClock.sleep(500)
        }
        if (mode == "outsider") {
            outsider(service, trusted)
            return
        }
        if (mode == "stranger") {
            stranger(service, trusted)
            return
        }
        if (!connect(service, "connect.cold", "Starts cold and connects, as when a car asks first")) return
        val root = browser!!.root
        val rootExtras = browser!!.extras
        say("  root: \"$root\"  extras: ${describe(rootExtras)}")

        if (mode == "signed_out") {
            signedOut(root)
            return
        }
        if (mode == "queue_slide") {
            queueSlide(root)
            return
        }
        if (mode == "long_pause") {
            longPause()
            return
        }
        if (mode == "offline") {
            offline(root)
            return
        }

        check("root.search", "Says it can search (the car shows a search button)",
            rootExtras?.getBoolean(SEARCH_SUPPORTED) == true,
            "root extras lack $SEARCH_SUPPORTED=true")

        val tree = browse(root)
        artwork(tree)
        search(tree)
        if (mode == "browse") return
        playback(tree)
        voice(tree)
        interruptions()
        resume(service)
    }

    /** What Android Auto looks for before it will list an app at all. */
    private fun discover(): ComponentName? {
        val pm = context.packageManager
        val found = pm.queryIntentServices(Intent(BROWSER_SERVICE).setPackage(target), PackageManager.GET_META_DATA)
        if (found.isEmpty()) {
            // An app with no such service is invisible to this probe, as it is to Android
            // Auto, so "not installed" and "nothing for a car" look the same from here;
            // scripts/carcheck has already made sure the app is installed.
            record("discover.service", "FAIL", "Has a media browser service the car can find",
                "no service in $target answers $BROWSER_SERVICE, so Android Auto cannot see the app at all")
            return null
        }
        val info = found[0].serviceInfo
        check("discover.service", "Has a media browser service the car can find", info.exported,
            "${info.name} is not exported, so no other app can connect", "${info.name}")

        val app = pm.getApplicationInfo(target, PackageManager.GET_META_DATA)
        val descId = app.metaData?.getInt(CAR_APPLICATION, 0) ?: 0
        var usesMedia = false
        if (descId != 0) {
            val parser = pm.getResourcesForApplication(app).getXml(descId)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "uses" &&
                    parser.getAttributeValue(null, "name") == "media") usesMedia = true
            }
        }
        check("discover.declared", "Declares itself to Android Auto as a media app", usesMedia,
            if (descId == 0) "the manifest's <application> has no $CAR_APPLICATION meta-data; Android Auto will not list the app"
            else "the automotive description lacks <uses name=\"media\"/>")
        val icon = app.metaData?.getInt(CAR_NOTIFICATION_ICON, 0) ?: 0
        record("discover.icon", if (icon != 0) "PASS" else "INFO", "Names a small icon for the car",
            if (icon != 0) "" else "no $CAR_NOTIFICATION_ICON meta-data; the car falls back to the app icon")
        return ComponentName(info.packageName, info.name)
    }

    private fun connect(service: ComponentName, id: String, title: String, recent: Boolean = false, expectRefusal: Boolean = false): Boolean {
        // The hints Android Auto sends when it asks for the root.
        val hints = Bundle().apply {
            putInt(ROOT_CHILDREN_LIMIT, 4)
            putInt(ROOT_CHILDREN_SUPPORTED_FLAGS, MediaItem.FLAG_BROWSABLE)
            putInt(MEDIA_ART_SIZE_HINT, 512)
            putInt(CUSTOM_BROWSER_ACTION_LIMIT, if (args.getString("mode") == "order_reconnect") 0 else 2)
            if (recent) putBoolean(EXTRA_RECENT, true)
        }
        val connected = CompletableFuture<String>()
        val t0 = SystemClock.elapsedRealtime()
        onMain {
            browser = MediaBrowserCompat(context, service, object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() { connected.complete("") }
                override fun onConnectionFailed() { connected.complete("the service refused the connection (onGetRoot returned nothing?)") }
                override fun onConnectionSuspended() { connected.complete("the connection was suspended") }
            }, hints).also { it.connect() }
        }
        val error = runCatching { connected.get(limitMs, TimeUnit.MILLISECONDS) }.getOrElse { "no answer within ${limitMs / 1000}s" }
        val ms = SystemClock.elapsedRealtime() - t0
        if (error.isNotEmpty()) {
            record(id, if (expectRefusal) "INFO" else "FAIL", title, error, ms)
            return false
        }
        record(id, "PASS", title, "", ms)
        onMain {
            controller = MediaControllerCompat(context, browser!!.sessionToken).also { c ->
                state = c.playbackState
                metadata = c.metadata
                queue = c.queue
                c.registerCallback(object : MediaControllerCompat.Callback() {
                    override fun onPlaybackStateChanged(s: PlaybackStateCompat?) {
                        state = s
                        stateChanges++
                        s?.errorMessage?.toString()?.takeIf { it.isNotBlank() }?.let { lastError = it; lastErrorAt = SystemClock.elapsedRealtime() }
                    }
                    override fun onMetadataChanged(m: MediaMetadataCompat?) { metadata = m }
                    override fun onQueueChanged(q: MutableList<MediaSessionCompat.QueueItem>?) { queue = q; queuesSent++ }
                })
            }
        }
        return true
    }

    // --- browsing --------------------------------------------------------------------------

    private class Node(val item: MediaItem?, val id: String, val depth: Int, val path: String) {
        var children: List<MediaItem>? = null
        var error: String? = null
        var ms = 0L
    }

    private fun children(parent: String): Triple<List<MediaItem>?, String?, Long> {
        val done = CompletableFuture<Pair<List<MediaItem>?, String?>>()
        val t0 = SystemClock.elapsedRealtime()
        val callback = object : MediaBrowserCompat.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) { done.complete(children.toList() to null) }
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>, options: Bundle) { done.complete(children.toList() to null) }
            override fun onError(parentId: String) { done.complete(null to "the service reported an error") }
            override fun onError(parentId: String, options: Bundle) { done.complete(null to "the service reported an error") }
        }
        onMain { browser!!.subscribe(parent, callback) }
        val answer = runCatching { done.get(limitMs, TimeUnit.MILLISECONDS) }.getOrElse { null to "no answer within ${limitMs / 1000}s" }
        onMain { browser!!.unsubscribe(parent, callback) }
        return Triple(answer.first, answer.second, SystemClock.elapsedRealtime() - t0)
    }

    /** How many children a folder has when asked for a page at a time. */
    private fun pagedCount(parent: String, pageSize: Int = 100): Int {
        var total = 0
        var page = 0
        while (page < 400) {
            val done = CompletableFuture<Int>()
            val options = Bundle().apply {
                putInt(MediaBrowserCompat.EXTRA_PAGE, page)
                putInt(MediaBrowserCompat.EXTRA_PAGE_SIZE, pageSize)
            }
            val callback = object : MediaBrowserCompat.SubscriptionCallback() {
                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>, options: Bundle) { done.complete(children.size) }
                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) { done.complete(children.size) }
                override fun onError(parentId: String, options: Bundle) { done.complete(0) }
                override fun onError(parentId: String) { done.complete(0) }
            }
            onMain { browser!!.subscribe(parent, options, callback) }
            val got = runCatching { done.get(limitMs, TimeUnit.MILLISECONDS) }.getOrDefault(0)
            onMain { browser!!.unsubscribe(parent, callback) }
            total += got
            if (got < pageSize) break
            page++
        }
        return total
    }

    private fun browse(root: String): List<Node> {
        val maxDepth = args.getString("depth")?.toInt() ?: 4
        val maxNodes = args.getString("nodes")?.toInt() ?: 80
        val nodes = mutableListOf<Node>()
        val pending = ArrayDeque(listOf(Node(null, root, 0, "")))
        var skipped = 0
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (nodes.size >= maxNodes) { skipped++; continue }
            val (kids, error, ms) = children(node.id)
            node.children = kids
            node.error = error
            node.ms = ms
            nodes += node
            if (node.depth < maxDepth) {
                kids?.filter { it.isBrowsable && it.mediaId?.startsWith("order-choice/") == false }?.forEach {
                    pending += Node(it, it.mediaId!!, node.depth + 1, node.path + "/" + (it.description.title ?: "?"))
                }
            }
        }

        // The tabs.
        val tabs = nodes[0].children.orEmpty()
        say("  tabs: " + tabs.joinToString { "\"${it.description.title}\"" })
        check("browse.tabs", "Offers one to four tabs, each a folder", tabs.isNotEmpty() && tabs.size <= 4 && tabs.all { it.isBrowsable },
            when {
                nodes[0].error != null -> "the root did not load: ${nodes[0].error}"
                tabs.isEmpty() -> "the root has no children, so the car shows an empty screen"
                tabs.size > 4 -> "${tabs.size} root items; the car shows four at most and drops the rest"
                else -> "not folders: " + tabs.filter { !it.isBrowsable }.joinToString { "\"${it.description.title}\"" } + "; the car only makes tabs of browsable items"
            }, "${tabs.size} tabs", nodes[0].ms)
        val bare = tabs.filter { it.description.iconUri == null && it.description.iconBitmap == null }
        check("browse.tab_icons", "Every tab has an icon", bare.isEmpty() && tabs.isNotEmpty(),
            "no icon: " + bare.joinToString { "\"${it.description.title}\"" }, warnOnly = true)
        args.getString("expect_tabs")?.let { want ->
            val have = tabs.map { it.description.title.toString() }
            check("browse.tab_names", "The tabs are the ones the design names", have == want.split(","), "expected $want, found ${have.joinToString(",")}")
        }

        // Everything below them.
        val failed = nodes.filter { it.error != null }
        val slowest = nodes.maxByOrNull { it.ms }
        check("browse.loads", "Every folder opens within ${limitMs / 1000}s", failed.isEmpty(),
            failed.joinToString("; ") { "\"${it.path.ifEmpty { "(root)" }}\": ${it.error}" },
            "${nodes.size} folders opened" + (if (skipped > 0) ", $skipped more not visited" else "") +
                "; slowest ${slowest?.ms} ms (\"${slowest?.path?.ifEmpty { "(root)" }}\")")
        val items = nodes.flatMap { n -> n.children.orEmpty().map { n to it } }
        val untitled = items.filter { it.second.description.title.isNullOrBlank() }
        check("browse.titles", "Every item has a title", untitled.isEmpty(),
            "${untitled.size} without a title, e.g. id \"${untitled.firstOrNull()?.second?.mediaId}\" in \"${untitled.firstOrNull()?.first?.path}\"")
        val clashes = nodes.mapNotNull { n ->
            val ids = n.children.orEmpty().map { it.mediaId }
            if (ids.any { it.isNullOrEmpty() } || ids.toSet().size != ids.size) n.path.ifEmpty { "(root)" } else null
        }
        check("browse.ids", "Every item has its own id", clashes.isEmpty(), "missing or repeated ids in: " + clashes.joinToString())
        val playable = items.count { it.second.isPlayable }
        check("browse.playable", "There is something to play", playable > 0, "no playable item in the ${nodes.size} folders visited", "$playable playable items seen")
        val empty = nodes.filter { it.error == null && it.children.isNullOrEmpty() }
        record("browse.empty", if (empty.isEmpty()) "PASS" else "WARN", "No folder is empty",
            if (empty.isEmpty()) "" else "empty (the car says \"No items\"): " + empty.joinToString { "\"${it.path}\"" })

        // What arrives whole. A car asks for a folder in one go, and what is sent back has
        // a size limit (Media3 cuts the list to fit, silently): a folder that is longer when
        // asked for a page at a time than when asked for whole has lost its tail.
        val long = nodes.filter { (it.children?.size ?: 0) >= 40 }
        val cut = long.mapNotNull { n ->
            val whole = n.children!!.size
            val paged = pagedCount(n.id)
            if (paged > whole) "\"${n.path}\" shows $whole of $paged" else null
        }
        check("browse.complete", "Every folder arrives whole when asked for in one go", cut.isEmpty(),
            "cut short, with no way to the rest: " + cut.joinToString("; "),
            "${long.size} folders of 40 or more items checked; the longest has ${nodes.maxOfOrNull { it.children?.size ?: 0 }}")

        // How the car is asked to lay things out.
        val styled = nodes.filter { n ->
            val e = n.item?.description?.extras
            e != null && (e.containsKey(STYLE_BROWSABLE) || e.containsKey(STYLE_PLAYABLE) || e.containsKey(STYLE_SINGLE))
        }
        val rootStyled = browser!!.extras?.let { it.containsKey(STYLE_BROWSABLE) || it.containsKey(STYLE_PLAYABLE) } == true
        val singles = items.count { it.second.description.extras?.containsKey(STYLE_SINGLE) == true }
        record("browse.styles", if (rootStyled || styled.isNotEmpty() || singles > 0) "PASS" else "WARN", "Says how lists and grids should look",
            if (rootStyled || styled.isNotEmpty() || singles > 0)
                "root: ${styleOf(browser!!.extras)}; folders with their own style: ${styled.size}; items with their own style: $singles"
            else "no content style hints anywhere; the car will draw everything as plain lists")

        // The tree, for whoever reads the report.
        say("  tree (first levels):")
        for (n in nodes.take(30)) {
            val kids = n.children.orEmpty()
            val style = n.item?.description?.extras?.let { styleOf(it) }?.takeIf { it != "-" }?.let { "  [$it]" } ?: ""
            say("    ${"  ".repeat(n.depth)}${n.path.substringAfterLast('/').ifEmpty { "(root)" }}  ${kids.count { it.isBrowsable }} folders, ${kids.count { it.isPlayable }} playable, ${n.ms} ms$style")
        }
        return nodes
    }

    private fun styleOf(extras: Bundle?): String {
        if (extras == null) return "-"
        fun name(v: Int) = when (v) { 1 -> "list"; 2 -> "grid"; 3 -> "category list"; 4 -> "category grid"; else -> "?$v" }
        val parts = mutableListOf<String>()
        if (extras.containsKey(STYLE_BROWSABLE)) parts += "folders as " + name(extras.getInt(STYLE_BROWSABLE))
        if (extras.containsKey(STYLE_PLAYABLE)) parts += "playables as " + name(extras.getInt(STYLE_PLAYABLE))
        if (extras.containsKey(STYLE_SINGLE)) parts += "this item as " + name(extras.getInt(STYLE_SINGLE))
        extras.getString(GROUP_TITLE)?.let { parts += "group \"$it\"" }
        return parts.joinToString(", ").ifEmpty { "-" }
    }

    // --- artwork ---------------------------------------------------------------------------

    /** Null if another app (this one) can read the picture at [uri]; otherwise why not. */
    private fun unreadable(uri: Uri): String? {
        try {
            if (uri.scheme == "android.resource") {
                // An icon inside the app: usually a vector, which is loaded as a drawable, not decoded.
                val resources = context.packageManager.getResourcesForApplication(uri.authority ?: "")
                val path = uri.pathSegments
                val id = if (path.size == 1) path[0].toIntOrNull() ?: 0 else resources.getIdentifier(path.last(), path.first(), uri.authority)
                return if (id != 0 && resources.getDrawable(id, null) != null) null else "no such drawable in ${uri.authority}"
            }
            val stream = context.contentResolver.openInputStream(uri) ?: return "the provider returned nothing"
            return stream.use {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(it, null, bounds)
                if (bounds.outWidth > 0) null else "not a picture"
            }
        } catch (e: Throwable) {
            return "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun artwork(tree: List<Node>) {
        val items = tree.flatMap { it.children.orEmpty() }
        val uris = items.mapNotNull { it.description.iconUri }.distinct()
        val withArt = items.count { it.description.iconUri != null || it.description.iconBitmap != null }
        record("art.present", if (withArt > 0) "PASS" else "WARN", "Items carry artwork",
            "$withArt of ${items.size} items have a picture (${uris.size} different addresses)")
        // The car cannot fetch from the web or read the app's files: only content and
        // resource addresses work.
        val wrong = uris.filter { it.scheme != "content" && it.scheme != "android.resource" }
        check("art.addresses", "Artwork addresses are ones the car can open", wrong.isEmpty(),
            "${wrong.size} of ${uris.size} are neither content:// nor android.resource://, e.g. ${wrong.firstOrNull()}")
        val sample = uris.filter { it !in wrong }.take(args.getString("art")?.toInt() ?: 40)
        val t0 = SystemClock.elapsedRealtime()
        val bad = sample.mapNotNull { uri -> unreadable(uri)?.let { uri to it } }
        val ms = SystemClock.elapsedRealtime() - t0
        if (sample.isNotEmpty()) {
            check("art.readable", "Another app can read the artwork", bad.isEmpty(),
                "${bad.size} of ${sample.size} could not be read, e.g. ${bad.firstOrNull()?.first}: ${bad.firstOrNull()?.second}",
                "${sample.size} pictures read, ${ms / sample.size} ms each on average", ms)
        }
    }

    // --- search ----------------------------------------------------------------------------

    private fun searchFor(query: String): Pair<List<MediaItem>?, String?> {
        val done = CompletableFuture<Pair<List<MediaItem>?, String?>>()
        onMain {
            browser!!.search(query, null, object : MediaBrowserCompat.SearchCallback() {
                override fun onSearchResult(q: String, extras: Bundle?, items: MutableList<MediaItem>) { done.complete(items.toList() to null) }
                override fun onError(q: String, extras: Bundle?) { done.complete(null to "the service reported an error") }
            })
        }
        return runCatching { done.get(limitMs, TimeUnit.MILLISECONDS) }.getOrElse { null to "no answer within ${limitMs / 1000}s" }
    }

    /** A word to search for when the caller gave none: one from a song the tree showed. */
    private fun aWord(tree: List<Node>): String? =
        tree.flatMap { songs(tree, it) }
            .flatMap { it.description.title.toString().split(" ") }.firstOrNull { it.length >= 4 && it.all(Char::isLetter) }

    /**
     * The songs in a folder: its playable items, less any that are an action rather than a
     * song. An app may head every list with a "Shuffle" or "Play all" item; one is told from
     * a song by its title heading three or more folders.
     */
    private fun songs(tree: List<Node>, node: Node): List<MediaItem> {
        // (The first two: "Play all" and "Shuffle" both head a list since P29.)
        val heads = tree.flatMap { n -> n.children.orEmpty().take(2).filter { it.isPlayable }.mapNotNull { it.description.title?.toString() } }
            .groupingBy { it }.eachCount().filterValues { it >= 3 }.keys
        return node.children.orEmpty().filter { it.isPlayable && it.description.title?.toString() !in heads }
    }

    private fun search(tree: List<Node>) {
        val query = args.getString("query") ?: aWord(tree)
        if (query == null) {
            record("search.finds", "SKIP", "Search finds things", "no query given and no word to borrow from the tree")
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val (found, error) = searchFor(query)
        check("search.finds", "Search finds things", !found.isNullOrEmpty(),
            error ?: "nothing found for \"$query\"",
            "\"$query\": ${found?.size} results, first \"${found?.firstOrNull()?.description?.title}\"", SystemClock.elapsedRealtime() - t0)
        if (!found.isNullOrEmpty()) {
            val odd = found.filter { it.description.title.isNullOrBlank() || (!it.isPlayable && !it.isBrowsable) }
            check("search.results", "Search results can be shown and chosen", odd.isEmpty(), "${odd.size} results lack a title or are neither playable nor a folder")
        }
        val (none, noneError) = searchFor("zzqx no such thing qxzz")
        check("search.nothing", "A search with no match answers with an empty list", none != null && none.isEmpty(),
            noneError ?: "${none?.size} results for nonsense", warnOnly = true)
    }

    // --- playing ---------------------------------------------------------------------------

    private val controls get() = controller!!.transportControls
    private fun playing() = state?.state == PlaybackStateCompat.STATE_PLAYING
    private fun title() = metadata?.getString(MediaMetadataCompat.METADATA_KEY_TITLE) ?: metadata?.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE)
    private fun mediaId() = metadata?.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID)
    private fun nowPlaying() = "\"${title()}\" by \"${metadata?.getString(MediaMetadataCompat.METADATA_KEY_ARTIST)}\""

    private fun position(): Long {
        val s = state ?: return -1
        if (s.state != PlaybackStateCompat.STATE_PLAYING) return s.position
        return s.position + ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
    }

    private fun waitFor(ms: Long = limitMs, what: () -> Boolean): Long {
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < ms) {
            if (what()) return SystemClock.elapsedRealtime() - t0
            SystemClock.sleep(40)
        }
        return -1
    }

    private fun whyNotPlaying(): String {
        val s = state
        return "state is ${stateName(s?.state)}" + (s?.errorMessage?.let { ", error \"$it\" (code ${s.errorCode})" } ?: "")
    }

    private fun quiet() {
        if (state?.state == PlaybackStateCompat.STATE_PLAYING || state?.state == PlaybackStateCompat.STATE_BUFFERING) {
            onMain { controls.pause() }
            waitFor(4000) { !playing() }
        }
    }

    private fun playback(tree: List<Node>) {
        // A song that sits among others, so there is a queue to look at afterwards.
        val folder = tree.filter { n -> songs(tree, n).size >= 3 }.maxByOrNull { it.depth }
            ?: tree.firstOrNull { n -> songs(tree, n).isNotEmpty() }
        val pick = folder?.let { songs(tree, it).firstOrNull() }
        if (pick == null) {
            record("play.item", "SKIP", "Choosing a song plays it", "nothing playable was found while browsing")
            return
        }
        onMain { controls.playFromMediaId(pick.mediaId, null) }
        var ms = waitFor { playing() }
        check("play.item", "Choosing a song plays it", ms >= 0, whyNotPlaying(),
            "\"${pick.description.title}\" from \"${folder.path}\" -> now playing ${nowPlaying()}", ms)
        if (ms < 0) return
        SystemClock.sleep(1200)

        val audio = context.getSystemService(AudioManager::class.java)
        check("play.sound", "Sound is really coming out", audio.isMusicActive, "the session says playing but the system reports no music playing")
        val service = shell("dumpsys activity services $target")
        check("play.foreground", "Plays as a foreground service with a notification", service.contains("isForeground=true"),
            "no service of $target is in the foreground; the system may stop playback when the screen is off", warnOnly = true)

        val m = metadata
        val missing = listOf("title" to title(), "artist" to m?.getString(MediaMetadataCompat.METADATA_KEY_ARTIST),
            "album" to m?.getString(MediaMetadataCompat.METADATA_KEY_ALBUM)).filter { it.second.isNullOrBlank() }.map { it.first }
        val duration = m?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0
        waitFor(3000) { (metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0) > 0 }
        check("now.details", "Now playing has title, artist, album and length",
            missing.isEmpty() && (metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0) > 0,
            (if (missing.isNotEmpty()) "missing: ${missing.joinToString()}; " else "") + "length ${metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION)} ms",
            "${nowPlaying()}, album \"${m?.getString(MediaMetadataCompat.METADATA_KEY_ALBUM)}\", ${duration / 1000}s")
        nowPlayingArt()

        // What the car's buttons can do.
        val actions = state?.actions ?: 0
        val needed = listOf("pause" to (PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_PLAY_PAUSE),
            "next" to PlaybackStateCompat.ACTION_SKIP_TO_NEXT, "previous" to PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
            "seek" to PlaybackStateCompat.ACTION_SEEK_TO, "play a chosen item" to PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID,
            "play from search (voice)" to PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH)
        val absent = needed.filter { actions and it.second == 0L }.map { it.first }
        check("now.actions", "Offers pause, next, previous, seek, play-an-item and play-from-search", absent.isEmpty(), "not offered: ${absent.joinToString()}")

        val custom = state?.customActions.orEmpty()
        record("now.buttons", "INFO", "Extra buttons on the car's player",
            if (custom.isEmpty()) "none" else custom.joinToString { "\"${it.name}\" (${it.action}${if (it.icon == 0) ", NO ICON" else ""})" })
        args.getString("expect_buttons")?.let { want ->
            val names = custom.map { it.name.toString().lowercase() }
            val lacking = want.split(",").filter { w -> names.none { it.contains(w.lowercase()) } }
            check("now.buttons_expected", "The extra buttons the design names are there", lacking.isEmpty() && custom.all { it.icon != 0 },
                if (lacking.isNotEmpty()) "missing: ${lacking.joinToString()} (found: ${names.joinToString()})" else "a button has no icon")
        }
        if (args.getString("press_buttons") == "true") {
            for (action in custom) {
                val before = stateChanges
                onMain { controls.sendCustomAction(action, null) }
                val answered = waitFor(3000) { stateChanges != before }
                check("now.button." + action.action.substringAfterLast('.'), "Pressing \"${action.name}\" does something", answered >= 0,
                    "no change in the session within 3s",
                    "buttons now: " + state?.customActions.orEmpty().joinToString { "\"${it.name}\"" }, answered)
            }
        }

        // Pause and play.
        onMain { controls.pause() }
        ms = waitFor { state?.state == PlaybackStateCompat.STATE_PAUSED }
        check("transport.pause", "Pause pauses", ms >= 0, whyNotPlaying(), ms = ms)
        SystemClock.sleep(600)
        record("transport.pause_silent", if (!audio.isMusicActive) "PASS" else "WARN", "Paused means silent",
            if (!audio.isMusicActive) "" else "the system still reports music playing 0.6s after pausing")
        onMain { controls.play() }
        ms = waitFor { playing() }
        check("transport.play", "Play carries on", ms >= 0, whyNotPlaying(), ms = ms)

        // Seek.
        val length = metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0
        if (length > 6000) {
            val to = minOf(length / 2, 10_000L)
            onMain { controls.seekTo(to) }
            ms = waitFor(5000) { position() in (to - 300)..(to + 2500) && playing() }
            check("transport.seek", "Seeking moves the position", ms >= 0, "asked for ${to} ms, position is ${position()} ms (${stateName(state?.state)})", "to ${to / 1000}s", ms)
        } else record("transport.seek", "SKIP", "Seeking moves the position", "the song is too short to tell (${length} ms)")

        // The queue.
        waitFor(2000) { !queue.isNullOrEmpty() }
        val q = queue.orEmpty()
        check("queue.shown", "The queue is offered to the car", q.size >= 2, if (q.isEmpty()) "no queue" else "the queue has only ${q.size} item",
            "${q.size} items, title \"${controller!!.queueTitle ?: ""}\"")
        if (q.isNotEmpty()) {
            val active = state?.activeQueueItemId
            check("queue.current", "The queue marks the song that is playing", q.any { it.queueId == active },
                "active queue item id $active is not in the queue")
        }

        // Next and previous.
        var before = title() to mediaId()
        onMain { controls.skipToNext() }
        ms = waitFor { (title() to mediaId()) != before && playing() }
        check("transport.next", "Next goes to the next song", ms >= 0, "still on ${nowPlaying()} (${stateName(state?.state)})", "now ${nowPlaying()}", ms)
        SystemClock.sleep(3500)
        before = title() to mediaId()
        onMain { controls.skipToPrevious() }
        // Either is right: back to the previous song, or back to the start of this one.
        ms = waitFor(5000) { ((title() to mediaId()) != before || position() < 2500) && playing() }
        check("transport.previous", "Previous goes back", ms >= 0, "still at ${position()} ms of ${nowPlaying()}",
            if ((title() to mediaId()) != before) "to the previous song" else "to the start of the song", ms)

        if (q.size >= 3 && (state?.actions ?: 0) and PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM != 0L) {
            val wanted = q[2]
            onMain { controls.skipToQueueItem(wanted.queueId) }
            ms = waitFor { state?.activeQueueItemId == wanted.queueId && playing() }
            check("queue.choose", "Choosing a song in the queue plays it", ms >= 0,
                "asked for \"${wanted.description.title}\", playing ${nowPlaying()}", "\"${wanted.description.title}\"", ms)
        } else if (q.size >= 3) {
            record("queue.choose", "FAIL", "Choosing a song in the queue plays it", "the session does not offer skip-to-queue-item")
        }

        // Shuffle and repeat, where the session offers them as standard actions.
        val a = state?.actions ?: 0
        if (a and PlaybackStateCompat.ACTION_SET_SHUFFLE_MODE != 0L) {
            onMain { controls.setShuffleMode(PlaybackStateCompat.SHUFFLE_MODE_ALL) }
            ms = waitFor(3000) { controller!!.shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_ALL }
            check("transport.shuffle", "Shuffle can be switched on", ms >= 0, "shuffle mode stayed ${controller!!.shuffleMode}", ms = ms)
            onMain { controls.setShuffleMode(PlaybackStateCompat.SHUFFLE_MODE_NONE) }
            waitFor(3000) { controller!!.shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_NONE }
        } else record("transport.shuffle", "INFO", "Shuffle can be switched on", "not offered as a standard action")
        if (a and PlaybackStateCompat.ACTION_SET_REPEAT_MODE != 0L) {
            onMain { controls.setRepeatMode(PlaybackStateCompat.REPEAT_MODE_ALL) }
            ms = waitFor(3000) { controller!!.repeatMode == PlaybackStateCompat.REPEAT_MODE_ALL }
            check("transport.repeat", "Repeat can be switched on", ms >= 0, "repeat mode stayed ${controller!!.repeatMode}", ms = ms)
            onMain { controls.setRepeatMode(PlaybackStateCompat.REPEAT_MODE_NONE) }
            waitFor(3000) { controller!!.repeatMode == PlaybackStateCompat.REPEAT_MODE_NONE }
        } else record("transport.repeat", "INFO", "Repeat can be switched on", "not offered as a standard action")

        // The end of a song: does the next one start by itself?
        val len = metadata?.getLong(MediaMetadataCompat.METADATA_KEY_DURATION) ?: 0
        if (len > 8000 && queue.orEmpty().size >= 2 && queue.orEmpty().lastOrNull()?.queueId != state?.activeQueueItemId) {
            before = title() to mediaId()
            onMain { controls.seekTo(len - 2500) }
            ms = waitFor(9000) { (title() to mediaId()) != before && playing() }
            check("queue.runs_on", "When a song ends the next one starts", ms >= 0, "2.5s from the end of ${nowPlaying()}, nothing followed within 9s (${stateName(state?.state)})", "now ${nowPlaying()}", ms)
        } else record("queue.runs_on", "SKIP", "When a song ends the next one starts", "needs a song longer than 8s that is not the last in the queue")

        // "Shuffle" at the head of a list of songs, where the design promises one.
        args.getString("expect_shuffle")?.let { name ->
            val lists = tree.filter { n -> songs(tree, n).size >= 2 }
            // Among the first two ("Play all" may come before it).
            fun headed(n: Node) = n.children.orEmpty().take(2).any { it.isPlayable && it.description.title?.toString() == name }
            // A list too long for one folder is shown in parts: the head is on the list, not
            // on each part of it.
            fun partOfHeaded(n: Node) = tree.any { p -> p.depth == n.depth - 1 && n.path.startsWith(p.path + "/") && headed(p) }
            val without = lists.filter { !headed(it) && !partOfHeaded(it) }
            check("browse.shuffle", "Every list of songs is headed by \"$name\"", lists.isNotEmpty() && without.isEmpty(),
                if (lists.isEmpty()) "no list of songs was found" else "not headed by it: " + without.take(5).joinToString { "\"${it.path}\"" },
                "${lists.size} lists of songs")
            // The deepest such list of a few songs: an album or a playlist, which nothing
            // done earlier in this run (pressing "like") has changed.
            val list = lists.filter { headed(it) && songs(tree, it).size in 4..150 }.maxByOrNull { it.depth } ?: lists.firstOrNull { headed(it) }
            if (list != null) {
                // As the list is now: something done earlier in this run (pressing "like")
                // may have changed it since it was first read.
                val now = children(list.id).first.orEmpty()
                // The songs are what follows it ("Play all" may come before it).
                val head = now.take(2).first { it.isPlayable && it.description.title?.toString() == name }
                val titles = now.drop(now.indexOf(head) + 1).filter { it.isPlayable }.map { it.description.title.toString() }
                onMain { controls.playFromMediaId(head.mediaId, null) }
                val started = waitFor { playing() && controller!!.shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_ALL }
                waitFor(3000) { (queue?.size ?: 0) == titles.size }
                check("play.shuffle", "Choosing \"$name\" plays the whole list, shuffled", started >= 0 && queue.orEmpty().size == titles.size &&
                    queue.orEmpty().map { it.description.title.toString() }.sorted() == titles.sorted(),
                    "${whyNotPlaying()}, shuffle mode ${controller!!.shuffleMode}, queue of ${queue?.size} for a list of ${titles.size}",
                    "\"${list.path}\": ${titles.size} songs, shuffled; now ${nowPlaying()}", started)
                // Leave the list as it was found: not shuffled.
                onMain { controls.setShuffleMode(PlaybackStateCompat.SHUFFLE_MODE_NONE) }
                waitFor(3000) { controller!!.shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_NONE }
                // "Play all", where the list has it beside Shuffle: all of it, in its order.
                now.take(2).firstOrNull { it.isPlayable && it.description.title?.toString() == PLAY_ALL }?.let { all ->
                    onMain { controls.playFromMediaId(all.mediaId, null) }
                    val began = waitFor { playing() && queue?.firstOrNull()?.description?.title?.toString() == titles.firstOrNull() }
                    waitFor(3000) { (queue?.size ?: 0) == titles.size }
                    val order = queue.orEmpty().map { it.description.title.toString() }
                    check("play.all", "Choosing \"$PLAY_ALL\" plays the whole list, in its order", began >= 0 && order == titles &&
                        controller!!.shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_NONE,
                        "${whyNotPlaying()}, shuffle mode ${controller!!.shuffleMode}, queue of ${queue?.size} for a list of ${titles.size}",
                        "\"${list.path}\": ${titles.size} songs in order; now ${nowPlaying()}", began)
                }
            }
        }
    }

    private fun nowPlayingArt() {
        val m = metadata ?: return
        val bitmap = listOf(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, MediaMetadataCompat.METADATA_KEY_ART, MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON)
            .firstNotNullOfOrNull { m.getBitmap(it) }
        val uri = listOf(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, MediaMetadataCompat.METADATA_KEY_ART_URI, MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI)
            .firstNotNullOfOrNull { m.getString(it) }?.let(Uri::parse)
        when {
            bitmap != null -> record("now.art", "PASS", "Now playing has artwork the car can show", "a ${bitmap.width}x${bitmap.height} picture sent with the details")
            uri == null -> record("now.art", "WARN", "Now playing has artwork the car can show", "no picture and no address")
            uri.scheme != "content" && uri.scheme != "android.resource" ->
                record("now.art", "FAIL", "Now playing has artwork the car can show", "the address is $uri; the car can only open content:// or android.resource://")
            else -> check("now.art", "Now playing has artwork the car can show", unreadable(uri) == null, "$uri: ${unreadable(uri)}", "$uri")
        }
    }

    // --- voice -----------------------------------------------------------------------------

    /** The extras Google Assistant attaches to "play ..." for each kind of thing asked for. */
    private fun voiceExtras(kind: String, query: String, fields: Map<String, String>) = Bundle().apply {
        putString("query", query)
        when (kind) {
            "artist" -> { putString(FOCUS, "vnd.android.cursor.item/artist"); putString(ARTIST, fields["artist"] ?: query) }
            "album" -> { putString(FOCUS, "vnd.android.cursor.item/album"); putString(ALBUM, fields["album"] ?: query); fields["artist"]?.let { putString(ARTIST, it) } }
            "song" -> { putString(FOCUS, "vnd.android.cursor.item/audio"); putString(TITLE, fields["title"] ?: query); fields["artist"]?.let { putString(ARTIST, it) }; fields["album"]?.let { putString(ALBUM, it) } }
            "playlist" -> { putString(FOCUS, "vnd.android.cursor.item/playlist"); putString(PLAYLIST, fields["playlist"] ?: query) }
            "genre" -> { putString(FOCUS, "vnd.android.cursor.item/genre"); putString(GENRE, fields["genre"] ?: query) }
            else -> putString(FOCUS, "vnd.android.cursor.item/*")
        }
    }

    private fun voice(tree: List<Node>) {
        if ((state?.actions ?: 0) and PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH == 0L) {
            record("voice.offered", "FAIL", "Takes spoken requests", "the session does not offer play-from-search, so \"play ... on <app>\" cannot work")
            return
        }
        // Requests come as  kind:words[|field=value...][=>words expected in what plays]  separated by ';'.
        val spec = args.getString("voice") ?: aWord(tree)?.let { "any:$it=>$it" } ?: ""
        spec.split(";").filter { it.isNotBlank() }.forEachIndexed { n, one ->
            val expect = one.substringAfter("=>", "").trim()
            val head = one.substringBefore("=>").split("|")
            val kind = head[0].substringBefore(":", "any").trim()
            val query = head[0].substringAfter(":").trim()
            val fields = head.drop(1).associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }
            quiet()
            onMain { controls.playFromSearch(query, voiceExtras(kind, query, fields)) }
            val ms = waitFor { playing() && (expect.isEmpty() || playingMatches(expect)) }
            check("voice.${n + 1}", "\"Play $query\" ($kind)" + if (expect.isNotEmpty()) " plays \"$expect\"" else " plays something", ms >= 0,
                if (playing()) "it played ${nowPlaying()}, album \"${metadata?.getString(MediaMetadataCompat.METADATA_KEY_ALBUM)}\"" else whyNotPlaying(),
                "now ${nowPlaying()}", ms)
        }
        // "Play music on <app>", with nothing named.
        quiet()
        onMain { controls.playFromSearch("", Bundle()) }
        var ms = waitFor { playing() }
        check("voice.unnamed", "\"Play music\" with nothing named plays something", ms >= 0, whyNotPlaying(), "now ${nowPlaying()}", ms)
        // Something that is not there: either a fallback plays or the car is told why not.
        quiet()
        val changes = stateChanges
        val asked = SystemClock.elapsedRealtime()
        onMain { controls.playFromSearch("zzqx no such thing qxzz", voiceExtras("any", "zzqx no such thing qxzz", emptyMap())) }
        ms = waitFor(6000) { playing() || lastErrorAt >= asked }
        record("voice.no_match", if (ms >= 0) "PASS" else "WARN", "A request for something that isn't there gets an answer",
            when {
                ms < 0 -> "nothing happened: nothing played and no message for the car to show" + if (stateChanges == changes) " (the session did not react at all)" else ""
                playing() -> "it fell back to playing ${nowPlaying()}"
                else -> "the car is told: \"$lastError\"" + if (state?.state != PlaybackStateCompat.STATE_ERROR) " (shown for a moment, then withdrawn)" else ""
            })
        quiet()
    }

    private fun playingMatches(expect: String): Boolean {
        val m = metadata ?: return false
        return listOf(title(), m.getString(MediaMetadataCompat.METADATA_KEY_ARTIST), m.getString(MediaMetadataCompat.METADATA_KEY_ALBUM),
            m.getString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST), controller?.queueTitle?.toString())
            .any { it?.contains(expect, ignoreCase = true) == true }
    }

    // --- interruptions, and coming back ----------------------------------------------------

    /** A navigation prompt or a call takes the sound away for a moment; then it comes back. */
    private fun interruptions() {
        onMain { controls.play() }
        if (waitFor { playing() } < 0) {
            record("focus.pauses", "SKIP", "Gives way when another sound takes over", "could not start playback first: ${whyNotPlaying()}")
            return
        }
        SystemClock.sleep(800)
        val audio = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { }.build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            record("focus.pauses", "SKIP", "Gives way when another sound takes over", "the system would not give this probe audio focus")
            return
        }
        var ms = waitFor(4000) { !playing() }
        check("focus.pauses", "Gives way when another sound takes over", ms >= 0, "still playing 4s after another app took audio focus", ms = ms)
        audio.abandonAudioFocusRequest(request)
        ms = waitFor(6000) { playing() }
        check("focus.returns", "Carries on when the other sound ends", ms >= 0, "did not resume within 6s of getting audio focus back (${stateName(state?.state)})", ms = ms)
        quiet()
    }

    /** The app is gone from memory; the car connects and presses play with nothing chosen. */
    private fun resume(service: ComponentName) {
        val was = nowPlaying()
        onMain { browser?.disconnect() }
        SystemClock.sleep(300)
        shell("am force-stop $target")
        SystemClock.sleep(700)
        state = null; metadata = null; queue = null
        if (!connect(service, "resume.connect", "Connects again after being removed from memory")) return
        onMain { controls.play() }
        val ms = waitFor { playing() }
        check("resume.play", "Play with nothing chosen picks up where it left off", ms >= 0,
            "nothing played (${whyNotPlaying()}); a car that presses play after connecting gets silence", "before: $was; now ${nowPlaying()}", ms)
        quiet()
    }

    // --- Play after a long pause, with the car still connected ----------------------------

    /**
     * `--mode long_pause`. A car stays connected to the app for the whole drive. Paused for
     * longer than the app's service stays in the foreground with nothing playing (ten
     * minutes with Media3), the service is an ordinary background one, still alive because
     * the car is bound to it; and Play from the car then has to bring it back into the
     * foreground before Android will give it the sound. This plays, pauses, waits ("-e
     * pause_s", 660 seconds unless told), and presses Play.
     */
    private fun longPause() {
        val seconds = args.getString("pause_s")?.toLong() ?: 660
        onMain { controls.play() }
        val began = waitFor { playing() }
        check("long_pause.play", "Play with nothing chosen starts playback", began >= 0, whyNotPlaying(), nowPlaying(), began)
        if (began < 0) return
        SystemClock.sleep(3000)
        onMain { controls.pause() }
        waitFor { !playing() }
        val at = position()
        say("  paused at ${at / 1000} s; waiting $seconds seconds with the connection held, as a parked car does...")
        SystemClock.sleep(seconds * 1000)
        val foreground = shell("dumpsys activity services $target").contains("isForeground=true")
        record("long_pause.background", "INFO", "After the pause the app's service is", if (foreground) "still in the foreground" else "no longer in the foreground (alive, with this probe bound to it)")
        onMain { controls.play() }
        val ms = waitFor { playing() }
        SystemClock.sleep(2500)
        val moved = position() > at + 1500
        check("long_pause.resume", "Play after a long pause, the car still connected, carries on", ms >= 0 && playing() && moved,
            whyNotPlaying() + ", at ${position() / 1000} s (was ${at / 1000} s)", "${nowPlaying()}, from ${at / 1000} s", ms)
        val service = shell("dumpsys activity services $target")
        check("long_pause.foreground", "And the service is in the foreground again", service.contains("isForeground=true"), "it is playing from a service that is not in the foreground")
        quiet()
    }

    // --- a tap on a queue that has just moved under the car -------------------------------

    /**
     * `--mode queue_slide`. A car's queue items are numbered by Media3 with their place in
     * the player's playlist, and a tap sends that number back. An app that holds only part
     * of a long queue in its playlist moves that part along as it plays, and every number
     * the car is still showing then means another song. This starts a long list ("-e list",
     * part of its name; `scripts/server longlist` makes one), keeps the queue as the car was
     * first shown it, goes far enough down it for the app's part to move, and at once taps
     * an entry of the queue it kept. Nothing in the tap says which queue it was made on, so
     * the app can't know which song was meant: it must play neither (above all not the song
     * that now sits at that place), and must send the queue again so the car redraws.
     */
    private fun queueSlide(root: String) {
        val wanted = args.getString("list") ?: "Long list"
        // The list, found as a car finds it: some folder two levels down by that name.
        var list: MediaItem? = null
        for (tab in children(root).first.orEmpty()) {
            list = children(tab.mediaId ?: continue).first.orEmpty().firstOrNull { it.isBrowsable && it.description.title?.contains(wanted) == true }
            if (list != null) break
        }
        if (list == null) {
            record("queue.slide", "FAIL", "A tap across the player's part of the queue moving", "no list named \"$wanted…\" to play: make one with scripts/server longlist 600 and open the app once so it is listed")
            return
        }
        // Its first song: straight in the folder, or in the first of the ranges a long list is shown as.
        var inside = children(list.mediaId!!).first.orEmpty()
        var first = inside.firstOrNull { it.isPlayable && it.mediaId?.startsWith("track/") == true }
        if (first == null) {
            inside = children(inside.firstOrNull { it.isBrowsable }?.mediaId ?: "").first.orEmpty()
            first = inside.firstOrNull { it.isPlayable && it.mediaId?.startsWith("track/") != false && it.description.title != "Shuffle" }
        }
        if (first == null) {
            record("queue.slide", "FAIL", "A tap across the player's part of the queue moving", "found \"${list.description.title}\" but no song in it")
            return
        }
        onMain { controls.playFromMediaId(first.mediaId, null) }
        waitFor { playing() }
        waitFor(6000) { (queue?.size ?: 0) > 150 }
        val before = queue.orEmpty().toList()
        fun song(item: MediaSessionCompat.QueueItem?) = item?.description?.mediaId
        if (before.size < 150) {
            record("queue.slide", "SKIP", "A tap across the player's part of the queue moving", "the queue shown is only ${before.size} long: nothing to move")
            return
        }
        // Down the queue until what the car is shown starts somewhere else: the app's part has moved.
        var went = -1
        for (step in listOf(130, before.size - 20)) {
            if (step >= before.size) continue
            val held = queue
            onMain { controls.skipToQueueItem(before[step].queueId) }
            waitFor(6000) { mediaId() == song(before[step]) }
            if (waitFor(1500) { queue !== held && song(queue?.firstOrNull()) != song(before.first()) } >= 0) { went = step; break }
        }
        if (went < 0) {
            record("queue.slide", "SKIP", "A tap across the player's part of the queue moving",
                "going down the queue of ${before.size} never changed where it starts: this app shows the car the whole queue, so no place can go stale")
            return
        }
        // At once, on the queue as it was shown before: the entry a dozen below where it went.
        val tapped = before[(went + 12).coerceAtMost(before.size - 1)]
        val now = queue.orEmpty()
        val wrong = now.getOrNull(tapped.queueId.toInt())
        val wasPlaying = mediaId()
        val sentBefore = queuesSent
        onMain { controls.skipToQueueItem(tapped.queueId) }
        // What the app does with it shows within a moment, if it does anything.
        val changed = waitFor(1200) { mediaId() != wasPlaying }
        check("queue.slide", "A tap on the queue as the car was showing it, just as the player's part of the queue moved, plays no song the driver did not tap",
            changed < 0 || mediaId() == song(tapped),
            "tapped \"${tapped.description.title}\" (place ${tapped.queueId} of the queue the car was showing); what plays is ${nowPlaying()}" +
                if (song(wrong) != null && mediaId() == song(wrong)) ", which is the song now at that place" else "",
            (if (changed < 0) "nothing was played" else "\"${tapped.description.title}\" plays") +
                "; the queue had moved from starting at \"${before.first().description.title}\" to \"${now.firstOrNull()?.description?.title}\"")
        if (changed < 0) {
            val resent = waitFor(2000) { queuesSent > sentBefore }
            check("queue.resent", "A tap that could mean two songs has the queue sent again, for the car to redraw", resent >= 0,
                "the queue was not sent again after the tap that was ignored", "sent again", resent)
        }
        // And once the car has caught up, a place means what it says.
        SystemClock.sleep(1500)
        val settled = queue.orEmpty()
        val active = settled.indexOfFirst { it.queueId == state?.activeQueueItemId }
        val next = settled.getOrNull(active + 3)
        if (next != null) {
            onMain { controls.skipToQueueItem(next.queueId) }
            val took = waitFor(6000) { mediaId() == song(next) }
            check("queue.settled", "A moment later, an entry of the queue as it now is plays that entry", took >= 0,
                "tapped \"${next.description.title}\"; what plays is ${nowPlaying()}", "\"${next.description.title}\"", took)
        }
        quiet()
    }

    // --- what an app that isn't the car may do ----------------------------------------------

    /**
     * `--mode outsider`. Run untrusted, it checks that an app with no standing gets no
     * connection at all, by either protocol. Run trusted (as Android Auto is), it starts
     * something playing and then tries to change the queue the two ways an app that is not
     * the app's own screens might: the app's own commands sent through a controller, and
     * intents sent to the exported service made to look like taps on the notification
     * (`forge`: the app's own command names; and always Media3's built-in ones, which can
     * carry a media item to play). The queue must be as it was.
     */
    private fun outsider(service: ComponentName, trusted: Boolean) {
        if (!trusted) {
            val refused = !connect(service, "outsider.probe", "(connecting the older way, as any app might)", expectRefusal = true)
            check("outsider.browse", "An app with no standing can't connect to browse the library", refused,
                "it connected: any app on the phone can list and search this library")
            val (controller, why) = media3Controller(service)
            check("outsider.controller", "An app with no standing can't connect a controller either", controller == null,
                "a Media3 controller connected", why)
            controller?.let { c -> onMain { c.release() } }
            // "-e covers <authority>": the app's cover provider, which must turn away whoever
            // the player turns away. (Any id will do: who is asking comes before what for.)
            args.getString("covers")?.let { authority ->
                val problem = unreadable(Uri.parse("content://$authority/al-outsider"))
                check("outsider.covers", "An app with no standing can't read covers", problem?.startsWith("SecurityException") == true,
                    if (problem == null) "it was given a cover" else "it was turned away, but not as someone not allowed: $problem", problem.orEmpty())
            }
            return
        }
        if (!connect(service, "outsider.connect", "Connects as a trusted caller, as a car does")) return
        // Something to play that sits among others, found the way a car finds it.
        var pick: MediaItem? = null
        val pending = ArrayDeque(listOf(browser!!.root to 0))
        var opened = 0
        while (pending.isNotEmpty() && pick == null && opened < 40) {
            val (id, depth) = pending.removeFirst()
            val kids = children(id).first.orEmpty()
            opened++
            val songs = kids.filter { it.isPlayable && !it.isBrowsable }
            if (songs.size >= 4) pick = songs[1]
            if (depth < 4) kids.filter { it.isBrowsable && it.mediaId?.startsWith("order-choice/") == false }.forEach { pending += it.mediaId!! to depth + 1 }
        }
        if (pick == null) {
            record("outsider.play", "SKIP", "Starts something playing", "no folder of four or more songs was found")
            return
        }
        onMain { controls.playFromMediaId(pick.mediaId, null) }
        val ms = waitFor { playing() }
        waitFor(4000) { (queue?.size ?: 0) > 2 }
        check("outsider.play", "Starts something playing, with a queue", ms >= 0 && (queue?.size ?: 0) > 2, whyNotPlaying() + ", queue of ${queue?.size}",
            "${nowPlaying()}, queue of ${queue?.size}", ms)
        if (ms < 0 || (queue?.size ?: 0) <= 2) return
        SystemClock.sleep(800)

        fun titles() = queue.orEmpty().map { it.description.title.toString() }
        fun place() = queue.orEmpty().indexOfFirst { it.queueId == state?.activeQueueItemId }
        val before = titles()
        val placeBefore = place()

        // 1. The app's own commands, through a controller that is trusted but isn't the app.
        val forge = args.getString("forge").orEmpty().split(';').filter { it.isNotBlank() }.map { spec ->
            val parts = spec.split('|')
            parts[0] to Bundle().apply {
                for (pair in parts.drop(1)) {
                    val (key, value) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    when {
                        value == "true" || value == "false" -> putBoolean(key, value == "true")
                        value.toIntOrNull() != null -> putInt(key, value.toInt())
                        else -> putString(key, value)
                    }
                }
            }
        }
        val (controller, why) = media3Controller(service)
        if (controller == null) {
            record("outsider.commands", "FAIL", "A trusted controller connects", "a Media3 controller could not connect: $why")
        } else {
            val taken = forge.filter { (action, extras) ->
                val result = onMain { controller.sendCustomCommand(androidx.media3.session.SessionCommand(action, Bundle.EMPTY), extras) }
                runCatching { result.get(3, TimeUnit.SECONDS).resultCode }.getOrDefault(-1) == androidx.media3.session.SessionResult.RESULT_SUCCESS
            }.map { it.first.substringAfterLast('.') }
            SystemClock.sleep(600)
            check("outsider.commands", "The app's own commands are refused from a controller that isn't the app", taken.isEmpty() && titles() == before,
                (if (taken.isNotEmpty()) "accepted: ${taken.joinToString()}; " else "") + "queue was ${before.size} songs, now ${titles().size}",
                "${forge.size} commands sent, all refused")
            onMain { controller.release() }
        }

        // 2. Intents to the exported service, made to look like the notification's own.
        val item = androidx.media3.common.MediaItem.Builder().setMediaId(pick.mediaId.orEmpty()).build()
        fun built(command: Int, parameter: Bundle.() -> Unit) = "$PLAYER_COMMAND_PREFIX$command" to Bundle().apply(parameter)
        val forged = forge + listOf(
            built(androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM) { putBundle(COMMAND_PARAMETER, item.toBundle()) },
            built(androidx.media3.common.Player.COMMAND_SEEK_TO_MEDIA_ITEM) { putInt(COMMAND_PARAMETER, before.size - 1) },
            built(androidx.media3.common.Player.COMMAND_CHANGE_MEDIA_ITEMS) { },
        )
        var delivered = 0
        val failures = mutableListOf<String>()
        for ((action, extras) in forged) {
            val intent = Intent(ACTION_CUSTOM).setComponent(service).putExtra(EXTRA_CUSTOM_ACTION, action).putExtra(EXTRA_CUSTOM_ACTION_EXTRAS, extras)
            runCatching { context.startService(intent) }.onSuccess { delivered++ }.onFailure { failures += it.javaClass.simpleName }
            SystemClock.sleep(120)
        }
        SystemClock.sleep(1500)
        // And the notification's own buttons, by the names any app can read out of the
        // session: like, shuffle, repeat ("-e forge_buttons", the actions).
        val buttonActions = args.getString("forge_buttons").orEmpty().split(';').filter { it.isNotBlank() }
        if (buttonActions.isNotEmpty()) {
            fun buttons() = state?.customActions.orEmpty().joinToString { "\"${it.name}\"" }
            fun modes() = onMain { "shuffle ${this.controller?.shuffleMode}, repeat ${this.controller?.repeatMode}" }
            val buttonsBefore = buttons()
            val modesBefore = modes()
            var sent = 0
            for (action in buttonActions) {
                val intent = Intent(ACTION_CUSTOM).setComponent(service).putExtra(EXTRA_CUSTOM_ACTION, action).putExtra(EXTRA_CUSTOM_ACTION_EXTRAS, Bundle())
                runCatching { context.startService(intent) }.onSuccess { sent++ }
                SystemClock.sleep(150)
            }
            SystemClock.sleep(1500)
            check("outsider.forged_buttons", "Intents made to look like the notification's like, shuffle and repeat buttons change nothing",
                buttons() == buttonsBefore && modes() == modesBefore,
                "the buttons were $buttonsBefore ($modesBefore) and are ${buttons()} (${modes()})",
                "$sent of ${buttonActions.size} intents reached the service; the buttons are still $buttonsBefore ($modesBefore)")
        }
        val after = titles()
        val placeAfter = place()
        // The song may have run on into the next by itself meanwhile; no further.
        val moved = placeAfter - placeBefore
        check("outsider.forged", "Intents made to look like the notification's can't change the queue", after == before && moved in 0..1,
            "the queue was ${before.size} songs at place $placeBefore (${before.take(4)}…) and is now ${after.size} at place $placeAfter (${after.take(4)}…)",
            "$delivered of ${forged.size} intents reached the service" + (if (failures.isNotEmpty()) " (the system refused the rest: ${failures.distinct().joinToString()})" else "") +
                "; queue unchanged at ${after.size} songs")
        if (delivered == 0) {
            record("outsider.forged_delivery", "WARN", "The forged intents reached the service", "none did, so the check above proves nothing")
        }
        quiet()
    }

    /** A Media3 controller connected to the service, or null and why not. */
    /**
     * `--mode stranger`. An app like a watch's companion on the phone: no notification
     * access, not a known host, and a Media3 controller of its own. Until the person allows
     * it in the app's Settings ("Apps that can control playback") it must be refused; once
     * allowed (`-e expect allowed`) it gets what a headset gets and no more: transport, the
     * song that is playing and its cover; not the library, not the queue, none of the app's
     * buttons. With `-e hold_s N` it stays connected that long and then says what it is left
     * with, for the rig to switch it off in Settings meanwhile.
     */
    private fun stranger(service: ComponentName, trusted: Boolean) {
        if (trusted) {
            record("stranger.standing", "FAIL", "Runs as an app with no standing", "the probe has notification access, so being let in proves nothing: run with --untrusted")
            return
        }
        val expectAllowed = args.getString("expect") == "allowed"
        val (controller, why) = media3Controller(service)
        if (!expectAllowed) {
            check("stranger.refused", "An app the person has not allowed gets no connection", controller == null, "a Media3 controller connected", why)
            controller?.let { c -> onMain { c.release() } }
            return
        }
        if (controller == null) {
            record("stranger.allowed", "FAIL", "An app the person allowed in Settings connects", "it was refused: $why")
            return
        }
        record("stranger.allowed", "PASS", "An app the person allowed in Settings connects")
        // (The app may have been started by this very connection, and be putting its last
        // queue back: with nothing in a player nobody can skip or seek, whoever they are.
        // What the probe is given is judged once there is a song, or after the limit.)
        val restored = waitFor { onMain { controller.mediaMetadata.title != null } }
        if (restored < 0) record("stranger.empty", "WARN", "Nothing is in the app's player", "skipping and seeking can't be judged with no song there: play something in the app first")
        fun has(command: Int) = onMain { controller.availableCommands.contains(command) }
        val names = mapOf(
            androidx.media3.common.Player.COMMAND_PLAY_PAUSE to "play/pause", androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT to "next",
            androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS to "previous", androidx.media3.common.Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM to "seek",
            androidx.media3.common.Player.COMMAND_STOP to "stop", androidx.media3.common.Player.COMMAND_GET_CURRENT_MEDIA_ITEM to "the song playing",
            androidx.media3.common.Player.COMMAND_GET_METADATA to "its details",
        )
        // Its press, first: a song that has not been made ready can't be sought in by
        // anybody, so what it may do is judged with the song playing. (A Media3 controller
        // shows its own press as done at once, and is put right by the session a moment
        // later if it was not: so the press is judged by what the session says after that
        // moment, the song actually playing.)
        val title = onMain { controller.mediaMetadata.title?.toString() }
        record("stranger.playing", "INFO", "What it is told is playing", title ?: "(nothing is in the player)")
        if (title != null) {
            val was = onMain { controller.isPlaying }
            if (!was) {
                onMain { controller.play() }
                val ms = waitFor { onMain { controller.isPlaying } }
                SystemClock.sleep(1500)
                check("stranger.press", "Its Play is carried out: the song plays", ms >= 0 && onMain { controller.isPlaying }, "the session did not say the song was playing", ms = ms)
            }
        }
        val missing = names.filterKeys { !has(it) }.values.filter { restored >= 0 || it !in setOf("next", "previous", "seek") }
        check("stranger.transport", "It may play, pause, skip and seek, and see what is playing", missing.isEmpty(), "not given: $missing", names.values.joinToString())
        val more = mapOf(
            androidx.media3.common.Player.COMMAND_GET_TIMELINE to "the queue", androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM to "choosing what plays",
            androidx.media3.common.Player.COMMAND_CHANGE_MEDIA_ITEMS to "changing the queue", androidx.media3.common.Player.COMMAND_SEEK_TO_MEDIA_ITEM to "jumping in the queue",
            androidx.media3.common.Player.COMMAND_SET_SHUFFLE_MODE to "shuffle", androidx.media3.common.Player.COMMAND_SET_REPEAT_MODE to "repeat",
        ).filterKeys { has(it) }.values
        check("stranger.no_queue", "It is given nothing of the queue, and cannot choose what plays", more.isEmpty(), "it was also given: $more")
        val sessionCommands = onMain { controller.availableSessionCommands.commands.size }
        check("stranger.no_library", "It is given no session commands: nothing of the library, none of the app's buttons", sessionCommands == 0, "$sessionCommands session commands")
        val items = onMain { controller.mediaItemCount }
        check("stranger.one_song", "What it is shown of the queue is the song that is playing, alone", items <= 1, "it sees $items items")
        if (title != null) {
            onMain { controller.mediaMetadata.artworkUri }?.let { cover ->
                val problem = unreadable(cover)
                check("stranger.cover", "It is given the cover of what is playing", problem == null, problem.orEmpty())
            }
            // Its Pause, judged the same way; and the song is left paused, as it was found.
            onMain { controller.pause() }
            val ms = waitFor { onMain { !controller.isPlaying } }
            SystemClock.sleep(1500)
            check("stranger.pause", "Its Pause is carried out", ms >= 0 && !onMain { controller.isPlaying } && !onMain { controller.playWhenReady }, "the session says the song is still playing", ms = ms)
        }
        args.getString("hold_s")?.toLongOrNull()?.let { seconds ->
            say("holding the connection for $seconds s (switch the probe off in the app's Settings now)")
            // (Media3 always leaves a controller the one command that lets it go,
            // COMMAND_RELEASE: "nothing" is nothing but that.)
            fun left() = onMain { (0 until controller.availableCommands.size()).map { controller.availableCommands.get(it) }.filter { it != androidx.media3.common.Player.COMMAND_RELEASE } }
            val ms = waitFor(seconds * 1000) { onMain { !controller.isConnected } || (left().isEmpty() && onMain { controller.availableSessionCommands.commands.isEmpty() }) }
            check("stranger.cut", "Switched off in Settings, its open connection is left with nothing", ms >= 0,
                "after $seconds s it still had the player commands ${left()}", "no command but the one that lets it go, ${ms} ms into the wait", ms)
            if (ms >= 0) {
                onMain { controller.play() }
                SystemClock.sleep(1500)
                check("stranger.cut_press", "And a Play it sends then is not carried out", !onMain { controller.isPlaying } && !onMain { controller.playWhenReady }, "the player started")
            }
        }
        onMain { controller.release() }
    }

    private fun media3Controller(service: ComponentName): Pair<androidx.media3.session.MediaController?, String> {
        val future = runCatching {
            onMain {
                androidx.media3.session.MediaController.Builder(context, androidx.media3.session.SessionToken(context, service)).buildAsync()
            }
        }.getOrElse { return null to "no session token: $it" }
        return runCatching { future.get(limitMs, TimeUnit.MILLISECONDS) }.fold({ it to "" }, { null to (it.cause ?: it).toString().take(160) })
    }

    /** When nobody is signed in, the car should be told so in words, not shown a blank. */
    /**
     * `--mode offline`, with the server out of reach (stopped, or the phone in flight mode):
     * what a car shows with no signal. Every folder still opens within the limit; the
     * Downloads tab lists what is on the phone and a song chosen there plays; a song chosen
     * in any other tab plays too (offline, they show only what can be played); search and a
     * spoken request find what is on the phone. Something must have been downloaded first.
     */
    private fun offline(root: String) {
        val tree = browse(root)
        artwork(tree)
        val tabs = tree.firstOrNull()?.children.orEmpty()
        val downloadsTab = tabs.firstOrNull { it.description.title?.toString() == (args.getString("downloads_tab") ?: "Downloads") }
        check("offline.downloads_tab", "There is a Downloads tab", downloadsTab != null, "tabs: " + tabs.joinToString { "\"${it.description.title}\"" })
        if (downloadsTab == null) return
        val underDownloads = tree.filter { it.id == downloadsTab.mediaId || it.path.startsWith("/${downloadsTab.description.title}") }
        val downloaded = underDownloads.flatMap { songs(tree, it) }.distinctBy { it.mediaId }
        check("offline.downloads", "Downloads lists what is on the phone, with no server", downloaded.isNotEmpty(),
            "no songs under Downloads (download something first)", "${downloaded.size} songs under ${underDownloads.size} folders")
        if (downloaded.isEmpty()) return

        fun plays(item: MediaItem, id: String, title: String) {
            quiet()
            onMain { controls.playFromMediaId(item.mediaId, null) }
            val ms = waitFor { playing() }
            check(id, title, ms >= 0, "\"${item.description.title}\": ${whyNotPlaying()}", "now ${nowPlaying()}", ms)
        }
        plays(downloaded.random(), "offline.play_download", "A song chosen in Downloads plays")
        // Elsewhere: offline, every song a tab lists is one that can play.
        val elsewhere = tree.filter { it !in underDownloads && it.depth > 0 }.flatMap { songs(tree, it) }.distinctBy { it.mediaId }
        if (elsewhere.isEmpty()) {
            record("offline.play_elsewhere", "WARN", "A song chosen in another tab plays", "no songs listed outside Downloads")
        } else {
            elsewhere.shuffled().take(3).forEachIndexed { n, item -> plays(item, "offline.play_elsewhere.${n + 1}", "A song listed in another tab plays (offline, only what can play is listed)") }
        }
        // Search and a spoken request look in what is on the phone.
        val word = downloaded.flatMap { it.description.title.toString().split(" ") }.firstOrNull { it.length >= 4 && it.all(Char::isLetter) }
        if (word != null) {
            val t0 = SystemClock.elapsedRealtime()
            val (found, error) = searchFor(word)
            check("offline.search", "Search finds what is on the phone", !found.isNullOrEmpty(), error ?: "nothing found for \"$word\"",
                "\"$word\": ${found?.size} results", SystemClock.elapsedRealtime() - t0)
            val title = downloaded.first { it.description.title.toString().contains(word) }.description.title.toString()
            quiet()
            onMain { controls.playFromSearch(title, voiceExtras("song", title, emptyMap())) }
            val ms = waitFor { playing() && playingMatches(title) }
            check("offline.voice", "\"Play $title\" plays it, from the phone", ms >= 0, "${whyNotPlaying()}; now ${nowPlaying()}", "now ${nowPlaying()}", ms)
        }
        quiet()
    }

    private fun signedOut(root: String) {
        val asked = SystemClock.elapsedRealtime()
        // Before anything is asked of it: a car showing only its player (the home screen's
        // card, say) opens no folder, and must still be told why nothing plays.
        val unasked = waitFor(4000) { state?.state == PlaybackStateCompat.STATE_ERROR && !state?.errorMessage.isNullOrBlank() }
        check("signed_out.unasked", "Says sign-in is needed without being asked anything", unasked >= 0,
            "four seconds after connecting, with no folder opened, the playback state is ${stateName(state?.state)} with no message",
            "\"${state?.errorMessage}\"", unasked)
        // A search must be answered, not left for the car to give up on.
        val t0 = SystemClock.elapsedRealtime()
        val (found, searchError) = searchFor("anything")
        val took = SystemClock.elapsedRealtime() - t0
        check("signed_out.search", "A search while signed out is answered at once", took < 3000,
            "it took $took ms (${searchError ?: "${found?.size} results"}); the car shows a spinner until its own time limit",
            searchError ?: "${found?.size} results", took)
        val (kids, error, _) = children(root)
        onMain { controls.play() }
        waitFor(5000) { state?.state == PlaybackStateCompat.STATE_ERROR }
        val standing = state?.state == PlaybackStateCompat.STATE_ERROR && !state?.errorMessage.isNullOrBlank()
        check("signed_out.message", "Tells the car, in words, that sign-in is needed", standing,
            (if (lastErrorAt >= asked) "an error was shown only for a moment (\"$lastError\") and withdrawn; the car needs it to stay"
            else "no error message in the playback state") + " (state: ${stateName(state?.state)}; root children: ${kids?.size ?: error})",
            "\"${state?.errorMessage}\" (code ${state?.errorCode})")
        check("signed_out.silent", "Plays nothing while signed out", !playing(), "it started playing ${nowPlaying()}")
        record("signed_out.resolution", "INFO", "Offers the car a sign-in button",
            state?.extras?.keySet()?.filter { it.contains("ERROR_RESOLUTION") }?.joinToString { "${it.substringAfterLast('.')}=${@Suppress("DEPRECATION") state?.extras?.get(it)}" }
                ?.ifEmpty { null } ?: "no error-resolution extras; the message alone is shown")
    }

    // --- plumbing --------------------------------------------------------------------------

    /** The SHA-256 of the certificate this probe is signed with, as 64 hex digits. */
    private fun certificate(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        val signer = info.signingInfo!!.apkContentsSigners.first().toByteArray()
        return java.security.MessageDigest.getInstance("SHA-256").digest(signer).joinToString("") { "%02x".format(it) }
    }

    /** Restores an unopened Order choice after reconnecting within the same legacy process. */
    private fun orderReconnect(service: ComponentName) {
        val playlist = requireNotNull(args.getString("media_id"))
        val menu = "order/$playlist"
        if (!connect(service, "connect", "Connects")) return
        onMain { controls.playFromMediaId("play/$playlist", null) }
        if (waitFor { playing() } < 0) {
            check("order.playing", "Playback keeps the service alive", false, whyNotPlaying())
            return
        }
        fun current(items: List<MediaItem>?) = items?.singleOrNull { it.description.subtitle == "Current" }?.description?.title
        val choices = children(menu).first
        val before = current(choices)
        val unused = choices?.singleOrNull { it.isBrowsable && it.description.title == "Artist" && before != "Artist" }?.mediaId
        if (before == null || unused == null) {
            check("order.menu", "The Order menu has a current and an unused choice", false, "current=$before")
            return
        }
        val oldRow = children(playlist).first?.firstOrNull()?.description?.title
        onMain { browser!!.disconnect() }
        if (!connect(service, "order.reconnect", "The same legacy process reconnects")) return
        val stillPlaying = playing()
        val restored = children(unused).first?.firstOrNull()?.description?.title
        val reopened = children(menu).first
        val after = current(reopened)
        check("order.restore", "The cached choice opens the current playlist without changing it",
            stillPlaying && oldRow != null && restored == oldRow && before == after,
            "playing=$stillPlaying, current $before to $after, order row $oldRow to $restored",
            "playing, $before still Current, $restored")
        val fresh = reopened?.singleOrNull { it.description.title == "Artist" }?.mediaId
        val chosen = fresh?.let { children(it).first?.firstOrNull()?.description?.title }
        check("order.fresh", "A fresh choice in the new connection applies", fresh != unused && chosen == "Order: by artist",
            "fresh choice returned $chosen", "Artist became the saved order")
    }

    /**
     * `--mode steps`, for scripted walks: connect warm, as a car that is already plugged in,
     * then carry out `-e steps` in order, separated by `;`: `play`, `pause`, `next`,
     * `vol:+` / `vol:-` (the car's volume buttons, through the session), `media:<id>` (a
     * song chosen in the car's lists), `search:<words>` (a spoken request), `wait:<ms>`,
     * `art` (whether the now-playing artwork opens, as the car would open it). For the walk
     * kit's car set (the Windows repository's walks/kit/checks/car.py): `watch:<folder>` and
     * `unwatch:<folder>` (kept subscribed; every load printed as a LOAD line, with the phone's
     * clock), `mark:<label>`, `prev`, `find:<words>` (the car's search box: FOUND),
     * `open:<folder>|<title>` (a row opened by its title: OPENED) and
     * `choose:<folder>|<title>` (a song row chosen by its title: CHOSE).
     * After each it prints what the session says (`STEP` lines). The connection stays bound
     * for the whole run: `wait` holds it, as a car that is left connected does.
     */
    private fun steps(service: ComponentName) {
        val asked = SystemClock.elapsedRealtime()
        if (!connect(service, "connect", "Connects")) return
        say("CONNECT ${SystemClock.elapsedRealtime()} ms=${SystemClock.elapsedRealtime() - asked}")
        // `watch`: folders kept subscribed, as a car keeps the screen it shows; each load the app
        // sends (the first, and each one after it says the folder changed) is printed whole.
        val watched = HashMap<String, MediaBrowserCompat.SubscriptionCallback>()
        var loads = 0
        fun json(items: List<MediaItem>) = JSONArray(items.map {
            JSONObject().put("id", it.mediaId).put("title", it.description.title?.toString())
                .put("subtitle", it.description.subtitle?.toString()).put("plays", it.isPlayable).put("opens", it.isBrowsable)
        })
        fun listed(parent: String): List<MediaItem>? {
            val got = CompletableFuture<List<MediaItem>?>()
            val callback = object : MediaBrowserCompat.SubscriptionCallback() {
                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) { got.complete(children) }
                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>, options: Bundle) { got.complete(children) }
                override fun onError(parentId: String) { got.complete(null) }
                override fun onError(parentId: String, options: Bundle) { got.complete(null) }
            }
            onMain { browser!!.subscribe(parent, callback) }
            val items = runCatching { got.get(limitMs, TimeUnit.MILLISECONDS) }.getOrNull()
            onMain { browser!!.unsubscribe(parent, callback) }
            return items
        }
        fun line(step: String) {
            val info = onMain { controller?.playbackInfo }
            val volume = info?.let { "${if (it.playbackType == MediaControllerCompat.PlaybackInfo.PLAYBACK_TYPE_REMOTE) "remote" else "local"} ${it.currentVolume}/${it.maxVolume}" }
            val music = (context.getSystemService(AudioManager::class.java)).getStreamVolume(AudioManager.STREAM_MUSIC)
            say("STEP ${SystemClock.elapsedRealtime()} $step playing=${playing()} now=${nowPlaying()} session_volume=$volume music_stream=$music")
        }
        line("connected")
        for (step in (args.getString("steps") ?: "").split(';').map(String::trim).filter(String::isNotEmpty)) {
            val (verb, rest) = step.split(':', limit = 2).let { it[0] to it.getOrNull(1) }
            when (verb) {
                "play" -> onMain { controls.play() }
                "pause" -> onMain { controls.pause() }
                "next" -> onMain { controls.skipToNext() }
                "vol" -> onMain { controller?.adjustVolume(if (rest == "-") AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, 0) }
                "media" -> onMain { controls.playFromMediaId(rest, null) }
                "search" -> onMain { controls.playFromSearch(rest, Bundle()) }
                "wait" -> SystemClock.sleep(rest?.toLongOrNull() ?: 1000)
                // The now-playing artwork, as the car would open it: whether it can be shown.
                "art" -> {
                    val m = onMain { metadata }
                    val bitmap = m?.let { listOf(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, MediaMetadataCompat.METADATA_KEY_ART).firstNotNullOfOrNull(it::getBitmap) }
                    val uri = m?.let { listOf(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, MediaMetadataCompat.METADATA_KEY_ART_URI).firstNotNullOfOrNull(it::getString) }?.let(Uri::parse)
                    say("STEP art ${when {
                        bitmap != null -> "shown (a ${bitmap.width}x${bitmap.height} picture)"
                        uri == null -> "none (no picture, no address)"
                        else -> unreadable(uri)?.let { "not shown ($it)" } ?: "shown ($uri)"
                    }}")
                }
                // A folder as the car is given it, in one go (no paging, as a car asks).
                "list" -> {
                    val got = CompletableFuture<List<MediaItem>>()
                    onMain {
                        browser!!.subscribe(rest!!, object : MediaBrowserCompat.SubscriptionCallback() {
                            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) { got.complete(children) }
                            override fun onError(parentId: String) { got.complete(emptyList()) }
                        })
                    }
                    val items = runCatching { got.get(limitMs, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
                    onMain { browser!!.unsubscribe(rest!!) }
                    fun name(item: MediaItem) = "${item.description.title}${if (item.isPlayable) " [plays]" else ""}${if (item.isBrowsable) " [opens: ${item.mediaId}]" else ""}"
                    say("STEP list $rest count=${items.size} first=${items.take(4).map(::name)} last=${items.lastOrNull()?.let(::name)}")
                }
                // A folder in full, one item to a line, in order (P37: a list's order in the car).
                "titles" -> {
                    val got = CompletableFuture<List<MediaItem>>()
                    onMain {
                        browser!!.subscribe(rest!!, object : MediaBrowserCompat.SubscriptionCallback() {
                            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) { got.complete(children) }
                            override fun onError(parentId: String) { got.complete(emptyList()) }
                        })
                    }
                    val items = runCatching { got.get(limitMs, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
                    onMain { browser!!.unsubscribe(rest!!) }
                    say("STEP titles $rest count=${items.size}")
                    for ((i, item) in items.withIndex()) say("ITEM $i\t${item.description.title}\t${item.description.subtitle}\t${if (item.isPlayable) "plays" else ""}${if (item.isBrowsable) "opens" else ""}\t${item.mediaId}")
                }
                "watch" -> {
                    val parent = rest!!
                    val callback = object : MediaBrowserCompat.SubscriptionCallback() {
                        fun loaded(children: List<MediaItem>?) {
                            val n = synchronized(watched) { ++loads }
                            say("LOAD ${SystemClock.elapsedRealtime()} $n $parent " + (children?.let { json(it).toString() } ?: "error"))
                        }
                        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>) = loaded(children)
                        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaItem>, options: Bundle) = loaded(children)
                        override fun onError(parentId: String) = loaded(null)
                        override fun onError(parentId: String, options: Bundle) = loaded(null)
                    }
                    synchronized(watched) { watched[parent] = callback }
                    onMain { browser!!.subscribe(parent, callback) }
                }
                "unwatch" -> synchronized(watched) { watched.remove(rest!!) }?.let { cb -> onMain { browser!!.unsubscribe(rest!!, cb) } }
                // The time on the phone's clock (elapsedRealtime, the same as /proc/uptime), for
                // lining the probe's lines up with what the walk did meanwhile.
                "mark" -> say("MARK ${SystemClock.elapsedRealtime()} $rest")
                "prev" -> onMain { controls.skipToPrevious() }
                // The car's search box: what it is given to show (not a spoken request).
                "find" -> {
                    val t0 = SystemClock.elapsedRealtime()
                    val (found, error) = searchFor(rest!!)
                    say("FOUND ${SystemClock.elapsedRealtime()} ms=${SystemClock.elapsedRealtime() - t0} " + (found?.let { json(it).toString() } ?: "error ${error}"))
                }
                // `open:<folder>|<title>`: the folder listed, then the row with that title in it
                // opened, as a person taps a row: what it lists is printed (OPENED).
                "open" -> {
                    val (parent, title) = rest!!.split('|', limit = 2).let { it[0] to it.getOrNull(1) }
                    val row = listed(parent)?.firstOrNull { it.description.title?.toString() == title }
                    if (row == null || !row.isBrowsable) say("OPENED ${SystemClock.elapsedRealtime()} none no row \"$title\" to open in $parent")
                    else say("OPENED ${SystemClock.elapsedRealtime()} ${row.mediaId} " + (listed(row.mediaId!!)?.let { json(it).toString() } ?: "error"))
                }
                // `choose:<folder>|<title>`: the folder listed, then the playable row with that
                // title chosen, as a person taps a song in the car's list.
                "choose" -> {
                    val (parent, title) = rest!!.split('|', limit = 2).let { it[0] to it.getOrNull(1) }
                    val row = listed(parent)?.firstOrNull { it.isPlayable && it.description.title?.toString() == title }
                    say("CHOSE ${SystemClock.elapsedRealtime()} ${row?.mediaId ?: "none"}")
                    row?.let { onMain { controls.playFromMediaId(it.mediaId, null) } }
                }
                "queue" -> say("STEP queue size=${queue?.size} now=${nowPlaying()} at=${queue?.indexOfFirst { it.queueId == state?.activeQueueItemId }}")
                // The whole queue, one song to a line, in the order it plays.
                "queueall" -> {
                    val q = queue.orEmpty()
                    say("STEP queueall size=${q.size} at=${q.indexOfFirst { it.queueId == state?.activeQueueItemId }}")
                    for ((i, item) in q.withIndex()) say("QITEM $i\t${item.description.title}")
                }
                else -> say("STEP unknown $step")
            }
            val quiet = verb in setOf("wait", "list", "titles", "queue", "queueall", "watch", "unwatch", "mark", "find", "open")
            if (!quiet) SystemClock.sleep(1500)
            if (verb != "list" && verb != "queue") line(step)
        }
        synchronized(watched) { watched.toMap() }.forEach { (parent, cb) -> onMain { browser!!.unsubscribe(parent, cb) } }
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun say(line: String) {
        sendStatus(0, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, line + "\n") })
    }

    private fun record(id: String, status: String, title: String, detail: String = "", ms: Long = -1) {
        results += JSONObject().put("id", id).put("status", status).put("title", title).put("detail", detail).put("ms", ms)
        say("%-5s %-24s %s%s%s".format(status, id, title, if (ms >= 0) "  (${ms} ms)" else "", if (detail.isNotEmpty()) "\n        $detail" else ""))
    }

    private fun check(id: String, title: String, ok: Boolean, problem: String, fine: String = "", ms: Long = -1, warnOnly: Boolean = false) =
        record(id, if (ok) "PASS" else if (warnOnly) "WARN" else "FAIL", title, if (ok) fine else problem, ms)

    private fun describe(b: Bundle?): String = b?.keySet()?.sorted()?.joinToString(", ", "{", "}") { "${it.substringAfterLast('.')}=${@Suppress("DEPRECATION") b.get(it)}" } ?: "none"

    private fun stateName(s: Int?) = when (s) {
        null -> "unknown"; PlaybackStateCompat.STATE_NONE -> "none"; PlaybackStateCompat.STATE_STOPPED -> "stopped"
        PlaybackStateCompat.STATE_PAUSED -> "paused"; PlaybackStateCompat.STATE_PLAYING -> "playing"
        PlaybackStateCompat.STATE_BUFFERING -> "buffering"; PlaybackStateCompat.STATE_ERROR -> "error"
        PlaybackStateCompat.STATE_CONNECTING -> "connecting"; else -> "state $s"
    }

    private companion object {
        /** What the app calls the row that plays a list in its order (P29). */
        const val PLAY_ALL = "Play all"
        const val BROWSER_SERVICE = "android.media.browse.MediaBrowserService"
        const val CAR_APPLICATION = "com.google.android.gms.car.application"
        const val CAR_NOTIFICATION_ICON = "com.google.android.gms.car.notification.SmallIcon"
        const val SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        const val STYLE_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val STYLE_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val STYLE_SINGLE = "android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT"
        const val GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        const val ROOT_CHILDREN_LIMIT = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT"
        const val ROOT_CHILDREN_SUPPORTED_FLAGS = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
        const val MEDIA_ART_SIZE_HINT = "android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS"
        const val CUSTOM_BROWSER_ACTION_LIMIT = "androidx.media.utils.MediaBrowserCompat.extras.CUSTOM_BROWSER_ACTION_LIMIT"
        const val EXTRA_RECENT = "android.service.media.extra.RECENT"
        const val FOCUS = "android.intent.extra.focus"
        const val ARTIST = "android.intent.extra.artist"
        const val ALBUM = "android.intent.extra.album"
        const val TITLE = "android.intent.extra.title"
        const val PLAYLIST = "android.intent.extra.playlist"
        const val GENRE = "android.intent.extra.genre"

        // How Media3 writes a custom notification action into the intent it starts its
        // service with, and how it names its built-in player commands when sent that way
        // (CustomCommandPendingIntentBuilder and CommandButton in media3-session).
        const val ACTION_CUSTOM = "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION"
        const val EXTRA_CUSTOM_ACTION = "androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION"
        const val EXTRA_CUSTOM_ACTION_EXTRAS = "androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION_EXTRAS"
        const val PLAYER_COMMAND_PREFIX = "androidx.media3.session.PLAYER_COMMAND_"
        const val COMMAND_PARAMETER = "androidx.media3.session.CUSTOM_COMMAND_PARAMETER"
    }
}
