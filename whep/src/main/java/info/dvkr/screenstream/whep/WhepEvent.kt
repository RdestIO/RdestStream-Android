package info.dvkr.screenstream.whep

import android.view.Surface

/**
 * What the WHEP answer says about the stream. [videoCodec]: the codec of the video the server sends, named for people
 * ("H.264"), or null without one. [answerOffersOpus]: the server's audio section carries Opus. It does not say that
 * sound plays: a PCMA stream sends audio without it, and MediaMTX answers a stream without audio, or with AAC, with
 * an open PCMU section that never carries a packet. Only [WhepEvent.AudioReceived] says that sound arrives.
 */
public data class WhepMedia(public val videoCodec: String?, public val answerOffersOpus: Boolean)

/**
 * What the player reports. Every event carries the [attempt] passed to `play`; [Lost], [Rejected], [CannotDecode]
 * and [Unavailable] end their attempt.
 */
public sealed interface WhepEvent {
    public val attempt: Long

    /** The server answered and the answer is being applied. */
    public data class Answered(override val attempt: Long, public val media: WhepMedia) : WhepEvent

    /** The first decoded frame while an attached surface shows it, and every change of the decoded size after it. */
    public data class Playing(override val attempt: Long, public val width: Int, public val height: Int) : WhepEvent

    /** Audio packets arrive; reported once per attempt, never from the answer alone. */
    public data class AudioReceived(override val attempt: Long) : WhepEvent

    /** The connection failed or ended after the server answered, or could not be set up. Worth another attempt. */
    public data class Lost(override val attempt: Long, public val cause: String) : WhepEvent

    /** The server refused the offer, did not answer within 20 s, or sent an answer that cannot be applied. [codecMismatch]: no codec of the stream is in the offer. */
    public data class Rejected(override val attempt: Long, public val status: Int?, public val codecMismatch: Boolean) : WhepEvent

    /** The stream cannot be played on this phone: no decoder, a decoder that cannot keep up ([overloaded]), or a codec it must not receive. */
    public data class CannotDecode(override val attempt: Long, public val codec: String?, public val overloaded: Boolean) : WhepEvent

    /** This player cannot receive at all (its factory or EGL context could not be created); every later `play` ends the same way. */
    public data class Unavailable(override val attempt: Long, public val cause: String) : WhepEvent

    /**
     * [surface] cannot show the picture and is no longer drawn to; the playback goes on. A surface outlives attempts:
     * [attempt] is the latest `play`'s (−1 before the first), so a host handles this event whatever its attempt.
     */
    public data class SurfaceFailed(override val attempt: Long, public val surface: Surface, public val cause: String) : WhepEvent

    /** The first frame drawn to [surface] since it was attached. [attempt]: as for [SurfaceFailed]. */
    public data class FrameDrawn(override val attempt: Long, public val surface: Surface) : WhepEvent
}
