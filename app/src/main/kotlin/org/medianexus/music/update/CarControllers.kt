package org.medianexus.music.update

/** The playback service writes on its looper. The installer reads a whole snapshot at commit. */
internal object CarControllers {
    @Volatile private var controllers: Set<Any> = emptySet()

    val isConnected: Boolean get() = controllers.isNotEmpty()

    fun connected(controller: Any) {
        controllers = controllers + controller
    }

    fun disconnected(controller: Any) {
        controllers = controllers - controller
    }

    fun serviceEnded() {
        controllers = emptySet()
    }
}
