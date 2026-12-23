package info.dvkr.screenstream.common.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The floating window's drag, resize and rotation rules: the picture's shape kept, never smaller than the minimum,
 * never larger than the screen, never off it.
 */
class FloatingWindowGeometryTest {

    private val fourByThree = 4F / 3F

    // A portrait phone's usable area and the same phone turned; 200 px is the minimum shorter side throughout.
    private val portrait = FloatingWindowGeometry(areaWidth = 1080, areaHeight = 2200, minShortSide = 200)
    private val landscape = FloatingWindowGeometry(areaWidth = 2200, areaHeight = 1000, minShortSide = 200)

    @Test
    fun aWindowKeepsThePicturesShape() {
        assertEquals(FloatingWindowBounds(0, 0, 600, 450), portrait.place(0, 0, 600F, fourByThree))
    }

    @Test
    fun aWindowIsNeverSmallerThanTheMinimumShorterSide() {
        // A wide picture: the height is the shorter side.
        assertEquals(FloatingWindowBounds(0, 0, 267, 200), portrait.place(0, 0, 100F, fourByThree))
        // A tall picture: the width is.
        assertEquals(FloatingWindowBounds(0, 0, 200, 400), portrait.place(0, 0, 50F, 0.5F))
    }

    @Test
    fun aWindowIsNeverLargerThanTheArea() {
        // Portrait: the width runs out first.
        assertEquals(FloatingWindowBounds(0, 0, 1080, 810), portrait.place(0, 0, 5000F, fourByThree))
        // Landscape: the height does.
        assertEquals(FloatingWindowBounds(0, 0, 1333, 1000), landscape.place(0, 0, 5000F, fourByThree))
    }

    @Test
    fun anAreaTooSmallForTheMinimumWins() {
        val tiny = FloatingWindowGeometry(areaWidth = 150, areaHeight = 100, minShortSide = 200)
        assertEquals(FloatingWindowBounds(0, 0, 133, 100), tiny.place(0, 0, 50F, fourByThree))
    }

    @Test
    fun aPictureWithoutAUsableShapeIsTakenAsFourByThree() {
        assertEquals(FloatingWindowBounds(0, 0, 600, 450), portrait.place(0, 0, 600F, 0F))
        assertEquals(FloatingWindowBounds(0, 0, 600, 450), portrait.place(0, 0, 600F, Float.NaN))
    }

    @Test
    fun aWindowStaysOnScreen() {
        assertEquals(FloatingWindowBounds(480, 1750, 600, 450), portrait.place(1000, 2000, 600F, fourByThree))
        assertEquals(FloatingWindowBounds(0, 0, 600, 450), portrait.place(-50, -10, 600F, fourByThree))
    }

    @Test
    fun aDragMovesTheWindowAndKeepsItOnScreen() {
        val window = FloatingWindowBounds(100, 100, 600, 450)
        assertEquals(FloatingWindowBounds(300, 900, 600, 450), portrait.moveTo(window, 300, 900))
        assertEquals(FloatingWindowBounds(480, 0, 600, 450), portrait.moveTo(window, 900, -5))
    }

    @Test
    fun theCornerHandleResizesAlongTheDiagonal() {
        val window = FloatingWindowBounds(100, 100, 600, 450)
        // Along the diagonal: 10 % larger, the top-start corner where it was.
        assertEquals(FloatingWindowBounds(100, 100, 660, 495), portrait.resizeFromCorner(window, 60F, 45F, fourByThree))
        // Back along it: 10 % smaller.
        assertEquals(FloatingWindowBounds(100, 100, 540, 405), portrait.resizeFromCorner(window, -60F, -45F, fourByThree))
    }

    @Test
    fun theCornerHandleResizesWithADragAlongOneAxisToo() {
        val window = FloatingWindowBounds(100, 100, 600, 450)
        assertEquals(FloatingWindowBounds(100, 100, 664, 498), portrait.resizeFromCorner(window, 100F, 0F, fourByThree))
        assertEquals(FloatingWindowBounds(100, 100, 648, 486), portrait.resizeFromCorner(window, 0F, 100F, fourByThree))
    }

    @Test
    fun aWindowAgainstTheEdgeGrowsAwayFromIt() {
        // The handle cannot be dragged further right: the window grows down and is pushed left to stay on screen.
        val window = FloatingWindowBounds(480, 100, 600, 450)
        assertEquals(FloatingWindowBounds(432, 100, 648, 486), portrait.resizeFromCorner(window, 0F, 100F, fourByThree))
    }

