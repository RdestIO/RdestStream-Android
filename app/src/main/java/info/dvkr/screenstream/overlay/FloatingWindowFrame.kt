package info.dvkr.screenstream.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.ui.FloatingWindowBounds
import info.dvkr.screenstream.common.ui.FloatingWindowControls
import info.dvkr.screenstream.common.ui.FloatingWindowCorner
import info.dvkr.screenstream.common.ui.FloatingWindowGeometry
import info.dvkr.screenstream.common.ui.FloatingWindowGesture
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import info.dvkr.screenstream.common.ui.FloatingWindowPlacement
import kotlin.math.roundToInt

/**
 * A control's click, before its action: the end of the press the control's DOWN began - the control keeps the touch, so the frame never
 * sees its UP - or null during a corner-handle resize, which goes on under the other finger.
 */
internal fun controlClicked(gesture: FloatingWindowGesture, bounds: FloatingWindowBounds): FloatingWindowGesture.End? =
    if (gesture.kind == FloatingWindowGesture.Kind.PRESSED) gesture.cancel(bounds) else null

/**
 * A floating window over other apps that shows a picture: the window itself, its gestures and its controls, for a
 * subclass to put the picture into [pictureLayer]. Plain Views, like the bubble.
 *
 * Drag anywhere to move, the corner handle or a pinch to resize ([FloatingWindowGesture]); the window keeps the
 * picture's shape and stays on screen ([FloatingWindowGeometry]), also when the screen turns. A tap shows the
 * controls - "Full screen", close, the corner handle and any a subclass adds - which hide again while there is a
 * picture ([FloatingWindowControls]); without one a tap goes to [onTapWithoutPicture].
 *
 * The window is the area the picture shows in exactly (the picture's shape). It is translucent, so a SurfaceView in
 * [pictureLayer] shows through it, and the controls are drawn over the picture.
 *
 * All its bounds come from the place the user left it at, in the area they left it in ([FloatingWindowPlacement]): the
 * area it is built in may be one it only passes through, the landscape of the full screen it was opened from.
 *
 * Main thread only.
 */
