package info.dvkr.screenstream.viewer

import android.graphics.SurfaceTexture
import android.view.Surface
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.ui.FloatingWindowCorner
import info.dvkr.screenstream.common.ui.FloatingWindowGeometry
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import info.dvkr.screenstream.common.ui.FloatingWindowPlacement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamPreviewWindowPlacementTest {

    private fun ui(phase: PreviewPhase) = PreviewUi("1", "Dron 2", phase, true, 1920, 1080, false, false)

    private val open = listOf(PreviewPhase.Connecting(0), PreviewPhase.Playing(0), PreviewPhase.Reconnecting(1, 1_000), PreviewPhase.Stopped(null, 0))
    private val closedWithMessage = ui(PreviewPhase.Closed(CloseMessage.StreamGone))

    @Test fun theFirstWindowOpensInAnotherCornerThanTheGrabbers() {
        val g = FloatingWindowGeometry(1080, 2200, 200)
        assertNotEquals(g.initial(16F / 9F, 40), g.initial(StreamPreviewWindowPlacement.DEFAULT_ASPECT_RATIO, 40, StreamPreviewWindowPlacement.CORNER))
        assertEquals(40, g.initial(StreamPreviewWindowPlacement.DEFAULT_ASPECT_RATIO, 40, StreamPreviewWindowPlacement.CORNER).x)
    }

    // Both full screens draw their controls along the top, at the bottom end and (the grabber's) at the bottom centre.
    @Test fun overAFullScreenTheWindowOpensWhereNoControlIs() {
        assertEquals(FloatingWindowCorner.BOTTOM_START, StreamPreviewWindowPlacement.cornerFor(overFullScreen = true))
        assertEquals(FloatingWindowCorner.TOP_START, StreamPreviewWindowPlacement.cornerFor(overFullScreen = false))
        val b = FloatingWindowGeometry(2034, 1017, 252).initial(StreamPreviewWindowPlacement.DEFAULT_ASPECT_RATIO, 42, StreamPreviewWindowPlacement.cornerFor(true))
        val oldBottom = 500                   // the window that covered "Close preview" ended at y = 500
        val grabberStreamButtonStart = 689    // centred ControlPill of ~250 dp (656 px) in a 2034 px area
        assertTrue(b.y > oldBottom && b.x + b.width < grabberStreamButtonStart, "$b")
    }

    // Back from the grabber's full screen in portrait, bottom-start lies over the app's bottom tabs.
    @Test fun aWindowOpenedOverAFullScreenTakesTheUsualCornerOnceNoneIsOpen() {
        val corner = StreamPreviewWindowCorner()
        corner.fullScreenOpen(true)
        corner.windowAsked(overFullScreen = true)
        assertEquals(FloatingWindowCorner.BOTTOM_START, corner.corner)
        assertFalse(corner.fullScreenOpen(true))
        assertEquals(FloatingWindowCorner.BOTTOM_START, corner.corner)

        assertTrue(corner.fullScreenOpen(false))
        assertEquals(StreamPreviewWindowPlacement.CORNER, corner.corner)
        // A full screen opened later does not take it back.
        assertFalse(corner.fullScreenOpen(true))
        assertEquals(StreamPreviewWindowPlacement.CORNER, corner.corner)
    }

    // The activity's first frame: the window is asked for before the grabber's full screen has opened.
    @Test fun noFullScreenOpenYetIsNotOneThatClosed() {
        val corner = StreamPreviewWindowCorner()
        corner.fullScreenOpen(false)
        corner.windowAsked(overFullScreen = true)
        assertFalse(corner.fullScreenOpen(false))
        assertEquals(FloatingWindowCorner.BOTTOM_START, corner.corner)

        corner.fullScreenOpen(true)
        assertTrue(corner.fullScreenOpen(false))
        assertEquals(StreamPreviewWindowPlacement.CORNER, corner.corner)
    }

    @Test fun aWindowAskedForOutsideAFullScreenStaysInTheUsualCorner() {
        val corner = StreamPreviewWindowCorner()
        corner.fullScreenOpen(true)
        corner.windowAsked(overFullScreen = false)
        assertEquals(StreamPreviewWindowPlacement.CORNER, corner.corner)
        corner.fullScreenOpen(false)
        assertEquals(StreamPreviewWindowPlacement.CORNER, corner.corner)
    }

    // The corner moves only a window never placed; a place the user chose stays where it is.
    @Test fun aNewCornerMovesOnlyAWindowNeverPlaced() {
        val portrait = FloatingWindowGeometry(1080, 1971, 252)
        val ratio = StreamPreviewWindowPlacement.DEFAULT_ASPECT_RATIO
        val neverPlaced = FloatingWindowPlacement(null)
        val over = neverPlaced.bounds(portrait, ratio, 42, FloatingWindowCorner.BOTTOM_START)
        val usual = neverPlaced.bounds(portrait, ratio, 42, StreamPreviewWindowPlacement.CORNER)
        assertEquals(1971 - 42, over.y + over.height)
        assertEquals(42, usual.y)

        val chosen = FloatingWindowPlacement(FloatingWindowPlace(x = 100, y = 900, width = 500, areaWidth = 1080, areaHeight = 1971))
        assertEquals(chosen.bounds(portrait, ratio, 42, FloatingWindowCorner.BOTTOM_START), chosen.bounds(portrait, ratio, 42, StreamPreviewWindowPlacement.CORNER))
    }

    @Test fun theWindowHasItsOwnSettings() {
        val keys = with(AppSettings.Key) {
            setOf(STREAM_PREVIEW_WINDOW_X, STREAM_PREVIEW_WINDOW_Y, STREAM_PREVIEW_WINDOW_WIDTH, STREAM_PREVIEW_WINDOW_AREA_WIDTH, STREAM_PREVIEW_WINDOW_AREA_HEIGHT)
                .map { it.name }.toSet()
        }
        assertEquals(5, keys.size); assertTrue(keys.none { it.startsWith("USB_GRABBER") })
        assertEquals(-1, AppSettings.Data().streamPreviewWindowWidth)
    }

    @Test fun theWindowHasItsOwnPlaceAndTitle() {
        val data = AppSettings.Data()
        assertEquals(
            listOf(-1, -1, -1, -1, -1),
            with(data) { listOf(streamPreviewWindowX, streamPreviewWindowY, streamPreviewWindowWidth, streamPreviewWindowAreaWidth, streamPreviewWindowAreaHeight) }
        )
        assertEquals("StreamPreviewWindow", StreamPreviewWindowPlacement.WINDOW_TITLE)
    }

    // The place is saved with the area it was left in, and read back whole.
    @Test fun thePlaceIsSavedWithItsArea() {
        val place = FloatingWindowPlace(x = 161, y = 245, width = 510, areaWidth = 1080, areaHeight = 1971)
        val saved = StreamPreviewWindowPlacement.withPlace(AppSettings.Data(), place)
        assertEquals(listOf(161, 245, 510, 1080, 1971), with(saved) {
            listOf(streamPreviewWindowX, streamPreviewWindowY, streamPreviewWindowWidth, streamPreviewWindowAreaWidth, streamPreviewWindowAreaHeight)
        })
        assertEquals(place, StreamPreviewWindowPlacement.savedPlace(saved))
        assertEquals(AppSettings.Data().usbGrabberWindowWidth, saved.usbGrabberWindowWidth)
    }

    // Saved as X, Y and WIDTH without the area (a 1.12.0 (42) test build): the window opens as never placed.
    @Test fun aPlaceWithoutItsAreaIsNoPlace() {
        assertNull(StreamPreviewWindowPlacement.savedPlace(AppSettings.Data()))
        assertNull(StreamPreviewWindowPlacement.savedPlace(AppSettings.Data(streamPreviewWindowX = 161, streamPreviewWindowY = 245, streamPreviewWindowWidth = 510)))
        assertNull(StreamPreviewWindowPlacement.savedPlace(AppSettings.Data(streamPreviewWindowAreaWidth = 1080, streamPreviewWindowAreaHeight = 1971)))
    }

    @Test fun aWindowOpensOnlyForAnOpenPreviewThatTheFullScreenDoesNotShow() {
        open.forEach { assertTrue(StreamPreviewWindowRules.opens(ui(it), fullScreen = false), "$it") }
        open.forEach { assertFalse(StreamPreviewWindowRules.opens(ui(it), fullScreen = true), "$it") }
        assertFalse(StreamPreviewWindowRules.opens(null, fullScreen = false))
        assertFalse(StreamPreviewWindowRules.opens(closedWithMessage, fullScreen = false))
    }

    // Closed for any reason, Exit and a session's end included, the controller's preview becomes null: StreamPreviewControllerTest.
    @Test fun theWindowGoesWithThePreviewAndWhenTheFullScreenTakesOver() {
        open.forEach { assertTrue(StreamPreviewWindowRules.stays(ui(it), fullScreen = false), "$it") }
        assertFalse(StreamPreviewWindowRules.stays(null, fullScreen = false))
        (open.map(::ui) + closedWithMessage).forEach { assertFalse(StreamPreviewWindowRules.stays(it, fullScreen = true), "$it") }
    }

    @Test fun aCloseMessageKeepsTheWindowAndItsServiceForItsTime() {
        assertTrue(StreamPreviewWindowRules.stays(closedWithMessage, fullScreen = false))
        assertFalse(StreamPreviewWindowRules.serviceEnds(closedWithMessage, windowShown = true))
        assertTrue(StreamPreviewWindowRules.serviceEnds(closedWithMessage, windowShown = false))
    }

    // The sound button changes 3 s after the picture starts (no audio) or when audio arrives: the hidden controls stay hidden.
    @Test fun theSoundButtonAloneDoesNotBringTheControlsBack() {
        val playing = PreviewLook.of(ui(PreviewPhase.Playing(0)))
        assertEquals(SoundButton.UNAVAILABLE, playing.sound)
        SoundButton.entries.forEach { assertFalse(StreamPreviewWindowRules.controlsComeBack(playing, playing.copy(sound = it)), "$it") }
        assertTrue(StreamPreviewWindowRules.controlsComeBack(null, playing))
        assertTrue(StreamPreviewWindowRules.controlsComeBack(playing, PreviewLook.of(ui(PreviewPhase.Reconnecting(1, 1_000)))))
        assertTrue(StreamPreviewWindowRules.controlsComeBack(playing, PreviewLook.of(closedWithMessage)))
    }

    // m6: the last frame of a preview that stopped or reconnects before the window opened was drawn to another surface, and a playing look
    // reaches the window before its surface has a frame.
    @Test fun theCoverLiftsOnlyOnceAFrameWasDrawnToTheWindowsOwnSurface() {
        val reconnecting = PreviewLook.of(ui(PreviewPhase.Reconnecting(1, 1_000)))
        val stopped = PreviewLook.of(ui(PreviewPhase.Stopped(null, 0)))
        val playing = PreviewLook.of(ui(PreviewPhase.Playing(0)))
        assertTrue(reconnecting.picture && stopped.picture)

        listOf(playing, reconnecting, stopped).forEach { look ->
            assertTrue(StreamPreviewWindowRules.covered(look, drawn = false, surfaceFailed = false), "$look")
            assertFalse(StreamPreviewWindowRules.covered(look, drawn = true, surfaceFailed = false), "$look")
            assertTrue(StreamPreviewWindowRules.covered(look, drawn = true, surfaceFailed = true), "$look")
        }
        assertTrue(StreamPreviewWindowRules.covered(PreviewLook.of(closedWithMessage), drawn = true, surfaceFailed = false))
        assertTrue(StreamPreviewWindowRules.covered(PreviewLook.of(ui(PreviewPhase.Connecting(0)).copy(hadFrame = false)), drawn = true, surfaceFailed = false))
    }

    // m8: "Full screen" in the window. The window stays until a surface that is neither the window's nor attached before the tap shows up.
    @Test fun aWindowThatAskedForTheFullScreenStaysUntilTheFullScreenHasASurface() {
        (open.map(::ui) + closedWithMessage).forEach { assertTrue(StreamPreviewWindowRules.stays(it, fullScreen = true, expanding = true), "$it") }
        assertFalse(StreamPreviewWindowRules.stays(null, fullScreen = true, expanding = true))

        val window = Surface(SurfaceTexture(0))
        val earlier = Surface(SurfaceTexture(0))
        val fullScreen = Surface(SurfaceTexture(0))
        val windowAgain = Surface(SurfaceTexture(0))
        assertFalse(StreamPreviewWindowRules.fullScreenAttached(setOf(window, earlier), setOf(window, earlier), window))
        assertFalse(StreamPreviewWindowRules.fullScreenAttached(setOf(window), emptySet(), null))
        assertFalse(StreamPreviewWindowRules.fullScreenAttached(setOf(window), setOf(windowAgain), windowAgain))
        assertTrue(StreamPreviewWindowRules.fullScreenAttached(setOf(window), setOf(window, fullScreen), window))
        assertTrue(StreamPreviewWindowRules.fullScreenAttached(setOf(window), setOf(fullScreen), null))
    }

    // The grabber's full screen takes over: without a window to go on in, the preview closes instead of playing with no host.
    @Test fun aPreviewThatLosesItsFullScreenGoesOnOnlyInAWindow() {
        open.forEach {
            assertTrue(StreamPreviewWindowRules.keepsPlayingAfterFullScreen(ui(it), windowPossible = true), "$it")
            assertFalse(StreamPreviewWindowRules.keepsPlayingAfterFullScreen(ui(it), windowPossible = false), "$it")
        }
        assertFalse(StreamPreviewWindowRules.keepsPlayingAfterFullScreen(closedWithMessage, windowPossible = true))
        assertFalse(StreamPreviewWindowRules.keepsPlayingAfterFullScreen(null, windowPossible = true))
    }

    @Test fun theServiceEndsWithThePreviewWhateverTheWindow() {
        assertTrue(StreamPreviewWindowRules.serviceEnds(null, windowShown = true))
        assertTrue(StreamPreviewWindowRules.serviceEnds(null, windowShown = false))
        open.forEach {
            assertFalse(StreamPreviewWindowRules.serviceEnds(ui(it), windowShown = true), "$it")
            assertFalse(StreamPreviewWindowRules.serviceEnds(ui(it), windowShown = false), "$it")
        }
    }
}
