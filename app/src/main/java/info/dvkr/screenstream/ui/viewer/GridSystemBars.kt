package info.dvkr.screenstream.ui.viewer

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import info.dvkr.screenstream.viewer.grid.GridPages

/** Spec 10.3: the grid of a phone in landscape over the whole screen, without the system bars and without the grid's bar. */
internal object GridFullScreen {
    /**
     * A phone (under [GridPages.TABLET_MIN_DP]) in landscape, the app alone on the screen. A tablet keeps the grid's bar: landscape is its
     * usual place. In split screen or a free-form window ([multiWindow]) the orientation is the window's shape, no turn of the phone.
     */
    fun of(smallestWidthDp: Int, landscape: Boolean, multiWindow: Boolean): Boolean =
        landscape && !multiWindow && smallestWidthDp < GridPages.TABLET_MIN_DP

    /**
     * The grid hides the system bars while it is [fullScreen] and no screen of the app covers it. An [enlarged] tile's full screen hides them
     * itself (spec 10.4), as the single preview's does.
     */
    fun hidesBars(fullScreen: Boolean, covered: Boolean, enlarged: Boolean): Boolean = fullScreen && !covered && !enlarged
}

/**
 * The system bars over the grid: hidden while [hidden], a swipe from the edge showing them for a moment, and shown again when that ends,
 * unless a full screen of the app takes the window over ([fullScreenTakesOver], as of the frame [hidden] ends in): it hides them and gives
 * them back itself. Shown also when the activity is recreated: a window kept through a resize keeps what it was told last, and the new
 * composition hides them again only while the grid is still full screen.
 */
@Composable
internal fun GridSystemBars(hidden: Boolean, fullScreenTakesOver: Boolean) {
    val activity = LocalActivity.current ?: return
    val takesOver = rememberUpdatedState(fullScreenTakesOver)
    DisposableEffect(activity, hidden) {
        if (!hidden) return@DisposableEffect onDispose { }
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            if (!takesOver.value) {
                bars.show(WindowInsetsCompat.Type.systemBars())
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            }
        }
    }
}
