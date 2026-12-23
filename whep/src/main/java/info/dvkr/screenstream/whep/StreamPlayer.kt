package info.dvkr.screenstream.whep

import android.view.Surface
import kotlinx.coroutines.flow.Flow

/** Plays one stream at a time: [play] replaces the current playback. Failures arrive as [events]; no method throws. */
public interface StreamPlayer {
    /**
     * One collector at a time. Events emitted while nobody collects are kept for the next collector; only [WhepEvent.Answered],
     * [WhepEvent.Playing] and [WhepEvent.AudioReceived] are dropped, and only beyond 64 undelivered events. A collector
     * ignores events of attempts it no longer runs.
     */
    public val events: Flow<WhepEvent>

    public fun play(attempt: Long, signaling: WhepSignaling)

    /** The attached surfaces keep the last frame. */
    public fun stopPlayback()

    /** Off until set; kept for later playbacks. */
    public fun setAudioEnabled(enabled: Boolean)

    /**
     * From `surfaceCreated`. The host keeps to this:
     * - [detachSurface] from `surfaceDestroyed`, before it returns;
     * - a surface that another producer (a camera, a media player, a second renderer) holds is never attached.
     *
     * Blocks briefly while the surface's render thread starts. A surface that is not valid, or that the render thread
     * cannot draw to, is reported as [WhepEvent.SurfaceFailed] and not used; the first frame drawn to it, as
     * [WhepEvent.FrameDrawn].
     */
    public fun attachSurface(surface: Surface)

    /** From `surfaceDestroyed`; waits up to 1 s for the render thread to let go of [surface]. */
    public fun detachSurface(surface: Surface)

    /** Idempotent; waits up to 1 s per attached surface. The player does nothing afterwards. */
    public fun release()
}
