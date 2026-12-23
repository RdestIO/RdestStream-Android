package info.dvkr.screenstream.ui.viewer

import info.dvkr.screenstream.viewer.SoundButton
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Where a tap on a tile goes (`GridTileView` routes every touch through [TileTaps]): the sound control's 48 dp box at the top end takes
 * its taps in every state, so a tap on a grey speaker never reaches the tile, where it would open the single preview and drop the page's
 * connections.
 */
class TileTapsTest {

    private val sounds: List<SoundButton?> = listOf(null, SoundButton.UNAVAILABLE, SoundButton.ABSENT, SoundButton.MUTED, SoundButton.ON)

    // The reviewed sequence: a playing tile of a silent stream (or before its audio arrives), a tap on its speaker.
    @Test fun aTapOnAGreySpeakerDoesNothing() {
        assertEquals(TileTap.NOTHING, TileTaps.of(xDp = 340F, yDp = 20F, widthDp = 365F, rtl = false, sound = SoundButton.UNAVAILABLE, tappable = true))
        assertEquals(TileTap.SOUND, TileTaps.of(xDp = 340F, yDp = 20F, widthDp = 365F, rtl = false, sound = SoundButton.MUTED, tappable = true))
        assertEquals(TileTap.TILE, TileTaps.of(xDp = 180F, yDp = 80F, widthDp = 365F, rtl = false, sound = SoundButton.UNAVAILABLE, tappable = true))
    }

    @Test fun theSoundBoxNeverLetsATapThroughToTheTile() {
        var checked = 0
        listOf(160F, 260F, 365F).forEach { width ->
            listOf(false, true).forEach { rtl ->
                sounds.forEach { sound ->
                    listOf(false, true).forEach { tappable ->
                        var x = 0F
                        while (x < width) {
                            var y = 0F
                            while (y < 120F) {
                                val tap = TileTaps.of(x, y, width, rtl, sound, tappable)
                                val inBox = sound != null && y < TileTaps.SOUND_BOX_DP && if (rtl) x < TileTaps.SOUND_BOX_DP else x >= width - TileTaps.SOUND_BOX_DP
                                val expected = when {
                                    inBox -> if (sound!!.enabled) TileTap.SOUND else TileTap.NOTHING
                                    tappable -> TileTap.TILE
                                    else -> TileTap.NOTHING
                                }
                                assertEquals(expected, tap, "$width $rtl $sound $tappable at $x,$y")
                                if (inBox) assertTrue(tap != TileTap.TILE)
                                checked++
                                y += 4F
                            }
                            x += 4F
                        }
                    }
                }
            }
        }
        assertTrue(checked > 10_000, "$checked")
    }

    @Test fun theBoxIsTheTopEndSquareOf48dp() {
        assertEquals(TileTap.SOUND, TileTaps.of(xDp = 365F - 48F, yDp = 0F, widthDp = 365F, rtl = false, sound = SoundButton.ON, tappable = false))
        assertEquals(TileTap.TILE, TileTaps.of(xDp = 365F - 48.5F, yDp = 0F, widthDp = 365F, rtl = false, sound = SoundButton.ON, tappable = true))
        assertEquals(TileTap.TILE, TileTaps.of(xDp = 360F, yDp = 48F, widthDp = 365F, rtl = false, sound = SoundButton.ON, tappable = true))
        assertEquals(TileTap.SOUND, TileTaps.of(xDp = 10F, yDp = 10F, widthDp = 365F, rtl = true, sound = SoundButton.ON, tappable = true))
    }
}
