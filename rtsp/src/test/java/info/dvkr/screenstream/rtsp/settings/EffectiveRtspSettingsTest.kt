package info.dvkr.screenstream.rtsp.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class EffectiveRtspSettingsTest {

    private val stored = RtspSettings.Data(
        videoCodecAutoSelect = false,
        videoCodec = "c2.qti.hevc.encoder",
        videoResizeFactor = 100F,
        videoFps = 60,
        videoBitrateBits = 8_000_000,
        audioCodecAutoSelect = false,
        audioCodec = "c2.android.opus.encoder",
        audioBitrateBits = 64_000,
        enableMic = true,
        muteMic = true,
        clientProtocol = RtspSettings.Values.ProtocolPolicy.UDP,
        serverAddress = "rtsps://host:8322/live/x"
    )

    @Test
    fun withDebugOptionsOnTheStoredValuesAreUsed() = assertSame(stored, stored.effective(debugOptionsEnabled = true))

    @Test
    fun withDebugOptionsOffOnlyTheEncodersRateAndAudioBitrateChange() = assertEquals(
        stored.copy(videoCodecAutoSelect = true, videoCodec = "", videoFps = 15, audioCodecAutoSelect = true, audioCodec = "", audioBitrateBits = 128_000),
        stored.effective(debugOptionsEnabled = false)
    )

    @Test
    fun aDebugSwitchWithAutoStoredAsksForTheSameEncoders() {
        val auto = stored.copy(videoCodecAutoSelect = true, audioCodecAutoSelect = true)
        listOf(auto, auto.effective(debugOptionsEnabled = false)).forEach {
            assertNull(it.requestedVideoEncoder()); assertNull(it.requestedAudioEncoder())
        }
        assertEquals("c2.qti.hevc.encoder", stored.requestedVideoEncoder()); assertEquals("c2.android.opus.encoder", stored.requestedAudioEncoder())
        assertNull(stored.effective(debugOptionsEnabled = false).requestedVideoEncoder())
        assertNull(stored.effective(debugOptionsEnabled = false).requestedAudioEncoder())
    }

    @Test
    fun theStoredValuesComeBackWhenDebugOptionsTurnOn() {
        val before = stored.copy()
        stored.effective(debugOptionsEnabled = false)
        assertEquals(before, stored); assertSame(stored, stored.effective(debugOptionsEnabled = true))
    }
}
