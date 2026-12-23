package info.dvkr.screenstream.whep.grid

import android.view.Surface
import info.dvkr.screenstream.whep.WhepSignaling
import kotlinx.coroutines.flow.Flow

/**
 * Plays the tiles of one grid page, each tile its own connection. No method waits or throws: every call is handed to the
 * player's thread, failures arrive as [events]. One factory (decoders only), EGL context and audio module serve all
 * tiles; they are made by the first [play] or [attachSurface] and freed by [release].
 */
public interface GridPlayer {

    /**
     * One collector at a time; events emitted while nobody collects are kept for the next one, except
     * [GridEvent.Tile] with `Answered`, `Playing` or `AudioReceived` beyond 256 undelivered events. Nothing after [release].
     */
    public val events: Flow<GridEvent>

    /**
     * Closes [tile]'s connection, if any, and starts one for [attempt] that draws to the tile's surfaces. A factory that
     * could not be made ends this and every later attempt with `Unavailable`.
     */
    public fun play(tile: Long, attempt: Long, signaling: WhepSignaling)

    /** Closes [tile]'s connection, if any. Its surfaces keep the last frame. */
    public fun stop(tile: Long)

    /** Sound from [tile] only, from none with null; kept for later [play]s. No audio focus is taken. */
    public fun setSoundTile(tile: Long?)

    /**
     * Gives [surface] to [tile] (its own render thread, on the shared EGL context). A surface that is not valid or that
     * cannot get a renderer is reported as `SurfaceFailed`. The host keeps [surface] until [detachSurface]'s callback. A
     * surface whose earlier renderer is still letting it go gets its new one once that detach has called back.
     */
    public fun attachSurface(tile: Long, surface: Surface)

    /**
     * Takes [surface] from [tile]. [released] runs exactly once, on any thread: when the render thread no longer touches
     * the surface, or as soon as the player finds no renderer for it (never attached, failed, or the player released).
     */
    public fun detachSurface(tile: Long, surface: Surface, released: () -> Unit)

    /** Starts the next load window (a new player is in window 0); no load judgement for 15 s. */
    public fun resetLoad()

    /**
     * Closes every connection and frees every renderer, the factory, the EGL context, the audio module and the thread, in
     * this order, once; then runs [released] on any thread. A later call runs [released] at once. Measured with 9
     * connections: up to 2.4 s (task 0, E8).
     */
    public fun release(released: () -> Unit = {})
}
