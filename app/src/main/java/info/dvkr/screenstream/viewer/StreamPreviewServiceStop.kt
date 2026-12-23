package info.dvkr.screenstream.viewer

/**
 * When [StreamPreviewService] stops itself: only once it is foreground, since a service started with `startForegroundService` and
 * stopped before `startForeground` takes the process down; only with the last start it was handed, so a start sent since keeps it; and
 * once.
 */
internal class StreamPreviewServiceStop {
    private var foreground = false
    private var lastStartId = 0

    /** Stopped itself because the preview had ended. */
    var ending: Boolean = false
        private set

    /** An end for another reason closes the preview; after its own stop there is nothing left to close, and a preview opened since must not be. */
    val closesPreviewOnDestroy: Boolean
        get() = ending.not()

    fun wentForeground() {
        foreground = true
    }

    fun started(startId: Int) {
        lastStartId = startId
    }

    /** Asks [stopSelfResult] with the last start once the service is foreground and the preview has [ended]; true when it stops. */
    fun stopIfEnded(ended: () -> Boolean, stopSelfResult: (startId: Int) -> Boolean): Boolean {
        if (ending || foreground.not() || ended().not()) return false
        ending = stopSelfResult(lastStartId)
        return ending
    }
}
