package org.medianexus.carprobe

import android.app.Activity
import android.content.ComponentName
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.TextView

/** A visual car stand-in for hosts that only support ordinary browse rows. */
class BrowseActivity : Activity() {
    private data class Folder(val id: String, val title: CharSequence)

    private lateinit var browser: MediaBrowserCompat
    private lateinit var title: TextView
    private lateinit var rows: ListView
    private val opened = ArrayDeque<Folder>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = intent.getStringExtra("service")?.let(ComponentName::unflattenFromString)
        if (service == null) {
            finish()
            return
        }
        title = TextView(this).apply {
            textSize = 24f
            setPadding(24, 24, 24, 16)
        }
        rows = ListView(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(rows, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        browser = MediaBrowserCompat(this, service, object : MediaBrowserCompat.ConnectionCallback() {
            override fun onConnected() = open(Folder(browser.root, "Library"))
            override fun onConnectionFailed() { title.text = "Media browser could not connect" }
        }, Bundle().apply {
            putInt("androidx.media.utils.MediaBrowserCompat.extras.CUSTOM_BROWSER_ACTION_LIMIT", 0)
        })
        browser.connect()
    }

    private val listing = object : MediaBrowserCompat.SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowserCompat.MediaItem>) {
            if (parentId != opened.lastOrNull()?.id) return
            rows.adapter = SimpleAdapter(
                this@BrowseActivity,
                children.map { mapOf("title" to it.description.title, "subtitle" to it.description.subtitle) },
                android.R.layout.simple_list_item_2,
                arrayOf("title", "subtitle"),
                intArrayOf(android.R.id.text1, android.R.id.text2),
            )
            rows.setOnItemClickListener { _, _, position, _ ->
                val item = children[position]
                val id = item.mediaId
                if (id != null && item.isBrowsable) open(Folder(id, item.description.title ?: ""))
            }
        }

        override fun onError(parentId: String) {
            if (parentId == opened.lastOrNull()?.id) title.text = "Folder could not be read"
        }
    }

    private fun open(folder: Folder) {
        opened.lastOrNull()?.let { browser.unsubscribe(it.id, listing) }
        opened.addLast(folder)
        load(folder)
    }

    private fun load(folder: Folder) {
        title.text = folder.title
        rows.adapter = null
        browser.subscribe(folder.id, listing)
    }

    @Deprecated("Used by the test tool on API 28 and up.")
    override fun onBackPressed() {
        if (opened.size <= 1) {
            super.onBackPressed()
            return
        }
        browser.unsubscribe(opened.removeLast().id, listing)
        load(opened.last())
    }

    override fun onDestroy() {
        if (::browser.isInitialized) browser.disconnect()
        super.onDestroy()
    }
}
