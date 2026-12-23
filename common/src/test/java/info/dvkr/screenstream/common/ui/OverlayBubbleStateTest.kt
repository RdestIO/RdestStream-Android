package info.dvkr.screenstream.common.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the one rule the floating bubble's colour has to obey, because it was broken in practice:
 * a bubble created during a reconnect showed ACTIVE. Measured on a Cat S62 Pro against 1.4.1 -
 * fill `#2E7D32` while the Stream tab read "Reconnecting to server… (#10)".
 */
class OverlayBubbleStateTest {

    @Test
    fun noSessionIsIdleWhateverTheConsumerSays() {
        assertEquals(OverlayBubbleState.IDLE, OverlayBubbleState.of(streaming = false, activeConsumer = false))
        // activeConsumer cannot outlive the session, but IDLE must not depend on that being true.
        assertEquals(OverlayBubbleState.IDLE, OverlayBubbleState.of(streaming = false, activeConsumer = true))
    }

    @Test
    fun sessionWithoutMediaIsConnecting() {
        assertEquals(OverlayBubbleState.CONNECTING, OverlayBubbleState.of(streaming = true, activeConsumer = false))
    }

    @Test
    fun sessionWithMediaIsActive() {
        assertEquals(OverlayBubbleState.ACTIVE, OverlayBubbleState.of(streaming = true, activeConsumer = true))
    }

    @Test
    fun streamingAloneNeverMeansActive() {
        // The exact defect: deciding from `streaming` alone turned every reconnect green.
        val fromStreamingAlone = OverlayBubbleState.of(streaming = true, activeConsumer = true)
        val duringReconnect = OverlayBubbleState.of(streaming = true, activeConsumer = false)
        assertEquals(OverlayBubbleState.ACTIVE, fromStreamingAlone)
        assertEquals(OverlayBubbleState.CONNECTING, duringReconnect)
    }
}
