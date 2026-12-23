package info.dvkr.screenstream.common.module

/**
 * Runs the WebRTC library initialization at most once. The initialization sets process-wide library state and must
 * not run while a factory is alive, and the publisher and the stream preview's receiver each own a factory that can
 * be alive at the same time, so both go through [process]. A call that throws does not count: the next one runs it.
 */
public class WebRtcLibraryInit {

    @Volatile
    private var done: Boolean = false

    public fun ensure(initialize: () -> Unit) {
        if (done) return
        synchronized(this) {
            if (done) return
            initialize()
            done = true
        }
    }

    public companion object {
        public val process: WebRtcLibraryInit = WebRtcLibraryInit()
    }
}
