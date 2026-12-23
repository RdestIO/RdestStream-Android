package info.dvkr.screenstream.common.module

/**
 * When a streaming module's service leaves the foreground and stops itself while something it hosts still needs the process (a local
 * recording finalizing its last file): asked while held, stopForeground and stopSelf wait for [released]. Starting the foreground again
 * cancels a waiting stopForeground; an intent the active module takes cancels a waiting stopSelf. Every decision and the platform call it
 * leads to run under one lock, so a hold that ends while a stop is asked is never missed and a stop released on the main thread cannot
 * land after a start on the module's thread.
 */
internal class ForegroundRelease {

    private var stopForegroundWaiting = false
    private var stopSelfWaiting = false

    /** Runs [stop] now, or at [released] while [held]. True when it ran now. */
    @Synchronized
    fun stopForeground(held: () -> Boolean, stop: () -> Unit): Boolean {
        stopForegroundWaiting = held()
        if (stopForegroundWaiting) return false
        stop()
        return true
    }

    /** Runs [stop] now, or at [released] while [held]. True when it ran now. */
    @Synchronized
    fun stopSelf(held: () -> Boolean, stop: () -> Unit): Boolean {
        stopSelfWaiting = held()
        if (stopSelfWaiting) return false
        stop()
        return true
    }

    /** A start that throws leaves a waiting stopForeground waiting. */
    @Synchronized
    fun startForeground(start: () -> Unit) {
        start()
        stopForegroundWaiting = false
    }

    @Synchronized
    fun inUse() {
        stopSelfWaiting = false
    }

    /** The hold has ended: runs what waited for it, once. */
    @Synchronized
    fun released(stopForeground: () -> Unit, stopSelf: () -> Unit) {
        val foreground = stopForegroundWaiting
        val self = stopSelfWaiting
        stopForegroundWaiting = false
        stopSelfWaiting = false
        if (foreground) stopForeground()
        if (self) stopSelf()
    }

    @Synchronized
    fun destroyed() {
        stopForegroundWaiting = false
        stopSelfWaiting = false
    }
}