    @Test
    fun theCornerHandleRespectsTheLimits() {
        val window = FloatingWindowBounds(100, 100, 600, 450)
        assertEquals(FloatingWindowBounds(100, 100, 267, 200), portrait.resizeFromCorner(window, -2000F, -2000F, fourByThree))
        assertEquals(FloatingWindowBounds(0, 100, 1080, 810), portrait.resizeFromCorner(window, 3000F, 3000F, fourByThree))
    }

    @Test
    fun aPinchScalesAroundTheCentre() {
        val window = FloatingWindowBounds(100, 100, 600, 450)
        assertEquals(FloatingWindowBounds(220, 190, 360, 270), portrait.scale(window, 0.6F, fourByThree))
        // Too large: as large as the area allows, still on screen.
        assertEquals(FloatingWindowBounds(0, 0, 1080, 810), portrait.scale(window, 2F, fourByThree))
    }

    @Test
    fun aFirstWindowOpensInTheTopEndCorner() {
        // 60 % of the shorter side wide, the margin off the top and the end edge.
        assertEquals(FloatingWindowBounds(392, 40, 648, 486), portrait.initial(fourByThree, margin = 40))
        assertEquals(FloatingWindowBounds(1560, 40, 600, 450), landscape.initial(fourByThree, margin = 40))
    }

    @Test
    fun aFirstWindowOpensInTheChosenCorner() {
        val topEnd = FloatingWindowBounds(1080 - 648 - 40, 40, 648, 486)
        assertEquals(topEnd, portrait.initial(fourByThree, 40))
        assertEquals(topEnd, portrait.initial(fourByThree, 40, FloatingWindowCorner.TOP_END))
        assertEquals(FloatingWindowBounds(40, 40, 648, 486), portrait.initial(fourByThree, 40, FloatingWindowCorner.TOP_START))
    }

    @Test
    fun aWindowKeepsItsPlaceWhenTheScreenTurns() {
        // Near the top-end corner in portrait, near it in landscape: the same share of the room around it.
        val nearTopEnd = FloatingWindowBounds(392, 40, 648, 486)
        assertEquals(FloatingWindowBounds(1408, 12, 648, 486), landscape.fromArea(portrait, nearTopEnd, fourByThree))
        // Against the bottom-start corner stays against it.
        val bottomStart = FloatingWindowBounds(0, 514, 648, 486)
        assertEquals(FloatingWindowBounds(0, 1714, 648, 486), portrait.fromArea(landscape, bottomStart, fourByThree))
    }

    @Test
    fun aWindowTooLargeForTheTurnedScreenShrinks() {
        // As high as the landscape area: in portrait the width runs out, and with no room left before it is centred.
        val full = FloatingWindowBounds(0, 0, 1333, 1000)
        assertEquals(FloatingWindowBounds(0, 695, 1080, 810), portrait.fromArea(landscape, full, fourByThree))
    }

    // A Cat S62 Pro in landscape: 96 dp minimum shorter side, 16 dp margin.
    private val s62Landscape = FloatingWindowGeometry(areaWidth = 2034, areaHeight = 1017, minShortSide = 252)

    @Test
    fun aFirstWindowOpensInTheBottomStartCornerAtMostAQuarterWide() =
        assertEquals(FloatingWindowBounds(42, 593, 509, 382), s62Landscape.initial(4F / 3F, 42, FloatingWindowCorner.BOTTOM_START))

    @Test
    fun aTallPictureOpensAtMostHalfTheAreaHigh() {
        val b = s62Landscape.initial(9F / 16F, 42, FloatingWindowCorner.BOTTOM_START)
        assertEquals(42, b.x)
        assertEquals(1017 - 42, b.y + b.height)
        assertTrue(b.height <= 1017 / 2 + 1, "$b")
    }

    @Test
    fun theBottomStartWindowStaysInsideASmallArea() {
        val b = FloatingWindowGeometry(800, 360, 252).initial(4F / 3F, 42, FloatingWindowCorner.BOTTOM_START)
        assertTrue(b.x >= 0 && b.y >= 0 && b.x + b.width <= 800 && b.y + b.height <= 360, "$b")
    }

    @Test
    fun aBottomStartWindowOfNoKnownShapeOpensInTheDefaultShape() {
        val default = s62Landscape.initial(FloatingWindowGeometry.DEFAULT_ASPECT_RATIO, 42, FloatingWindowCorner.BOTTOM_START)
        listOf(Float.NaN, 0F, -1F, Float.POSITIVE_INFINITY).forEach {
            assertEquals(default, s62Landscape.initial(it, 42, FloatingWindowCorner.BOTTOM_START), "$it")
        }
    }
}
