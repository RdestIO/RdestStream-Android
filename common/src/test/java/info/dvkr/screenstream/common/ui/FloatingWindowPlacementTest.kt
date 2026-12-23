package info.dvkr.screenstream.common.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The floating windows' place on a Cat S62 Pro: 1080 x 2160, 2.625 px per dp, a 63 px status bar and a 126 px navigation bar. The calls
 * come in the order the stream window made them on that phone. Its two areas, portrait 1080 x 1971 and landscape 2034 x 1017, are the
 * ones that reproduce every window frame measured there before this placement.
 */
class FloatingWindowPlacementTest {

    private val minShortSide = 252 // 96 dp
    private val margin = 42 // 16 dp
    private val statusBar = 63
    private val portrait = FloatingWindowGeometry(areaWidth = 1080, areaHeight = 1971, minShortSide = minShortSide)
    private val landscape = FloatingWindowGeometry(areaWidth = 2034, areaHeight = 1017, minShortSide = minShortSide)

    // Where the window was left on the phone, [161,308][671,1328]; the stored keys were X=161, Y=245, WIDTH=510.
    private val left = FloatingWindowPlace(x = 161, y = 245, width = 510, areaWidth = 1080, areaHeight = 1971)

    private fun FloatingWindowPlacement.boundsIn(geometry: FloatingWindowGeometry, aspectRatio: Float) =
        bounds(geometry, aspectRatio, margin, FloatingWindowCorner.TOP_START)

    // A portrait frame as dumpsys prints it: left, top, right, bottom on the screen.
    private fun frame(bounds: FloatingWindowBounds) =
        listOf(bounds.x, statusBar + bounds.y, bounds.x + bounds.width, statusBar + bounds.y + bounds.height)

    // RTSP: "Window" on the landscape full screen while the phone streams its own screen, so the picture is 2:1 until the phone is back
    // in portrait, and 1:2 after. The phone showed [60,615][570,1635] before this placement.
    @Test
    fun theWindowOpenedOverTheLandscapeFullScreenEndsWhereItWasLeft() {
        val placement = FloatingWindowPlacement(left)
        placement.boundsIn(landscape, 16F / 9F) // Built, 16:9 until the picture is known
        placement.boundsIn(landscape, 2F) // The picture's shape, before addView
        placement.boundsIn(portrait, 2F) // The app went to the back and the screen turned
        assertEquals(listOf(161, 308, 671, 1328), frame(placement.boundsIn(portrait, 0.5F))) // The picture turned too
    }

    // WebRTC: the picture was 1:2 from the start, taller than the landscape area allows at that width. The phone showed [60,540][569,1558].
    @Test
    fun aPictureTheLandscapeAreaSqueezesNeitherMovesNorShrinksTheWindow() {
        val placement = FloatingWindowPlacement(left)
        placement.boundsIn(landscape, 16F / 9F)
        placement.boundsIn(landscape, 0.5F)
        assertEquals(listOf(161, 308, 671, 1328), frame(placement.boundsIn(portrait, 0.5F)))
    }

    // Never moved: 16 dp off the top-start corner, 60 % of the shorter side wide, in the area it ends up in. The phone's first window,
    // opened as in the RTSP case: [14,161][624,1381].
    @Test
    fun aWindowNeverMovedSitsInItsCornerOfTheAreaItEndsUpIn() {
        val placement = FloatingWindowPlacement(null)
        placement.boundsIn(landscape, 16F / 9F)
        placement.boundsIn(landscape, 2F)
        placement.boundsIn(portrait, 2F)
        assertEquals(listOf(42, 105, 690, 1401), frame(placement.boundsIn(portrait, 0.5F)))
    }

    @Test
    fun inTheAreaItWasLeftInTheWindowOpensAtItsPlaceAndWidth() {
        val placement = FloatingWindowPlacement(left)
        assertEquals(FloatingWindowBounds(161, 245, 510, 287), placement.boundsIn(portrait, 16F / 9F))
        assertEquals(FloatingWindowBounds(161, 245, 510, 1020), placement.boundsIn(portrait, 0.5F))
    }

