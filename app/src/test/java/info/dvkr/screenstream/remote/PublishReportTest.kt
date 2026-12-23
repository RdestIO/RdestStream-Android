package info.dvkr.screenstream.remote

import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublishReportTest {

    @Test fun sourcesUseTheWireNames() {
        assertEquals("screen", VideoSourceType.SCREEN.wireName())
        assertEquals("usb_grabber", VideoSourceType.USB_GRABBER.wireName())
    }

    @Test fun onlyAnOpenFileCountsAsRecording() {
        assertFalse(RecordingState.Idle().isLocalRecording())
        assertFalse(RecordingState.Idle(RecordingError.NO_FOLDER).isLocalRecording())
        assertFalse(RecordingState.Starting.isLocalRecording())
        assertTrue(RecordingState.Recording(0L, 0, RecordingAudio.ON).isLocalRecording())
        assertTrue(RecordingState.Stopping.isLocalRecording())
    }

    @Test fun parametersComeInContractOrder() {
        assertEquals(listOf("source" to "usb_grabber", "local_recording" to "1"), PublishReport(VideoSourceType.USB_GRABBER, true).queryParameters())
        assertEquals(listOf("local_recording" to "0"), PublishReport(null, false).queryParameters())
    }

    @Test fun theLogLineShowsTheSentValues() {
        assertEquals("source=usb_grabber local_recording=1", PublishReport(VideoSourceType.USB_GRABBER, true).describe())
        assertEquals("source=none local_recording=0", PublishReport(null, false).describe())
    }

    @Test fun anUnloadedSettingsStoreReportsNoSource() {
        assertNull(PublishReport.sourceAtStart(loaded = false, setting = VideoSourceType.USB_GRABBER))
        assertEquals(VideoSourceType.USB_GRABBER, PublishReport.sourceAtStart(loaded = true, setting = VideoSourceType.USB_GRABBER))
    }
}
