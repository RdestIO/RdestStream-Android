package info.dvkr.screenstream.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import info.dvkr.screenstream.common.ui.FloatingWindowCorner
import info.dvkr.screenstream.common.ui.FloatingWindowGeometry
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel.State
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlin.math.roundToInt

/**
 * The grabber's floating window ([FloatingWindowFrame]): its picture in a SurfaceView - the same direct path as the
 * in-app preview, the frame drawn once at the grabber's size and scaled by the display hardware. Without a picture it
 * shows why; a tap then tries again, or opens the app where a permission is missing.
 *
 * Main thread only.
 */
@SuppressLint("ViewConstructor")
@RequiresApi(Build.VERSION_CODES.O)
internal class PreviewWindowView(
    context: Context,
    windowManager: WindowManager,
    savedPlace: FloatingWindowPlace?,
    private val listener: Listener
) : FloatingWindowFrame(
    context = context,
    windowManager = windowManager,
    windowTitle = "UsbGrabberWindow",
    savedPlace = savedPlace,
    initialCorner = FloatingWindowCorner.TOP_END,
    defaultAspectRatio = FloatingWindowGeometry.DEFAULT_ASPECT_RATIO,
    frameListener = listener
) {

    internal interface Listener : FrameListener {
        fun onSurfaceCreated(surface: Surface)
        fun onSurfaceDestroyed(surface: Surface)

        /** A tap on a picture that is not there for a reason the device itself may have cleared. */
        fun onRetry()
    }

    private var state: State = State.Idle

    private val surfaceView = SurfaceView(context).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = listener.onSurfaceCreated(holder.surface)

            // The renderer reads the surface's size on every frame.
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            // Returns before the surface goes away: the camera is told to let go of it first.
            override fun surfaceDestroyed(holder: SurfaceHolder) = listener.onSurfaceDestroyed(holder.surface)
        })
        visibility = GONE
    }

    private val progress = ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
    }

    private val message = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13F)
        gravity = Gravity.CENTER
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        val padding = (12 * density).roundToInt()
        setPadding(padding, 0, padding, 0)
        visibility = GONE
    }

    init {
        pictureLayer.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val progressSize = (28 * density).roundToInt()
        pictureLayer.addView(progress, FrameLayout.LayoutParams(progressSize, progressSize, Gravity.CENTER))
        pictureLayer.addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        render(state)
    }

    /** Shows [newState]: the picture, or why there is none. */
    internal fun render(newState: State) {
        state = newState
        when (newState) {
            is State.Showing -> {
                setAspectRatio(newState.format.width / newState.format.height.toFloat())
                // The buffers are the grabber's own size; the display scales them to the window.
                surfaceView.holder.setFixedSize(newState.format.width, newState.format.height)
                surfaceView.visibility = VISIBLE
                progress.visibility = GONE
                message.visibility = GONE
            }

            is State.Unavailable -> {
                // No last frame left behind the text: the surface goes, and with it the camera's hold on it.
                surfaceView.visibility = GONE
                progress.visibility = GONE
                message.text = context.getString(UsbGrabberSource.errorMessageRes(newState.error))
                message.visibility = VISIBLE
            }

            State.Idle, State.Opening -> {
                surfaceView.visibility = GONE
                progress.visibility = VISIBLE
                message.visibility = GONE
            }
        }
        setPicturePresent(newState is State.Showing)
        // Unlike the full screen, the window does not keep the screen on: it may sit over the launcher for hours,
        // and keeping the screen on is a wake lock. The screen times out as the app underneath lets it.
    }

    // Only the app can ask for a permission: its full screen shows the Allow button.
    override fun onTapWithoutPicture() {
        val current = state
        if (current is State.Unavailable) {
            if (current.needsAccess) listener.onFullScreen() else listener.onRetry()
        }
    }
}
