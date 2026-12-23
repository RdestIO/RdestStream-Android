package info.dvkr.screenstream.ui.preview

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import info.dvkr.screenstream.common.findActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The activity's requested orientation from before a full screen, to restore on its way out. */
internal interface FullScreenOrientation {
    var orientationBeforeFullScreen: Int?
}

/** The activity window's state a full screen changes; [FullScreens] is the only one to change it. Main thread. */
internal interface FullScreenActivity {
    var requestedOrientation: Int

    /** System bars hidden (a swipe from the edge shows them for a moment), screen kept on. */
    fun hideBarsAndKeepScreenOn()

    fun showBarsAndLetScreenOff()
}

/**
 * The one full screen over the app: the grabber's or the stream preview's, never both. One that opens while the other is open replaces
 * it: the other is told to leave, and the window stays as it is, to go back to the orientation from before the first. Only the open
 * one gives the window back when it closes, once. A recreation drops what the old composition gave and keeps the open one's restore
 * pending: the relaunched activity opens it again, another one takes its place, or [settle] gives the window back. Main thread.
 */
internal class FullScreens {
    private var open: FullScreenOrientation? = null
    private var leaveOpen: (() -> Unit)? = null
    private var reopening: FullScreenOrientation? = null // Open when its activity was recreated, until the new one settles

    private val mutableAnyOpen = MutableStateFlow(false)

    /** One is open, or was open when its activity was recreated and the new one has not settled yet. */
    val anyOpen: StateFlow<Boolean> = mutableAnyOpen.asStateFlow()

    private fun updateAnyOpen() {
        mutableAnyOpen.value = open != null || reopening != null
    }

    /** [orientation]'s full screen opens on [activity]; [leaveForAnother] closes it if another one opens later. */
    fun open(orientation: FullScreenOrientation, activity: FullScreenActivity, leaveForAnother: () -> Unit) {
        val replaced = open?.takeIf { it !== orientation }
        val leaveReplaced = if (replaced != null) leaveOpen else null
        // Open before the recreation and not open again: this one takes its place, without telling a composition that is gone.
        val leftBehind = reopening?.takeIf { it !== orientation }
        reopening = null
        (replaced ?: leftBehind)?.let { other ->
            other.orientationBeforeFullScreen?.let { orientation.orientationBeforeFullScreen = it }
            other.orientationBeforeFullScreen = null
        }
        if (orientation.orientationBeforeFullScreen == null) orientation.orientationBeforeFullScreen = activity.requestedOrientation
        open = orientation
        leaveOpen = leaveForAnother
        updateAnyOpen()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity.hideBarsAndKeepScreenOn()
        leaveReplaced?.invoke()
    }

    /** [orientation]'s full screen closes. One that another replaced has nothing left to give back. */
    fun close(orientation: FullScreenOrientation, activity: FullScreenActivity) {
        if (open !== orientation) return
        open = null
        leaveOpen = null
        updateAnyOpen()
        giveBack(orientation, activity)
    }

    /** The activity is recreated under [orientation]'s full screen: it keeps the orientation to go back to, and its restore is pending. */
    fun recreated(orientation: FullScreenOrientation) {
        if (open !== orientation) return
        open = null
        leaveOpen = null
        reopening = orientation
        updateAnyOpen()
    }

    /**
     * The activity's first composition is done, both hosts included. A full screen open before a recreation that did not open again
     * gives the window back now. With none open, a landscape left by a process that ended under a full screen, with nothing in memory to
     * go back to, makes way for the activity's own orientation.
     */
    fun settle(activity: FullScreenActivity) {
        val leftBehind = reopening
        reopening = null
        updateAnyOpen()
        if (open != null) return
        if (leftBehind != null) return giveBack(leftBehind, activity)
        if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) return
        activity.showBarsAndLetScreenOff()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun giveBack(orientation: FullScreenOrientation, activity: FullScreenActivity) {
        activity.showBarsAndLetScreenOff()
        activity.requestedOrientation = orientation.orientationBeforeFullScreen ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        orientation.orientationBeforeFullScreen = null
    }
}

private val fullScreens = FullScreens()

/** [FullScreens.anyOpen] of the app's full screens. */
internal val fullScreenOpen: StateFlow<Boolean> = fullScreens.anyOpen

/** Once per activity, after both full screens' hosts: [FullScreens.settle]. */
@Composable
internal fun FullScreensSettled() {
    val context = LocalContext.current
    DisposableEffect(context) {
        fullScreens.settle(ActivityWindow(context.findActivity()))
        onDispose { }
    }
}

/**
 * Landscape, system bars hidden, screen kept on - and all of it undone when the full screen closes, unless another one replaced it
 * ([FullScreens]); then [leaveForAnother] closes this one. Not undone when the activity is only being recreated (the landscape request
 * itself does that): the recreated activity's full screen takes over, and [orientation] keeps the orientation to go back to.
 */
@Composable
internal fun FullScreenWindow(orientation: FullScreenOrientation, leaveForAnother: () -> Unit) {
    val context = LocalContext.current
    val currentLeaveForAnother = rememberUpdatedState(leaveForAnother)
    DisposableEffect(context, orientation) {
        val activity = context.findActivity()
        val window = ActivityWindow(activity)
        fullScreens.open(orientation, window) { currentLeaveForAnother.value.invoke() }

        onDispose {
            if (activity.isChangingConfigurations) return@onDispose fullScreens.recreated(orientation)
            fullScreens.close(orientation, window)
        }
    }
}

private class ActivityWindow(private val activity: Activity) : FullScreenActivity {
    private val window = activity.window
    private val insetsController = WindowCompat.getInsetsController(window, window.decorView)

    override var requestedOrientation: Int
        get() = activity.requestedOrientation
        set(value) {
            activity.requestedOrientation = value
        }

    override fun hideBarsAndKeepScreenOn() {
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun showBarsAndLetScreenOff() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        insetsController.show(WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
    }
}