    // The grabber window's rule for a turned screen (FloatingWindowGeometry.fromArea), from the place itself; turned back, the place.
    @Test
    fun inTheOtherAreaTheWindowSitsAtTheSameShareOfTheRoomAndComesBackWhenTheScreenTurnsBack() {
        val placement = FloatingWindowPlacement(left)
        assertEquals(landscape.fromArea(portrait, portrait.place(161, 245, 510F, 2F), 2F), placement.boundsIn(landscape, 2F))
        assertEquals(FloatingWindowBounds(161, 245, 510, 255), placement.boundsIn(portrait, 2F))
    }

    // The grabber's window: TOP_END, 4:3 until its picture (16:9 here) is known. A place saved before 1.12.0 has no area (-1, -1).

    private val fourByThree = FloatingWindowGeometry.DEFAULT_ASPECT_RATIO
    private val sixteenByNine = 16F / 9F

    private fun FloatingWindowPlacement.grabberBoundsIn(geometry: FloatingWindowGeometry, aspectRatio: Float) =
        bounds(geometry, aspectRatio, margin, FloatingWindowCorner.TOP_END)

    // Left in portrait at [400,963][1000,1301]. "Window" on the grabber's landscape full screen builds the window there, and the screen
    // turns back once the app is at the back.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaIsWhereItWasLeftOnceTheScreenTurnsBack() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 400, y = 900, width = 600, areaWidth = -1, areaHeight = -1))
        placement.grabberBoundsIn(landscape, fourByThree) // Built
        placement.grabberBoundsIn(landscape, sixteenByNine) // The picture's shape
        assertEquals(listOf(400, 963, 1000, 1301), frame(placement.grabberBoundsIn(portrait, sixteenByNine)))
    }

    @Test
    fun aGrabberPlaceSavedWithoutItsAreaIsWhereItWasLeftAlsoWhenThePictureComesAfterTheTurn() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 400, y = 900, width = 600, areaWidth = -1, areaHeight = -1))
        placement.grabberBoundsIn(landscape, fourByThree)
        placement.grabberBoundsIn(portrait, fourByThree)
        assertEquals(listOf(400, 963, 1000, 1301), frame(placement.grabberBoundsIn(portrait, sixteenByNine)))
    }

    // Saved in landscape and opened there: at its coordinates, as before 1.12.0, also after a taller picture pushed it up for a while.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaStaysAtItsCoordinatesInALandscapeArea() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 400, y = 679, width = 600, areaWidth = -1, areaHeight = -1))
        assertEquals(FloatingWindowBounds(400, 567, 600, 450), placement.grabberBoundsIn(landscape, fourByThree))
        assertEquals(FloatingWindowBounds(400, 679, 600, 338), placement.grabberBoundsIn(landscape, sixteenByNine))
    }

    // Once seen in portrait it is a place left there: a turn moves it as for any place, and turning back brings it back.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaTurnsFromThePortraitArea() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 400, y = 900, width = 600, areaWidth = -1, areaHeight = -1))
        val there = FloatingWindowBounds(400, 900, 600, 338)
        assertEquals(there, placement.grabberBoundsIn(portrait, sixteenByNine))
        assertEquals(landscape.fromArea(portrait, there, sixteenByNine), placement.grabberBoundsIn(landscape, sixteenByNine))
        assertEquals(there, placement.grabberBoundsIn(portrait, sixteenByNine))
    }

    @Test
    fun aGrabberPlaceSavedWithItsAreaIsWhereItWasLeftOnceTheScreenTurnsBack() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 400, y = 900, width = 600, areaWidth = 1080, areaHeight = 1971))
        placement.grabberBoundsIn(landscape, fourByThree)
        placement.grabberBoundsIn(landscape, sixteenByNine)
        assertEquals(listOf(400, 963, 1000, 1301), frame(placement.grabberBoundsIn(portrait, sixteenByNine)))
    }

    // Saved over a landscape app: 1800 px across cannot be a place in the 1080 px portrait area. It keeps its landscape spot through a
    // portrait screen, as before 1.12.0.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaThatCannotBePortraitKeepsItsLandscapeSpotThroughAPortraitScreen() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 1200, y = 500, width = 600, areaWidth = -1, areaHeight = -1))
        assertEquals(FloatingWindowBounds(1200, 500, 600, 450), placement.grabberBoundsIn(landscape, fourByThree))
        val inLandscape = landscape.place(1200, 500, 600F, fourByThree)
        assertEquals(portrait.fromArea(landscape, inLandscape, fourByThree), placement.grabberBoundsIn(portrait, fourByThree))
        assertEquals(FloatingWindowBounds(1200, 500, 600, 450), placement.grabberBoundsIn(landscape, fourByThree))
    }

    // The same place opened in portrait first, from the Stream tab: clamped to the portrait edge, and at its spot once landscape.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaThatCannotBePortraitTakesItsSpotInTheFirstLandscapeArea() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 1200, y = 500, width = 600, areaWidth = -1, areaHeight = -1))
        assertEquals(FloatingWindowBounds(480, 500, 600, 450), placement.grabberBoundsIn(portrait, fourByThree))
        assertEquals(FloatingWindowBounds(1200, 500, 600, 450), placement.grabberBoundsIn(landscape, fourByThree))
        assertEquals(portrait.fromArea(landscape, FloatingWindowBounds(1200, 500, 600, 450), fourByThree), placement.grabberBoundsIn(portrait, fourByThree))
    }

    // A place that fits the portrait width cannot be told apart: seen in portrait, it is taken as a portrait place, and a turn moves it.
    @Test
    fun aGrabberPlaceSavedWithoutItsAreaThatFitsThePortraitWidthIsTakenAsPortrait() {
        val placement = FloatingWindowPlacement(FloatingWindowPlace(x = 300, y = 500, width = 600, areaWidth = -1, areaHeight = -1))
        assertEquals(FloatingWindowBounds(300, 500, 600, 450), placement.grabberBoundsIn(landscape, fourByThree))
        assertEquals(FloatingWindowBounds(300, 500, 600, 450), placement.grabberBoundsIn(portrait, fourByThree))
        assertEquals(landscape.fromArea(portrait, FloatingWindowBounds(300, 500, 600, 450), fourByThree), placement.grabberBoundsIn(landscape, fourByThree))
    }

    // 16 dp off the top-end corner, 60 % of the shorter side wide.
    @Test
    fun aGrabberWindowNeverMovedSitsInTheTopEndCornerOfTheAreaItEndsUpIn() {
        val placement = FloatingWindowPlacement(null)
        assertEquals(FloatingWindowBounds(2034 - 610 - 42, 42, 610, 458), placement.grabberBoundsIn(landscape, fourByThree))
        placement.grabberBoundsIn(landscape, sixteenByNine)
        assertEquals(FloatingWindowBounds(1080 - 648 - 42, 42, 648, 365), placement.grabberBoundsIn(portrait, sixteenByNine))
    }

    @Test
    fun aMoveInTheOtherAreaIsThePlaceFromThenOn() {
        val placement = FloatingWindowPlacement(left)
        placement.boundsIn(landscape, 2F)
        val moved = FloatingWindowBounds(1200, 600, 600, 300)
        assertEquals(FloatingWindowPlace(1200, 600, 600, 2034, 1017), placement.placed(landscape, moved))
        assertEquals(moved, placement.boundsIn(landscape, 2F))
        assertEquals(portrait.fromArea(landscape, moved, 2F), placement.boundsIn(portrait, 2F))
    }

    @Test
    fun aWindowNeverPlacedOverTheFullScreenOpensInTheBottomStartCorner() =
        assertEquals(FloatingWindowBounds(42, 593, 509, 382), FloatingWindowPlacement(null).bounds(landscape, 4F / 3F, margin, FloatingWindowCorner.BOTTOM_START))

    @Test
    fun aPlaceTheUserChoseIsKeptWhateverTheCorner() {
        val placed = FloatingWindowPlace(x = 800, y = 300, width = 500, areaWidth = 2034, areaHeight = 1017)
        val kept = FloatingWindowBounds(800, 300, 500, 375)
        assertEquals(kept, FloatingWindowPlacement(placed).bounds(landscape, 4F / 3F, margin, FloatingWindowCorner.TOP_START))
        assertEquals(kept, FloatingWindowPlacement(placed).bounds(landscape, 4F / 3F, margin, FloatingWindowCorner.BOTTOM_START))
    }
}
