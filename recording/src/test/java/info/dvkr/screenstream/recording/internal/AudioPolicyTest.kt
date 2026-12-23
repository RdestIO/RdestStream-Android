package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingAudio
import kotlin.test.Test
import kotlin.test.assertEquals

class AudioPolicyTest {

    @Test
    fun aLiveMicrophoneIsOnOrMuted() {
        assertEquals(RecordingAudio.ON, AudioPolicy.state(track = true, mic = true, muted = false))
        assertEquals(RecordingAudio.MUTED, AudioPolicy.state(track = true, mic = true, muted = true))
    }

    @Test
    fun aSilentTrackWithoutTheMicrophoneIsUnavailableWhatEverTheMute() {
        assertEquals(RecordingAudio.UNAVAILABLE, AudioPolicy.state(track = true, mic = false, muted = false))
        assertEquals(RecordingAudio.UNAVAILABLE, AudioPolicy.state(track = true, mic = false, muted = true))
    }

    @Test
    fun noTrackIsUnavailable() {
        assertEquals(RecordingAudio.UNAVAILABLE, AudioPolicy.state(track = false, mic = true, muted = false))
        assertEquals(RecordingAudio.UNAVAILABLE, AudioPolicy.state(track = false, mic = false, muted = true))
    }
}
