package info.dvkr.screenstream.common.ui

/**
 * What the floating bubble must show, derived from the only two facts every streaming module
 * publishes: is a capture session alive, and is media actually reaching a consumer.
 *
 * This exists as one function because the bubble is painted from TWO places - the state collector
 * and the moment the overlay window is created - and those two drifted apart: window creation used
 * to read `isStreaming` alone, so a bubble created while the transport was down came up green and
 * stayed green, because the collector de-duplicates and had nothing new to send. A viewer then saw
 * "streaming fine" while the app was retrying a dead connection.
 *
 * Deliberately UI-free: the colours live in the view, the decision lives here, and this is the part
 * a JVM test can pin down (`:app` has no test source set).
 */
public enum class OverlayBubbleState {
    /** No capture session: nothing is being streamed and a tap starts one. */
    IDLE,

    /** Session alive, media not flowing: the first connect and every reconnect attempt. */
    CONNECTING,

    /** Session alive and media is reaching a consumer. */
    ACTIVE;

    public companion object {
        /**
         * @param streaming a capture session exists (it stays true for the whole of a reconnect).
         * @param activeConsumer media is reaching a consumer right now (RTSP client ACTIVE, an RTSP
         *   server client that has been sent data, or a live WebRTC/WHIP publish).
         */
        public fun of(streaming: Boolean, activeConsumer: Boolean): OverlayBubbleState = when {
            streaming.not() -> IDLE
            activeConsumer -> ACTIVE
            else -> CONNECTING
        }
    }
}
