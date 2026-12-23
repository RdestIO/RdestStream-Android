package info.dvkr.screenstream.whep.grid

import android.view.Surface
import info.dvkr.screenstream.whep.WhepEvent

/** What a [GridPlayer] reports; every tile event names the tile and the attempt passed to `play`. */
public sealed interface GridEvent {

    /**
     * [event] of [tile]'s connection or of one of its surfaces. Never [WhepEvent.CannotDecode] with `overloaded = true`:
     * the grid judges load for the whole page ([Overloaded], [NoDecoder]). Never [WhepEvent.FrameDrawn]: see [FrameDrawn].
     */
    public data class Tile(public val tile: Long, public val event: WhepEvent) : GridEvent

    /**
     * The first frame of [attempt] drawn to [surface], once per attempt and attached surface. [width] × [height]: that
     * frame's decoded size, before rotation, as [WhepEvent.Playing] reports it.
     */
    public data class FrameDrawn(
        public val tile: Long,
        public val attempt: Long,
        public val surface: Surface,
        public val width: Int,
        public val height: Int
    ) : GridEvent

    /**
     * Frames of [attempt] arrive at [tile] but none is decoded for 6 s: received whole without packet loss, or dropped while
     * another tile decodes. Once per attempt; never in the same report as an [Overloaded], nor in the 15 s after a `resetLoad`.
     * [dropped]: they were dropped beside a decoding tile in at least one interval of those 6 s, so the page has no room for this
     * tile's decoder; otherwise they were received whole, a stream no decoder of the phone takes.
     */
    public data class NoDecoder(public val tile: Long, public val attempt: Long, public val dropped: Boolean) : GridEvent

    /** Fewer than half of the page's frames decoded for 6 s without packet loss, in load window [window]; once per window. */
    public data class Overloaded(public val window: Long) : GridEvent

    /**
     * The frame rate [attempt] of [tile] keeps up: the lower of its arrivals (received and dropped frames per second) in two
     * consecutive 2 s intervals. Reported first after two intervals, then only when it is at least 2 above the last report.
     */
    public data class Rate(public val tile: Long, public val attempt: Long, public val fps: Int) : GridEvent
}
