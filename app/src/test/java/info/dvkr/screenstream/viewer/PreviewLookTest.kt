package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewLookTest {

    private fun ui(phase: PreviewPhase, hadFrame: Boolean = true, audio: Boolean = true, on: Boolean = false) =
        PreviewUi("1", "Dron 2", phase, hadFrame, 1920, 1080, audio, on)

    // One mapping for the full screen, the window and the tab.
    @Test fun everyCloseMessageHasItsWords() {
        assertEquals(PreviewText(R.string.app_preview_no_access), CloseMessage.NoAccess.text)
        assertEquals(PreviewText(R.string.app_preview_stream_gone), CloseMessage.StreamGone.text)
        assertEquals(PreviewText(R.string.app_preview_no_decoder, "H.265"), CloseMessage.NoDecoder("H.265").text)
        assertEquals(PreviewText(R.string.app_preview_codec_unsupported), CloseMessage.NoDecoder(null).text)
        assertEquals(PreviewText(R.string.app_preview_overloaded, "AV1"), CloseMessage.Overloaded("AV1").text)
        assertEquals(PreviewText(R.string.app_preview_unavailable), CloseMessage.PlayerUnavailable.text)
        assertEquals(PreviewText(R.string.app_preview_unsupported_address), CloseMessage.UnsupportedAddress.text)
    }

    @Test fun everyStatusHasItsWords() {
        assertEquals(PreviewText(R.string.app_preview_connecting), PreviewStatus.Connecting.text)
        assertEquals(PreviewText(R.string.app_preview_stream_stopped), PreviewStatus.Stopped(null).text)
        assertEquals(PreviewText(R.string.app_preview_stop_panel_stop), PreviewStatus.Stopped(StopReasonText.PANEL_STOP).text)
        assertEquals(CloseMessage.Overloaded("AV1").text, PreviewStatus.Message(CloseMessage.Overloaded("AV1")).text)
    }

    @Test fun theSoundButtonSaysWhatItDoesOrThatThereIsNoSound() {
        assertEquals(R.string.app_preview_sound_on, SoundButton.UNAVAILABLE.description)
        assertEquals(R.string.app_preview_no_sound, SoundButton.ABSENT.description)
        assertEquals(R.string.app_preview_sound_on, SoundButton.MUTED.description)
        assertEquals(R.string.app_preview_sound_off, SoundButton.ON.description)
    }

    @Test fun reconnectingShowsConnectingOverTheLastFrame() =
        assertEquals(PreviewLook(true, true, PreviewStatus.Connecting, false, SoundButton.MUTED), PreviewLook.of(ui(PreviewPhase.Reconnecting(1, 1_000))))

    @Test fun theFirstConnectionHasNoPictureYet() = assertFalse(PreviewLook.of(ui(PreviewPhase.Connecting(0), hadFrame = false)).picture)

    @Test fun onlyAPlayingPictureHidesTheControls() {
        assertTrue(PreviewLook.of(ui(PreviewPhase.Playing(0))).autoHideControls)
        listOf(PreviewPhase.Connecting(0), PreviewPhase.Stopped(null, 0), PreviewPhase.Closed(CloseMessage.NoAccess))
            .forEach { assertFalse(PreviewLook.of(ui(it)).autoHideControls, "$it") }
    }

    @Test fun aStoppedStreamShowsItsReason() =
        assertEquals(PreviewStatus.Stopped(StopReasonText.PANEL_STOP), PreviewLook.of(ui(PreviewPhase.Stopped(StopReasonText.PANEL_STOP, 0))).status)

    @Test fun aClosingMessageIsShown() =
        assertEquals(PreviewStatus.Message(CloseMessage.NoDecoder("H.265")), PreviewLook.of(ui(PreviewPhase.Closed(CloseMessage.NoDecoder("H.265")))).status)

    @Test fun theSoundButtonFollowsTheTrackAndTheSwitch() {
        assertEquals(SoundButton.UNAVAILABLE, PreviewLook.of(ui(PreviewPhase.Playing(0), audio = false)).sound)
        assertEquals(SoundButton.MUTED, PreviewLook.of(ui(PreviewPhase.Playing(0))).sound); assertEquals(SoundButton.ON, PreviewLook.of(ui(PreviewPhase.Playing(0), on = true)).sound)
    }

    // Added: a switch left on while no audio arrives does not show as on.
    @Test fun aSwitchLeftOnWithoutAudioIsUnavailable() =
        assertEquals(SoundButton.UNAVAILABLE, PreviewLook.of(ui(PreviewPhase.Reconnecting(1, 1_000), audio = false, on = true)).sound)

    // "No sound" only once the attempt has played without audio; only an enabled button switches.
    @Test fun noSoundIsSaidOnlyOnceTheStreamPlayedWithout() {
        assertEquals(SoundButton.ABSENT, PreviewLook.of(ui(PreviewPhase.Playing(0), audio = false).copy(audioAbsent = true)).sound)
        assertEquals(SoundButton.MUTED, PreviewLook.of(ui(PreviewPhase.Playing(0)).copy(audioAbsent = true)).sound)
        assertEquals(SoundButton.UNAVAILABLE, PreviewLook.of(ui(PreviewPhase.Connecting(0), audio = false)).sound)
        assertEquals(listOf(SoundButton.MUTED, SoundButton.ON), SoundButton.entries.filter { it.enabled })
    }

    // Added: a closed preview no longer draws to its surface, and without a message it shows no status.
    @Test fun aClosedPreviewShowsNoPicture() {
        assertFalse(PreviewLook.of(ui(PreviewPhase.Closed(CloseMessage.StreamGone))).picture)
        assertEquals(null, PreviewLook.of(ui(PreviewPhase.Closed(null))).status)
    }

    // Added: a stopped stream keeps its last frame under the reason, and the first connection's status is "connecting".
    @Test fun aStoppedStreamKeepsItsLastFrame() {
        assertEquals(PreviewLook(true, false, PreviewStatus.Stopped(null), false, SoundButton.MUTED), PreviewLook.of(ui(PreviewPhase.Stopped(null, 1))))
        assertEquals(PreviewLook(false, true, PreviewStatus.Connecting, false, SoundButton.UNAVAILABLE), PreviewLook.of(ui(PreviewPhase.Connecting(0), hadFrame = false, audio = false)))
    }
}
