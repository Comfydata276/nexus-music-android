package org.medianexus.music.update

import android.content.Intent

/** Android can create the Application to deliver a result before the updater is ready. */
internal class InstallReplyInbox {
    private data class Reply(val session: Int, val status: Int, val confirm: Intent?)

    private var receiver: ((Int, Int, Intent?) -> Unit)? = null
    private val pending = mutableListOf<Reply>()

    @Synchronized
    fun receive(session: Int, status: Int, confirm: Intent?) {
        val deliver = receiver
        if (deliver == null) pending += Reply(session, status, confirm)
        else deliver(session, status, confirm)
    }

    @Synchronized
    fun attach(deliver: (Int, Int, Intent?) -> Unit) {
        receiver = deliver
        for (reply in pending) deliver(reply.session, reply.status, reply.confirm)
        pending.clear()
    }
}

internal val InstallReplies = InstallReplyInbox()