@SuppressLint("ViewConstructor")
@RequiresApi(Build.VERSION_CODES.O)
internal open class FloatingWindowFrame(
    context: Context,
    private val windowManager: WindowManager,
    windowTitle: String,
    savedPlace: FloatingWindowPlace?,
    private var initialCorner: FloatingWindowCorner,
    defaultAspectRatio: Float,
    private val frameListener: FrameListener
) : FrameLayout(context) {

    internal interface FrameListener {
        fun onFullScreen()
        fun onClose()

        /** The user moved or resized the window, once the gesture ends: where they left it, in the area they left it in. */
        fun onPlaced(place: FloatingWindowPlace)
    }

    private companion object {
        private const val MIN_SHORT_SIDE_DP = 96F
        private const val MARGIN_DP = 16F
        private const val BUTTON_DP = 36F
        private const val BUTTON_PADDING_DP = 8F
        private const val BUTTON_MARGIN_DP = 4F

        /**
         * The area an overlay window lays out in, which the window's position counts from: the screen without the
         * system bars and a display cutout. Below Android 11 the plain display size - the window manager keeps the
         * window on screen anyway, it may only stop a few pixels short of the bottom edge there.
         */
        private fun areaGeometry(context: Context, windowManager: WindowManager): FloatingWindowGeometry {
            val minShortSide = (MIN_SHORT_SIDE_DP * context.resources.displayMetrics.density).roundToInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = windowManager.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                return FloatingWindowGeometry(
                    metrics.bounds.width() - insets.left - insets.right,
                    metrics.bounds.height() - insets.top - insets.bottom,
                    minShortSide
                )
            }
            val displayMetrics = context.resources.displayMetrics
            return FloatingWindowGeometry(displayMetrics.widthPixels, displayMetrics.heightPixels, minShortSide)
        }
    }

    protected val density: Float = resources.displayMetrics.density

    private val margin = (MARGIN_DP * density).roundToInt()
    private val placement = FloatingWindowPlacement(savedPlace)

    private var geometry = areaGeometry(context, windowManager)
    private var aspectRatio = defaultAspectRatio

    internal var bounds: FloatingWindowBounds = placedBounds()
        private set

    internal val windowLayoutParams: WindowManager.LayoutParams = WindowManager.LayoutParams(
        bounds.width,
        bounds.height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = bounds.x
        y = bounds.y
        title = windowTitle
        // The area the geometry counts in: positions start inside the system bars and the cutout.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
    }

    /** Under the controls, the size of the window. */
    protected val pictureLayer: FrameLayout = FrameLayout(context)

    private val controlsLayer = FrameLayout(context)

    private val gesture = FloatingWindowGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    private val controls = FloatingWindowControls()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = gesture.pinchBegin(bounds)

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            applyBounds(gesture.pinch(detector.scaleFactor, bounds, geometry, aspectRatio))
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val hideControls = Runnable {
        controls.hideNow(gestureActive = gesture.kind != FloatingWindowGesture.Kind.NONE)
        controlsLayer.visibility = if (controls.visible) VISIBLE else GONE
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(pictureLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addControl(R.drawable.fullscreen_24px, R.string.app_usb_grabber_preview_full_screen, Gravity.TOP or Gravity.START) { frameListener.onFullScreen() }
        addControl(R.drawable.close_24px, R.string.app_usb_grabber_window_close, Gravity.TOP or Gravity.END) { frameListener.onClose() }
        val resizeHandle = controlButton(R.drawable.resize_corner_24px, R.string.app_usb_grabber_window_resize)
        controlsLayer.addView(resizeHandle, buttonLayoutParams(Gravity.BOTTOM or Gravity.END))
        addView(controlsLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        resizeHandle.setOnTouchListener(::onResizeHandleTouch)
    }

    /**
     * A round control over the picture, shown and hidden with the others. Its click ends the press its DOWN began, so the controls hide
     * again over a picture when the window stays; a click during a corner-handle resize leaves the resize alone.
     */
    protected fun addControl(@DrawableRes icon: Int, @StringRes description: Int, gravity: Int, onClick: () -> Unit): ImageView =
        controlButton(icon, description).apply {
            setOnClickListener {
                controlClicked(gesture, bounds)?.let { endGesture(it) }
                onClick()
            }
            controlsLayer.addView(this, buttonLayoutParams(gravity))
        }

    /** For every change of what the window shows: the controls come back, and hide again only over a picture. */
    protected fun setPicturePresent(present: Boolean) = updateControls(controls.setPicture(present))

    /** A tap on a window without a picture; the controls stay. */
    protected open fun onTapWithoutPicture() = Unit

    /** The window takes the picture's shape, its place's top-start corner and width kept where they fit. */
    internal fun setAspectRatio(ratio: Float) {
        if (ratio.isFinite().not() || ratio <= 0F || ratio == aspectRatio) return
        aspectRatio = ratio
        applyBounds(placedBounds())
    }

    /**
     * The screen's size may have changed (it turned, a fold opened): the window keeps its place in the new area.
     * Called after a configuration change, once the window metrics have followed it.
     */
    internal fun onScreenChanged() {
        val previous = geometry
        val current = areaGeometry(context, windowManager)
        if (current.areaWidth == previous.areaWidth && current.areaHeight == previous.areaHeight) return
        geometry = current
        applyBounds(placedBounds())
    }

    /** A window never placed moves to [corner]; one the user placed stays ([FloatingWindowPlacement.bounds]). */
    internal fun setInitialCorner(corner: FloatingWindowCorner) {
        if (corner == initialCorner) return
        initialCorner = corner
        applyBounds(placedBounds())
    }

    private fun placedBounds(): FloatingWindowBounds = placement.bounds(geometry, aspectRatio, margin, initialCorner)

    override fun onDetachedFromWindow() {
        removeCallbacks(hideControls)
        super.onDetachedFromWindow()
    }

    private fun applyBounds(newBounds: FloatingWindowBounds) {
        if (newBounds == bounds) return
        bounds = newBounds
        windowLayoutParams.x = newBounds.x
        windowLayoutParams.y = newBounds.y
        windowLayoutParams.width = newBounds.width
        windowLayoutParams.height = newBounds.height
        if (isAttachedToWindow) runCatching { windowManager.updateViewLayout(this, windowLayoutParams) }
    }

    // Any hide asked for earlier goes; a new one is asked for with [scheduleHide].
    private fun updateControls(scheduleHide: Boolean) {
        controlsLayer.visibility = if (controls.visible) VISIBLE else GONE
        removeCallbacks(hideControls)
        if (scheduleHide) postDelayed(hideControls, FloatingWindowControls.TIMEOUT_MS)
    }

    private fun onTap() {
        if (controls.hasPicture) updateControls(controls.tap()) else onTapWithoutPicture()
    }

    // Every event goes past the pinch detector first, whoever handles it; the corner handle keeps its own.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) gesture.secondPointerDown()
        if (gesture.kind != FloatingWindowGesture.Kind.RESIZE) scaleDetector.onTouchEvent(event)
        return super.dispatchTouchEvent(event)
    }

    // A control keeps a tap; once the finger moves, or a second one lands, the window takes the gesture over.
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startGesture(event)
            // Only the press turning into a drag: the window follows the finger from the next event, in onTouchEvent.
            MotionEvent.ACTION_MOVE -> gesture.move(event.rawX, event.rawY, bounds, geometry, aspectRatio)
        }
        return gesture.interceptsTouch
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startGesture(event)
            MotionEvent.ACTION_MOVE -> applyBounds(gesture.move(event.rawX, event.rawY, bounds, geometry, aspectRatio))
            MotionEvent.ACTION_UP -> endGesture(gesture.up(bounds))
            MotionEvent.ACTION_CANCEL -> endGesture(gesture.cancel(bounds))
        }
        return true
    }

    private fun onResizeHandleTouch(handle: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The window must not take this gesture over as a drag.
                handle.parent?.requestDisallowInterceptTouchEvent(true)
                gesture.resizeDown(event.rawX, event.rawY, bounds)
                removeCallbacks(hideControls)
            }

            MotionEvent.ACTION_MOVE -> applyBounds(gesture.move(event.rawX, event.rawY, bounds, geometry, aspectRatio))
            MotionEvent.ACTION_UP -> endGesture(gesture.up(bounds))
            MotionEvent.ACTION_CANCEL -> endGesture(gesture.cancel(bounds))
        }
        return true
    }

    private fun startGesture(event: MotionEvent) {
        gesture.down(event.rawX, event.rawY, bounds)
        removeCallbacks(hideControls)
    }

    private fun endGesture(end: FloatingWindowGesture.End) {
        when (end) {
            FloatingWindowGesture.End.Tap -> return onTap()
            is FloatingWindowGesture.End.Placed -> frameListener.onPlaced(placement.placed(geometry, end.bounds))
            FloatingWindowGesture.End.None -> Unit
        }
        updateControls(controls.gestureEnded())
    }

    private fun controlButton(@DrawableRes iconRes: Int, @StringRes descriptionRes: Int): ImageView = ImageView(context).apply {
        setImageDrawable(AppCompatResources.getDrawable(context, iconRes)?.mutate()?.apply { setTint(Color.WHITE) })
        contentDescription = context.getString(descriptionRes)
        background = RippleDrawable(
            ColorStateList.valueOf(0x40FFFFFF),
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x8C000000.toInt())
            },
            null
        )
        val padding = (BUTTON_PADDING_DP * density).roundToInt()
        setPadding(padding, padding, padding, padding)
    }

    private fun buttonLayoutParams(gravity: Int): LayoutParams {
        val size = (BUTTON_DP * density).roundToInt()
        val margin = (BUTTON_MARGIN_DP * density).roundToInt()
        return LayoutParams(size, size, gravity).apply { setMargins(margin, margin, margin, margin) }
    }
}
