package info.dvkr.screenstream.common.analytics

import kotlin.test.Test
import kotlin.test.assertEquals

class StreamingAnalyticsMappersTest {

    @Test
    fun permanentReconnectStopsAreErrors() {
        // Stop reasons emitted by the GiveUp effect in both modules.
        assertEquals(StopReasonGroup.ERROR, StreamingAnalyticsMappers.mapStopReasonGroup("RtspClientPermanent"))
        assertEquals(StopReasonGroup.ERROR, StreamingAnalyticsMappers.mapStopReasonGroup("PublisherPermanent"))
    }

    @Test
    fun existingStopReasonGroupsAreUnchanged() {
        assertEquals(StopReasonGroup.USER, StreamingAnalyticsMappers.mapStopReasonGroup("RtspModuleService. User action: Notification"))
        assertEquals(StopReasonGroup.SYSTEM, StreamingAnalyticsMappers.mapStopReasonGroup("RtspClientDisconnect"))
        assertEquals(StopReasonGroup.SYSTEM, StreamingAnalyticsMappers.mapStopReasonGroup("ProjectionCoordinator.onStop"))
        assertEquals(StopReasonGroup.ERROR, StreamingAnalyticsMappers.mapStopReasonGroup("CaptureFatal"))
        assertEquals(StopReasonGroup.ERROR, StreamingAnalyticsMappers.mapStopReasonGroup("RtspClientError"))
        assertEquals(StopReasonGroup.UNKNOWN, StreamingAnalyticsMappers.mapStopReasonGroup(null))
        assertEquals(StopReasonGroup.UNKNOWN, StreamingAnalyticsMappers.mapStopReasonGroup("   "))
    }
}
