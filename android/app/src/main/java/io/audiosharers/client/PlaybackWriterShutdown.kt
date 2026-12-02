package io.audiosharers.client

/**
 * Wait for the playback writer to finish before the session owner releases
 * AudioTrack. This runs on the network coroutine's IO thread, NEVER the UI
 * thread. In particular, never release a track after a timed-out join.
 */
internal object PlaybackWriterShutdown {
    fun stopAndJoin(writer: Thread, clearQueue: () -> Unit) {
        clearQueue()
        writer.interrupt()
        var interruptedWhileWaiting = false
        while (writer.isAlive) {
            try {
                writer.join()
            } catch (_: InterruptedException) {
                interruptedWhileWaiting = true
                writer.interrupt()
            }
        }
        if (interruptedWhileWaiting) Thread.currentThread().interrupt()
    }
}
